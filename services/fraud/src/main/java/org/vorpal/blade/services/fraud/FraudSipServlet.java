package org.vorpal.blade.services.fraud;

import java.io.IOException;

import javax.servlet.ServletException;
import javax.servlet.annotation.WebListener;
import javax.servlet.sip.SipServletContextEvent;
import javax.servlet.sip.SipServletRequest;

import org.vorpal.blade.framework.Callflow;
import org.vorpal.blade.framework.v3.AsyncSipServlet;
import org.vorpal.blade.framework.v3.configuration.SettingsManager;

/// Fraud Detection's application: loads `fraud.json` and runs the [Detector].
///
/// A SIP application only so it deploys, configures and logs like every other
/// BLADE service. No call is ever routed to it; it reads calls other
/// applications recorded.
@WebListener
@javax.servlet.sip.annotation.SipApplication(distributable = true)
@javax.servlet.sip.annotation.SipServlet(loadOnStartup = 1)
@javax.servlet.sip.annotation.SipListener
public class FraudSipServlet extends AsyncSipServlet {
	private static final long serialVersionUID = 1L;

	static SettingsManager<FraudSettings> settingsManager;
	static Detector detector;

	@Override
	protected void servletCreated(SipServletContextEvent event) throws ServletException, IOException {
		try {
			settingsManager = new SettingsManager<FraudSettings>(event) {
				@Override
				protected FraudSettings sample() {
					return new FraudSettingsSample();
				}

				@Override
				protected void refreshed(FraudSettings config) {
				}
			};
		} catch (Exception ex) {
			if (sipLogger != null) {
				sipLogger.severe("Unable to load fraud.json configuration file.");
				sipLogger.severe(ex);
			}
		}
		detector = Detector.start(() -> settingsManager != null ? settingsManager.getCurrent() : null);
	}

	@Override
	protected void servletDestroyed(SipServletContextEvent event) throws ServletException, IOException {
		if (detector != null) {
			detector.stop();
			detector = null;
		}
		try {
			if (settingsManager != null) {
				settingsManager.unregister();
			}
		} catch (Exception e) {
			// best effort on undeploy
		}
	}

	/// Nothing routes calls here. One that arrives anyway is refused by the framework.
	@Override
	protected Callflow chooseCallflow(SipServletRequest request) throws ServletException, IOException {
		return null;
	}
}
