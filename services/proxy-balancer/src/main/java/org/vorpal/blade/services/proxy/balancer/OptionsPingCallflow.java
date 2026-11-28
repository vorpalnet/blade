package org.vorpal.blade.services.proxy.balancer;

import java.io.IOException;
import java.io.Serializable;
import java.util.Map.Entry;
import java.util.logging.Level;

import javax.servlet.ServletException;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;

import org.vorpal.blade.framework.v3.Callflow;

import com.bea.wcp.sip.WlssAction;
import com.bea.wcp.sip.WlssSipApplicationSession;
import org.vorpal.blade.services.proxy.balancer.config.BalancerConfig;
import org.vorpal.blade.services.proxy.balancer.config.Endpoint;

/// The OPTIONS health-check cycle. Started once per node from
/// [ProxyBalancerServlet]'s `servletCreated`; every engine pings
/// independently and keeps its own [EndpointHealth] view; there is no shared
/// cluster state.
///
/// Each pass pings every registry endpoint (unless the endpoint opts out
/// with `ping: false`). [PingSchedule] runs the passes on a thread of this
/// engine's own, never on a SIP timer, which the container may fire on
/// another engine. A config publish calls [#reschedule]
/// ([ProxyBalancerSettingsManager]) so a changed `pingInterval` or
/// `pingEnabled` takes effect at once, not after the old interval runs out.
///
/// Verdicts ([PingVerdict]): ANY final response except 408/503 proves the box
/// is alive: a 405 Method Not Allowed is an endpoint that dislikes OPTIONS,
/// not a dead endpoint. The container-generated 408 (nothing answered) and
/// 503 (overloaded / draining / starting) mark it down. An endpoint with
/// `pingRequire2xx: true` (a BLADE engine) is up ONLY on a 2xx, so a booting
/// container's error responses can't enroll a half-started node.
public class OptionsPingCallflow extends Callflow implements Serializable {
	private static final long serialVersionUID = 1L;

	/// Applied when pingInterval is missing or nonsensical.
	static final int DEFAULT_PING_INTERVAL_SECONDS = 60;

	/// This node's schedule (static per WAR classloader, so each deployment
	/// of the WAR, edge beside proxy-balancer, has its own).
	private static volatile PingSchedule schedule;

	/// Whether this node has said, since it started, that it starts every
	/// endpoint up. Health is held in memory, so a restart forgets a Down it
	/// announced, and with pinging off nothing would ever announce the Up.
	/// Said on the first pass rather than at start, when the event bus may
	/// not be connected yet.
	private static final java.util.concurrent.atomic.AtomicBoolean restartSaid = new java.util.concurrent.atomic.AtomicBoolean();

	/// Begin the ping cycle: the first pass runs one interval from now.
	public void start() {
		stop();
		schedule = new PingSchedule("balancer-ping " + ProxyBalancerServlet.settingsManager.getName(),
				OptionsPingCallflow::pass, OptionsPingCallflow::intervalMillis);
	}

	/// Called on every config publish: the pending wait is replaced by one of
	/// the NEW interval. No-op before [#start] has run (the initial config
	/// load happens inside the SettingsManager constructor, before
	/// servletCreated starts the cycle).
	public static void reschedule() {
		PingSchedule s = schedule;
		if (s != null) {
			s.replan();
		}
	}

	/// End the cycle; the undeploy calls it so the thread goes with the app.
	public static void stop() {
		PingSchedule s = schedule;
		schedule = null;
		if (s != null) {
			s.stop();
		}
	}

	static long intervalMillis() {
		Integer interval = ProxyBalancerServlet.settingsManager.getCurrent().getHealth().getPingInterval();
		return 1000L * ((interval != null && interval > 0) ? interval : DEFAULT_PING_INTERVAL_SECONDS);
	}

	private static void pass() {
		if (restartSaid.compareAndSet(false, true)) {
			sayRestarted();
		}
		try {
			new OptionsPingCallflow().pingAll();
		} catch (Exception e) {
			sipLogger.warning("OptionsPingCallflow.pingAll - " + e.getMessage());
		}
	}

	/// Every endpoint this node still holds up: up, since this node restarted.
	private static void sayRestarted() {
		for (Entry<String, EndpointHealth> entry : ProxyBalancerServlet.settingsManager.getCurrent().endpointHealth.entrySet()) {
			if (entry.getValue().getStatus() == EndpointHealth.Status.up) {
				BalancerEvents.up(entry.getKey(), "this server restarted; health is measured again from here");
			}
		}
	}

	private void pingAll() throws ServletException, IOException {
		BalancerConfig config = ProxyBalancerServlet.settingsManager.getCurrent();

		if (Boolean.FALSE.equals(config.getHealth().getPingEnabled())) {
			return; // toggled off; keep the cycle alive so it can be re-enabled
		}

		for (Entry<String, Endpoint> entry : config.getEndpoints().entrySet()) {
			String name = entry.getKey();
			Endpoint endpoint = entry.getValue();

			if (Boolean.FALSE.equals(endpoint.getPing())) {
				continue;
			}
			EndpointHealth known = config.endpointHealth.get(name);
			if (known == null) {
				continue;
			}

			try {
				// The schedule's thread holds no session lock, so a quick
				// answer could run the callback below, which invalidates the
				// session, while sendRequest is still logging the send. The
				// container's lock makes the answer wait, as it did when a SIP
				// timer sent the ping.
				SipApplicationSession session = sipFactory.createApplicationSession();
				underLock(session, () -> {
					SipServletRequest options = sipFactory.createRequest(session,
							OPTIONS, ProxyBalancerServlet.servletContextName, endpoint.getUri());

					final boolean require2xx = Boolean.TRUE.equals(endpoint.getPingRequire2xx());
					final long pingStart = System.nanoTime();
					final long sentAt = System.currentTimeMillis();
					sendRequest(options, (response) -> {
						// Look the health up again, never capture it: the callback
						// is kept on the SIP session, so the container may hand it
						// back deserialized, holding a copy of the health as it
						// stood at the send. A verdict on that copy changes nothing
						// routing reads, announces a Down on every failed ping, and
						// never announces the answer that ends it.
						EndpointHealth health = ProxyBalancerServlet.settingsManager.getCurrent().endpointHealth.get(name);
						SipApplicationSession pingSession = response.getApplicationSession();
						if (health == null) {
							// the endpoint left the configuration while the ping was out
							if (pingSession != null && pingSession.isValid()) {
								pingSession.invalidate();
							}
							return;
						}
						int rttMs = (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - pingStart) / 1_000_000L);
						int status = response.getStatus();
						if (!health.takesPingVerdict(sentAt)) {
							// a newer ping already answered; this one is history
						} else if (status == 408) {
							// nothing answered — the 408 is locally generated, so
							// the elapsed time is the timeout, not a round trip
							if (health.markDown("OPTIONS 408", null, "ping", -1)) {
								BalancerEvents.down(name, health, null);
							}
						} else if (status == 503) {
							// the endpoint said so: overloaded, draining, starting;
							// its reason phrase says which. Down until a ping
							// succeeds, whatever Retry-After says.
							if (health.markRefused(status, response.getReasonPhrase(), null, "ping", rttMs)) {
								BalancerEvents.down(name, health, null);
							}
						} else if (!PingVerdict.marksUp(status, require2xx)) {
							// a require2xx engine answered non-2xx (it DID answer,
							// so the round trip is real)
							if (health.markDown("OPTIONS " + status, null, "ping", rttMs)) {
								BalancerEvents.down(name, health, null);
							}
						} else {
							// alive by the verdict rule — see PingVerdict
							if (health.markUp("OPTIONS " + status, "ping", rttMs)) {
								BalancerEvents.up(name, health);
							}
						}

						if (sipLogger.isLoggable(Level.FINER)) {
							sipLogger.finer(response, "OptionsPingCallflow.pingAll - " + name + " -> "
									+ health.getStatus() + " (" + health.getNote() + ")");
						}

						if (pingSession != null && pingSession.isValid()) {
							pingSession.invalidate();
						}
					});
					return null;
				});
			} catch (Exception badEndpoint) {
				// one unpingable endpoint (e.g. a malformed URI) must not
				// stop the rest of the cycle — and the dashboard should say so
				if (known.markDown("unpingable: " + badEndpoint.getMessage(), null, "ping", -1)) {
					BalancerEvents.down(name, known, null);
				}
			}

		}
	}

	/// Runs `action` holding `session`'s container lock (as webrtc's
	/// `BrowserSignals.underLock` does); directly where there is no container.
	private static void underLock(SipApplicationSession session, WlssAction action) throws Exception {
		if (session instanceof WlssSipApplicationSession) {
			((WlssSipApplicationSession) session).doAction(action);
		} else {
			action.run();
		}
	}

	/// Not request-driven; this callflow is started by the servlet, not
	/// dispatched. Present only to satisfy the Callflow contract.
	@Override
	public void process(SipServletRequest request) throws ServletException, IOException {
		sipLogger.warning(request, "OptionsPingCallflow is not dispatchable; use start()");
	}

}
