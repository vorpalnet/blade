/**
 *  MIT License
 *  
 *  Copyright (c) 2021 Vorpal Networks, LLC
 *  
 *  Permission is hereby granted, free of charge, to any person obtaining a copy
 *  of this software and associated documentation files (the "Software"), to deal
 *  in the Software without restriction, including without limitation the rights
 *  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 *  copies of the Software, and to permit persons to whom the Software is
 *  furnished to do so, subject to the following conditions:
 *  
 *  The above copyright notice and this permission notice shall be included in all
 *  copies or substantial portions of the Software.
 *  
 *  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 *  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 *  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 *  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 *  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 *  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 *  SOFTWARE.
 */
package org.vorpal.blade.services.queue;

import javax.media.mscontrol.MsControlFactory;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

import javax.media.mscontrol.MediaSession;
import javax.media.mscontrol.MsControlException;
import javax.media.mscontrol.mediagroup.MediaGroup;
import javax.media.mscontrol.networkconnection.NetworkConnection;

import javax.servlet.ServletException;
import javax.servlet.annotation.WebListener;
import javax.servlet.sip.SipApplicationSessionEvent;
import javax.servlet.sip.SipApplicationSessionListener;
import javax.servlet.sip.SipServletContextEvent;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;

import org.vorpal.blade.framework.v3.B2buaServlet;
import org.vorpal.blade.framework.Callflow;
import org.vorpal.blade.framework.v2.config.Translation;
import org.vorpal.blade.framework.v2.logging.Color;
import org.vorpal.blade.framework.v3.metrics.MetricsRegistry;
import org.vorpal.blade.framework.v3.media.MediaCallflow;
import org.vorpal.blade.services.queue.config.QueueAttributes;
import org.vorpal.blade.services.queue.config.QueueConfig;
import org.vorpal.blade.services.queue.config.QueueConfigSample;
import org.vorpal.blade.services.queue.config.QueueSettingsManager;

/**
 * @author Jeff McDonald
 *
 */
@WebListener
@javax.servlet.sip.annotation.SipApplication(distributable = true)
@javax.servlet.sip.annotation.SipServlet(loadOnStartup = 1)
@javax.servlet.sip.annotation.SipListener
//public class QueueServlet extends B2buaServlet implements SipApplicationSessionListener {
public class QueueServlet extends B2buaServlet {
	private static final long serialVersionUID = 1L;

	public static Map<String, Queue> queues = new HashMap<>();
	public static QueueSettingsManager settingsManager;

	/// The media a waiting caller hears when their queue plays `media`, by app-session id. JSR-309
	/// objects are live connections to the media server, not call state, so they stay on the node
	/// that answered the caller, beside the replicated session rather than in it. Queues are per
	/// node already, so a waiting caller never moves.
	static final Map<String, Waiting> LIVE = new ConcurrentHashMap<>();

	/// One waiting caller's media: the session, the caller's connection, and the player.
	static final class Waiting {
		final MediaSession ms;
		final NetworkConnection nc;
		volatile MediaGroup mg;

		Waiting(MediaSession ms, NetworkConnection nc) {
			this.ms = ms;
			this.nc = nc;
		}
	}

	/// Release a waiting caller's media, once; no-op when there is none.
	static void releaseMedia(String appId) {
		Waiting w = (appId == null) ? null : LIVE.remove(appId);
		if (w != null) {
			try {
				w.ms.release();
			} catch (RuntimeException e) {
				sipLogger.warning("QueueServlet.releaseMedia: " + appId + ": " + e.getMessage());
			}
		}
	}

	/// The gauges a dashboard reads for calls waiting now. Named here because
	/// the dashboard selects on them by name.
	public static final String GAUGE_QUEUED = "queued";
	public static final String GAUGE_LONGEST = "queuedLongestMs";

	@Override
	public void servletCreated(SipServletContextEvent event) {

		try {
			settingsManager = new QueueSettingsManager(event);
			// Read live by the dashboard's "Queued now" tile, summed over nodes.
			MetricsRegistry metrics = MetricsRegistry.from(event.getServletContext());
			metrics.gauge(GAUGE_QUEUED, "Calls waiting in every queue on this node",
					() -> queues.values().stream().mapToLong(q -> q.callflows.size()).sum());
			metrics.gauge(GAUGE_LONGEST, "How long the longest-waiting caller on this node has waited, in ms; 0 when none",
					() -> queues.values().stream().flatMap(q -> q.callflows.stream())
							.mapToLong(QueueCallflow::waited).max().orElse(0));
		} catch (Exception e) {
			if (sipLogger != null) {
				sipLogger.severe(e);
			} else {
				e.printStackTrace();
			}
		}

	}

	/// Connect to the JSR-309 media server the first time a loaded configuration has a queue that
	/// plays `media`, through the driver it names; once connected it stays. A queue without `media`
	/// needs none, so neither does a configuration without one. A failure is logged and does not
	/// fail the deployment: those queues ring instead.
	public static void installMediaServer(QueueConfig config) {
		if (MediaCallflow.getMsControlFactory() != null || config == null
				|| config.getQueues().values().stream().noneMatch(q -> q.getMedia() != null)) {
			return;
		}
		try {
			MediaCallflow.setMsControlFactory(MediaCallflow.obtainFactory(config.getDriverName(),
					config.getDriverProperties(), QueueServlet.class.getClassLoader()));
			sipLogger.info("QueueServlet: JSR-309 media server connected for queues that play media");
		} catch (MsControlException e) {
			sipLogger.severe("QueueServlet: no JSR-309 media server, so queues with media will only ring: "
					+ e.getMessage());
		}
	}

	@Override
	public void servletDestroyed(SipServletContextEvent event) {
		try {
			sipLogger.info("servletDestroyed...");

			for (String key : this.queues.keySet()) {
				this.queues.get(key).stopTimers();
			}
			for (String appId : LIVE.keySet()) {
				releaseMedia(appId);
			}
			// A driver may own threads (node probes) and control channels; an undeploy must stop
			// them or the old classloader lives on. Vendor-neutral: only AutoCloseable is assumed.
			// Calls another engine handed to this one hold their own control sessions; close them too,
			// or each lingers on the media server after the undeploy.
			MediaCallflow.releaseAllReattached();
			MsControlFactory factory = MediaCallflow.getMsControlFactory();
			if (factory instanceof AutoCloseable) {
				try {
					((AutoCloseable) factory).close();
				} catch (Exception ignore) {
					// best effort
				}
			}
			MediaCallflow.setMsControlFactory(null);

			settingsManager.unregister();
		} catch (Exception e) {
			if (sipLogger != null) {
				sipLogger.severe(e);
			} else {
				e.printStackTrace();
			}
		}
	}

	@Override
	protected Callflow chooseCallflow(SipServletRequest request) throws ServletException, IOException {
		Callflow callflow = null;

		QueueConfig config = settingsManager.getCurrent();

		if (request.getMethod().equals("INVITE") && request.isInitial()) {
			Translation t = config.findTranslation(request);

			if (t != null) {
				String queueName = (String) t.getAttribute("queue");

				if (queueName != null) {
					sipLogger.fine(request, "Found matching translation... queue=" + queueName);
					Queue queue = queues.get(queueName);

					if (queue != null) {
						QueueAttributes queueAttributes = queue.attributes;
						QueueCallflow queueCallflow = new QueueCallflow(queueName, queueAttributes);
						// Do NOT enqueue here: the callflow is not yet drainable. process()
						// enqueues it once aliceRequest is set and the caller is ringing,
						// and samples the queue's length then.
						callflow = queueCallflow;
					} else {
						sipLogger.severe(request, "No queue defined for: " + queueName);
					}

				}
			}

		}

		if (null == callflow) {
			callflow = super.chooseCallflow(request);
		}

		return callflow;
	}

	@Override
	public void callStarted(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	@Override
	public void callAnswered(SipServletResponse outboundResponse) throws ServletException, IOException {
	}

	@Override
	public void callConnected(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	@Override
	public void callCompleted(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	@Override
	public void callDeclined(SipServletResponse outboundResponse) throws ServletException, IOException {
	}

	@Override
	public void callAbandoned(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

//	@Override
//	public void sessionCreated(SipApplicationSessionEvent event) {
//		if (sipLogger.isLoggable(Level.FINER)) {
//			sipLogger.finer(event.getApplicationSession(), Color.GREEN_BOLD_BRIGHT("QueueServlet.sessionCreated"));
//		}
//	}
//
//	@Override
//	public void sessionDestroyed(SipApplicationSessionEvent event) {
//		if (sipLogger.isLoggable(Level.FINER)) {
//			sipLogger.finer(event.getApplicationSession(), Color.RED_BOLD_BRIGHT("QueueServlet.sessionDestroyed..."));
//		}
//
//	}
//
//	@Override
//	public void sessionExpired(SipApplicationSessionEvent event) {
//		if (sipLogger.isLoggable(Level.FINER)) {
//			sipLogger.finer(event.getApplicationSession(), Color.RED_BOLD_BRIGHT("QueueServlet.sessionExpired..."));
//		}
//
//	}
//
//	@Override
//	public void sessionReadyToInvalidate(SipApplicationSessionEvent event) {
//		if (sipLogger.isLoggable(Level.FINER)) {
//			sipLogger.finer(event.getApplicationSession(),
//					Color.RED_BOLD_BRIGHT("QueueServlet.sessionReadyToInvalidate..."));
//		}
//
//	}

}
