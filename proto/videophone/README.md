# proto/videophone: a video phone for iOS and Android browsers

One HTML5 app that works like a phone's own video calling: open it, tap a person, and their phone
rings with your picture. It runs in Safari on iOS and Chrome on Android, installs to the home
screen, and needs no app store. Calls are SIP on the network side, through the BLADE WebRTC
gateway, so the same app also calls ordinary phone numbers.

Served at `/blade/videophone` on the AdminServer (`blade-videophone.war`).

## How it works

- **Signaling:** the phone app's client library (`blade-webrtc.js`, copied in from
  `admin/phone` at build time) holds one WebSocket to the `webrtc` gateway on the engines. The
  gateway registers the browser with the registrar on its behalf, so it can be called while the
  page is open.
- **Browser to browser:** the call is dialed as `sip:<address>;person`. FSMAR's webrtc state sends
  a Request-URI carrying `;person` to `proxy-registrar`, which rings every browser that person has
  registered. Media is peer to peer: video and audio both ways, DTLS-SRTP, no media server.
- **Phone numbers:** dialed as `+1...`. The gateway anchors the call on the media server, because a
  phone cannot do ICE or DTLS. The far end sends no video, so the page shows the person's initial
  and a keypad for menus.
- **No account:** the page is public. Once per phone the person picks a name; the phone app
  (`blade-phone`, deployed beside it) mints a gateway token for `<name>@<aorDomain>` from
  `/blade/phone/api/v1/guest/token`. Nothing checks who they are: anyone may take any name, until a
  registrar knows who owns which address.
- **Call alerts (Web Push):** with the person's permission the app subscribes to push and sends the
  subscription when it registers; the gateway registers it as a push binding (RFC 8599) beside the
  live contact. With alerts on, the app puts its line down when it goes to the background. A call
  then finds only the push binding: proxy-registrar pushes "jeff is calling" to the phone and waits
  (30 s); tapping the notification opens the app, which registers again, and the registrar hands it
  the call, which it answers.
- **The name, people and recent calls** are kept in the browser (localStorage), not on
  the server.

## What it needs on the server

- `blade-phone` and this WAR on the AdminServer; `webrtc` and `proxy-registrar` on the engines.
- `turnServer` and `turnSecret` in `blade-phone.json` for the relay (coturn with
  `use-auth-secret`, the same secret).
- For call alerts: `vapidPublicKey`, `vapidPrivateKey` and `vapidSubject` in
  `proxy-registrar.json`, and the same `vapidPublicKey` in `blade-phone.json`.
- `allowGuests` on in `blade-phone.json` (off turns the app away), and a participant role in
  both `participantRoles` there and `browserRoles` in `webrtc.json`: guest tokens carry it.
- In `fsmar.json`, state `webrtc`, before the state's default:
  `${requestURI} matches '.*;person([;?>].*)?'` → `proxy-registrar`.
- Phone numbers reach the network only where the webrtc state has a rule sending them to the
  gateway (the same rules the browser phone uses).

## Limits today

- **Call alerts on iOS** need the app on the home screen (iOS 16.4 or later) and come as one
  notification with its sound, not a full-screen ringing call; that needs a native app (CallKit).
  The caller waits while the person taps it and the app opens.
- **The TURN relay is UDP only.** It carries calls between phones that cannot reach each other
  directly (most cellular networks); a network that blocks UDP altogether still needs TURN over
  TLS on 443. `?relay=1` on the page sends every call through the relay, to test it.
- **One call at a time.** A second call arriving during a call is not refused yet: the client
  library starts the new call and drops the media of the one in progress.
- **iOS:** the page cannot choose earpiece or speaker, and the camera stops while the app is in
  the background.
