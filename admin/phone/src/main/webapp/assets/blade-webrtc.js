/*
 * BLADE WebRTC client.
 *
 * Served by the phone admin app on the ADMIN tier, but it never talks to its own
 * origin: every call is negotiated over a WebSocket to the webrtc service on the
 * ENGINE tier, whose address is configuration. That split is deliberate -- the UI is
 * a static page that can be hosted anywhere (a customer portal, a CDN), while the
 * gateway stays on the engines next to the SIP stack.
 *
 * One class, no dependencies, no polyfills. Modern browser APIs only: unified-plan
 * RTCPeerConnection, srcObject, async/await. The prior art in this space shipped a client that
 * feature-detected webkitGetUserMedia and used URL.createObjectURL(stream) — both removed from
 * browsers years ago — which is how a working product became a non-working one without anybody
 * touching it. Nothing here has a compatibility shim, on purpose: if it breaks, it breaks loudly.
 *
 * Wire format is CloudEvents 1.0 over a WebSocket negotiated as "blade.webrtc.v1".
 */

const SUBPROTOCOL = 'blade.webrtc.v1';

const EVENT = {
  // browser -> gateway
  SESSION_CONNECT: 'session.connect',
  CALL_OFFER: 'call.offer',
  CALL_ANSWER: 'call.answer',
  CALL_HANGUP: 'call.hangup',
  CALL_DTMF: 'call.dtmf',
  PRESENCE_PUBLISH: 'presence.publish',
  RING_SEND: 'ring.send',
  // gateway -> browser
  SESSION_READY: 'session.ready',
  CALL_INCOMING: 'call.incoming',
  CALL_PROGRESS: 'call.progress',
  CALL_ESTABLISHED: 'call.established',
  CALL_CONNECTED: 'call.connected',
  CALL_ENDED: 'call.ended',
  CALL_UPDATE: 'call.update',
  PRESENCE_PUBLISHED: 'presence.published',
  PRESENCE_NOTIFY: 'presence.notify',
  RING_NOTIFY: 'ring.notify',
  ERROR: 'signal.error',
  // both
  ICE_CANDIDATE: 'ice.candidate',
};

/**
 * A phone. Construct it, connect(), then call() or wait for onIncoming.
 *
 * Events you can assign: onRegistered, onIncoming, onProgress, onEstablished, onConnected, onEnded,
 * onError, onRemoteStream, onStateChange, onRing.
 *
 * Every call offers a video section, so video shows whenever the far end sends some, and the
 * camera can be switched on mid-call with setCamera() without renegotiating. A far end that wants
 * audio only rejects the section and nothing else changes.
 */
export class BladePhone {
  /**
   * @param {object} options
   * @param {string} options.url        wss:// URL of the gateway's /signal endpoint
   * @param {string} options.aor        the address to claim, e.g. "alice@example.com"
   * @param {string} [options.token]    signed token proving who is claiming it. Obtained from
   *                                    whatever authenticated the user -- for the bundled phone
   *                                    app, POST /blade/phone/api/v1/token. A gateway with
   *                                    authentication enabled refuses a socket without one.
   * @param {RTCIceServer[]} [options.iceServers] STUN/TURN for the browser's own gathering
   */
  constructor({ url, aor, token = null, iceServers = [] }) {
    this.url = url;
    this.aor = aor;
    this.token = token;
    this.iceServers = iceServers;
    /**
     * Whether the gateway actually verified who we are, as opposed to taking the address on
     * trust because authentication is switched off there. Set from session.ready.
     */
    this.authenticated = false;
    this.ws = null;
    this.pc = null;
    this.callId = null;
    this.localStream = null;
    /** Everything the far end sends on this call, audio and video, in one stream. */
    this.remoteStream = null;
    /** The call's video section, whichever side offered it; null on an audio-only call. */
    this.videoTransceiver = null;
    /** The camera, while it is on. Off by default: video is received whenever it arrives. */
    this.cameraStream = null;
    this.state = 'idle';
    /** Candidates that arrived before the peer connection had a remote description. */
    this.pendingCandidates = [];
    /**
     * Whether to trickle our own candidates rather than holding the SDP until gathering ends.
     *
     * False unless the gateway says otherwise, and today it never does: every call crosses the SIP
     * fabric, where SDP travels whole — candidates ride inside the offer and answer. The flag stays
     * because the gateway may still enable it for some future path without a client change.
     */
    this.trickle = false;

    this.onRegistered = () => {};
    this.onIncoming = () => {};
    this.onProgress = () => {};
    this.onEstablished = () => {};
    this.onConnected = () => {};
    this.onEnded = () => {};
    this.onError = () => {};
    this.onRemoteStream = () => {};
    this.onStateChange = () => {};
    this.onRenegotiated = () => {};
    /** The presence server took a setReady(): called with true for Ready, false for Not Ready. */
    this.onPresence = () => {};
    /**
     * The presence server's view of this address, after the first setReady() and on every change,
     * including its own: { status: 'ready' | 'ringing' | 'busy' | 'not-ready' | 'offline',
     * skills: { name: readyForIt } }.
     */
    this.onPresenceState = () => {};
    /**
     * Another browser rang this address into a room, or answered, declined or cancelled such a
     * ring, or asked to move the call in progress into a room: { from, to, room, action }. The
     * ring carries no media; joining the room is the page's business.
     */
    this.onRing = () => {};
  }

  // ---- session ----------------------------------------------------------------------------

  /** Open the socket and claim the address. Resolves once the gateway says session.ready. */
  connect() {
    return new Promise((resolve, reject) => {
      // Distinguishes "the gateway refused this socket" from "a call went wrong later": both
      // arrive as an error frame, and only the first one means connect() failed.
      let registered = false;
      this.ws = new WebSocket(this.url, SUBPROTOCOL);

      this.ws.onopen = () => {
        // `push`, when set, is the page's Web Push subscription (PushSubscription.toJSON()): the
        // gateway registers it as a push binding, so a call can wake this device after the socket
        // has gone (RFC 8599).
        this.#send(EVENT.SESSION_CONNECT, null, { aor: this.aor, token: this.token, ...(this.push ? { push: this.push } : {}) });
      };

      this.ws.onmessage = (frame) => {
        let event;
        try {
          event = JSON.parse(frame.data);
        } catch {
          return;
        }
        if (event.type === EVENT.SESSION_READY) {
          if (event.data && typeof event.data.trickle === 'boolean') this.trickle = event.data.trickle;
          this.authenticated = !!(event.data && event.data.authenticated);
          // The gateway decides the address, not us: it honours the one in the token and tells us
          // which that was. Adopting it here keeps the client's idea of its own identity equal to
          // the server's, instead of showing whatever was typed into the form.
          if (event.data && event.data.aor) this.aor = event.data.aor;
          registered = true;
          this.#setState('registered');
          this.onRegistered(event.data);
          resolve();
          return;
        }
        // A refusal arrives as an ordinary error frame. Before we are registered it means the
        // gateway turned this socket away -- wrong token, no token, or an address we may not
        // have -- so reject connect() rather than leave the caller waiting on a session that
        // will never become ready. After registration the same frame is a per-call error and
        // belongs to the normal handler.
        if (event.type === EVENT.ERROR && !registered) {
          const reason = (event.data && event.data.reason) || 'refused by the gateway';
          reject(new Error(reason));
          if (this.ws) this.ws.close();
          return;
        }
        this.#handle(event).catch((e) => this.onError(String(e)));
      };

      this.ws.onerror = () => reject(new Error('could not reach the gateway'));
      this.ws.onclose = () => {
        this.#teardown();
        this.callId = null;
        this.#setState('idle');
      };
    });
  }

  /** Close the socket, dropping any call in progress. */
  disconnect() {
    this.hangup();
    if (this.ws) this.ws.close();
  }

  // ---- placing and answering --------------------------------------------------------------

  /**
   * Dial a target: a phone number, a user@host, or a full SIP URI. The gateway supplies the
   * domain for a bare number.
   */
  async call(target) {
    if (this.state !== 'registered') throw new Error('not registered');
    this.#setState('calling');

    await this.#newPeerConnection();
    // sendrecv with no track yet: nothing is sent until setCamera(true) puts one on the sender.
    this.videoTransceiver = this.pc.addTransceiver('video', { direction: 'sendrecv' });
    const offer = await this.pc.createOffer();
    await this.pc.setLocalDescription(offer);

    // Unless the gateway said it can take trickled candidates, send one complete offer. Holding it
    // until gathering finishes is what the spec calls half-trickle, and it removes an entire class
    // of ordering bug from this client. The gateway still trickles ITS candidates to us, which is
    // where the latency actually mattered.
    if (!this.trickle) await this.#iceGatheringComplete();

    this.#send(EVENT.CALL_OFFER, null, {
      target,
      sdp: this.pc.localDescription.sdp,
    });
  }

  /** Accept the call currently ringing. */
  async answer() {
    if (this.state !== 'ringing') throw new Error('nothing is ringing');
    const answer = await this.pc.createAnswer();
    await this.pc.setLocalDescription(answer);
    if (!this.trickle) await this.#iceGatheringComplete();

    this.#send(EVENT.CALL_ANSWER, this.callId, { sdp: this.pc.localDescription.sdp });
    this.#setState('answering');
  }

  /** Hang up, or decline what is ringing. Safe to call when there is no call. */
  hangup() {
    if (this.callId) {
      this.#send(EVENT.CALL_HANGUP, this.callId, {});
    }
    this.#teardown();
    this.callId = null;
    if (this.ws && this.ws.readyState === WebSocket.OPEN) this.#setState('registered');
  }

  /**
   * Tell the presence server this device is Ready (true) or Not Ready (false) for calls routed by
   * skill, for the skills named (['spanish', 'billing']). The gateway publishes it for this socket's
   * address and withdraws it when the socket closes. onPresence reports what the server took, and
   * onPresenceState what it decides from then on.
   */
  setReady(ready, skills = []) {
    this.#send(EVENT.PRESENCE_PUBLISH, null, { status: ready ? 'open' : 'closed', skills });
  }

  /**
   * Ring `to` into `room` (see onRing): `action` is offer, cancel, decline, answered or anchor.
   * Resolves nothing; whether anyone heard shows as them joining the room.
   */
  ring(to, room, action) {
    this.#send(EVENT.RING_SEND, null, { to, room, action });
  }

  /** Send a DTMF digit on an established call. */
  dtmf(digit) {
    if (!this.callId) return;
    this.#send(EVENT.CALL_DTMF, this.callId, { digit: String(digit) });
  }

  /**
   * Turn the camera on or off during a call. Resolves false when the call has no video section
   * the far end will receive (it rejected the section, or offered video it only sends).
   */
  async setCamera(on) {
    const transceiver = this.videoTransceiver;
    if (!transceiver || transceiver.stopped) return false;
    if (!on) {
      await transceiver.sender.replaceTrack(null);
      this.#stopCamera();
      return true;
    }
    const direction = transceiver.currentDirection;
    if (direction && direction !== 'sendrecv' && direction !== 'sendonly') return false;
    if (!this.cameraStream) {
      this.cameraStream = await navigator.mediaDevices.getUserMedia({ video: true, audio: false });
    }
    await transceiver.sender.replaceTrack(this.cameraStream.getVideoTracks()[0]);
    return true;
  }

  /** Mute or unmute the microphone locally. */
  setMuted(muted) {
    if (!this.localStream) return;
    for (const track of this.localStream.getAudioTracks()) {
      track.enabled = !muted;
    }
  }

  // ---- inbound events ---------------------------------------------------------------------

  async #handle(event) {
    switch (event.type) {
      case EVENT.CALL_INCOMING: {
        this.callId = event.subject;
        // Per call, not per session: a relayed call trickles, an anchored one does not.
        if (typeof event.data.trickle === 'boolean') this.trickle = event.data.trickle;
        await this.#newPeerConnection();
        await this.pc.setRemoteDescription({ type: 'offer', sdp: event.data.sdp });
        await this.#drainCandidates();
        this.#adoptVideo();
        this.#setState('ringing');
        this.onIncoming({ callId: this.callId, from: event.data.from, joinMuted: event.data.joinMuted === true });
        break;
      }

      case EVENT.CALL_PROGRESS: {
        this.callId = event.subject;
        if (event.data && typeof event.data.trickle === 'boolean') this.trickle = event.data.trickle;
        // The gateway answers our offer during alerting rather than at pickup, so the browser has
        // a media path in time to hear ringback and any early media from the carrier.
        if (event.data && event.data.sdp && this.pc && !this.pc.currentRemoteDescription) {
          await this.pc.setRemoteDescription({ type: 'answer', sdp: event.data.sdp });
          await this.#drainCandidates();
        }
        this.#setState(event.data?.status === 'ringing' ? 'ringing-remote' : 'progress');
        this.onProgress(event.data || {});
        break;
      }

      case EVENT.CALL_UPDATE: {
        // A fresh offer for a call already in progress — this is how the gateway drops a media
        // server into a peer-to-peer call, putting its audio somewhere reachable. A full re-key:
        // new ICE credentials and a new DTLS handshake, so expect a short gap in the audio.
        this.callId = event.subject;
        // Escalation puts a media server in the path, and it does not take trickled candidates —
        // so from here the complete SDP carries them.
        this.trickle = false;
        await this.pc.setRemoteDescription({ type: 'offer', sdp: event.data.sdp });
        await this.#drainCandidates();
        this.#adoptVideo();
        const updated = await this.pc.createAnswer();
        await this.pc.setLocalDescription(updated);
        if (!this.trickle) await this.#iceGatheringComplete();
        this.#send(EVENT.CALL_ANSWER, this.callId, { sdp: this.pc.localDescription.sdp });
        this.onRenegotiated({ callId: this.callId });
        break;
      }

      case EVENT.CALL_ESTABLISHED:
        this.callId = event.subject;
        // The call was answered -- this is the 200 OK, not the end of setup. In a relayed call the
        // far browser's answer arrives here, since there was no media server to answer us earlier.
        if (event.data && event.data.sdp && this.pc && !this.pc.currentRemoteDescription) {
          await this.pc.setRemoteDescription({ type: 'answer', sdp: event.data.sdp });
          await this.#drainCandidates();
        }
        this.#setState('established');
        this.onEstablished({ callId: this.callId });
        break;

      case EVENT.CALL_CONNECTED: {
        // The ACK. SIP answers a call in three messages and this is the third, so setup finishes
        // here rather than at call.established. The state deliberately stays 'established': that is
        // what a UI gates its in-call controls on, and the call is usable from the 200 OK onward.
        this.callId = event.subject;
        // Reserved by the protocol -- an ACK can carry SDP on a late-media call. No gateway path
        // sends it today, so tolerate its absence instead of depending on it.
        if (event.data?.sdp && this.pc && !this.pc.currentRemoteDescription) {
          await this.pc.setRemoteDescription({ type: 'answer', sdp: event.data.sdp });
          await this.#drainCandidates();
        }
        const negotiated = event.data?.negotiated !== false;
        this.onConnected({ callId: this.callId, negotiated });
        if (!negotiated) {
          // Signaling succeeded and media did not. Left unsaid, this is a call that looks perfectly
          // healthy and carries no audio -- the hardest kind of failure to diagnose afterwards.
          this.onError('call connected but media was never negotiated — the far end answered with no SDP');
        }
        break;
      }

      case EVENT.CALL_ENDED:
        this.#teardown();
        this.callId = null;
        this.#setState('registered');
        this.onEnded(event.data || {});
        break;

      case EVENT.ICE_CANDIDATE:
        await this.#addCandidate(event.data);
        break;

      case EVENT.PRESENCE_PUBLISHED:
        this.onPresence(event.data?.status === 'open');
        break;

      case EVENT.PRESENCE_NOTIFY:
        if (event.data?.body) this.onPresenceState(presenceView(event.data.body));
        break;

      case EVENT.RING_NOTIFY:
        if (event.data) this.onRing(event.data);
        break;

      case EVENT.ERROR:
        this.onError(event.data?.reason || 'gateway error');
        break;

      default:
        break;
    }
  }

  async #addCandidate(data) {
    if (!data || !data.candidate) return;
    const candidate = {
      candidate: data.candidate,
      sdpMid: data.sdpMid,
      sdpMLineIndex: data.sdpMLineIndex,
    };
    // Candidates can arrive before the description they belong to; queue rather than drop.
    if (!this.pc || !this.pc.remoteDescription) {
      this.pendingCandidates.push(candidate);
      return;
    }
    try {
      await this.pc.addIceCandidate(candidate);
    } catch (e) {
      this.onError(`bad ICE candidate: ${e}`);
    }
  }

  async #drainCandidates() {
    const queued = this.pendingCandidates;
    this.pendingCandidates = [];
    for (const candidate of queued) {
      try {
        await this.pc.addIceCandidate(candidate);
      } catch {
        // A candidate for a media section the answer removed is not an error worth surfacing.
      }
    }
  }

  // ---- peer connection --------------------------------------------------------------------

  async #newPeerConnection() {
    this.#teardown();
    this.pc = new RTCPeerConnection({ iceServers: this.iceServers });

    // One stream for the whole call, built from the tracks themselves: a far end that sends no
    // msid (a SIP endpoint, a media server) gives tracks with no stream of their own.
    this.remoteStream = new MediaStream();
    this.pc.ontrack = (e) => {
      if (!this.remoteStream.getTracks().includes(e.track)) this.remoteStream.addTrack(e.track);
      this.onRemoteStream(this.remoteStream, e.track);
    };
    this.pc.onicecandidate = (e) => {
      // Only meaningful while trickling; otherwise the candidates are already inside the SDP.
      if (!this.trickle || !e.candidate || !this.callId) return;
      this.#send(EVENT.ICE_CANDIDATE, this.callId, {
        candidate: e.candidate.candidate,
        sdpMid: e.candidate.sdpMid,
        sdpMLineIndex: e.candidate.sdpMLineIndex,
      });
    };
    this.pc.onconnectionstatechange = () => {
      if (this.pc && (this.pc.connectionState === 'failed')) {
        // Almost always a NAT-traversal problem rather than a signaling one.
        this.onError('media connection failed — check STUN/TURN reachability');
      }
    };

    this.localStream = await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
    for (const track of this.localStream.getTracks()) {
      this.pc.addTrack(track, this.localStream);
    }
  }

  /**
   * After a remote offer: take its video section as ours and open it both ways, so the camera
   * can go on later without a re-offer. The answer then carries whatever direction the offer
   * allows.
   */
  #adoptVideo() {
    const video = this.pc.getTransceivers().find((t) => !t.stopped && t.receiver.track.kind === 'video');
    if (!video) return;
    video.direction = 'sendrecv';
    this.videoTransceiver = video;
    if (this.cameraStream) video.sender.replaceTrack(this.cameraStream.getVideoTracks()[0]).catch(() => {});
  }

  #stopCamera() {
    if (!this.cameraStream) return;
    for (const track of this.cameraStream.getTracks()) track.stop();
    this.cameraStream = null;
  }

  /** Resolve once ICE gathering finishes, so the SDP we send carries every candidate. */
  #iceGatheringComplete() {
    if (!this.pc || this.pc.iceGatheringState === 'complete') return Promise.resolve();
    return new Promise((resolve) => {
      const check = () => {
        if (this.pc.iceGatheringState === 'complete') {
          this.pc.removeEventListener('icegatheringstatechange', check);
          resolve();
        }
      };
      this.pc.addEventListener('icegatheringstatechange', check);
      // Do not let a single unreachable STUN server hold a call up indefinitely; whatever has
      // been gathered by now is better than nothing.
      setTimeout(() => {
        this.pc?.removeEventListener('icegatheringstatechange', check);
        resolve();
      }, 3000);
    });
  }

  #teardown() {
    if (this.pc) {
      this.pc.close();
      this.pc = null;
    }
    if (this.localStream) {
      for (const track of this.localStream.getTracks()) track.stop();
      this.localStream = null;
    }
    this.#stopCamera();
    this.videoTransceiver = null;
    this.remoteStream = null;
    this.pendingCandidates = [];
    // Deliberately does NOT clear callId. Tearing down the media is not the same as ending the
    // call — #newPeerConnection() calls this to rebuild the peer connection while the call is very
    // much alive. Clearing it here wiped the id an inbound call had just been given, so the answer
    // went out with no CloudEvents subject and the gateway rejected it. The call-ending paths
    // (hangup, call.ended, socket close) clear it themselves.
  }

  // ---- plumbing ---------------------------------------------------------------------------

  #send(type, subject, data) {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) return;
    this.ws.send(JSON.stringify({
      specversion: '1.0',
      type,
      source: '/webrtc/client',
      id: crypto.randomUUID(),
      time: new Date().toISOString(),
      datacontenttype: 'application/json',
      ...(subject ? { subject } : {}),
      data,
    }));
  }

  #setState(state) {
    if (this.state === state) return;
    this.state = state;
    this.onStateChange(state);
  }
}

export { EVENT, SUBPROTOCOL };

/**
 * Read the presence server's PIDF document: the status word from the agent tuple's note, and each
 * skill-<name> tuple, open when the agent is Ready for that skill.
 */
function presenceView(xml) {
  const doc = new DOMParser().parseFromString(xml, 'application/xml');
  const view = { status: 'offline', skills: {} };
  for (const tuple of doc.getElementsByTagNameNS('*', 'tuple')) {
    const id = tuple.getAttribute('id') || '';
    const basic = tuple.getElementsByTagNameNS('*', 'basic')[0]?.textContent.trim();
    if (id.startsWith('skill-')) {
      view.skills[id.slice(6)] = basic === 'open';
    } else {
      const note = tuple.getElementsByTagNameNS('*', 'note')[0]?.textContent.trim();
      if (note) view.status = note;
    }
  }
  return view;
}
