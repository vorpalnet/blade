package org.vorpal.blade.applications.dashboard;

import java.util.concurrent.ScheduledFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.servlet.ServletContextEvent;
import javax.servlet.ServletContextListener;
import javax.servlet.annotation.WebListener;

import org.vorpal.blade.framework.v2.analytics.Analytics;
import org.vorpal.blade.framework.v3.configuration.SettingsManager;
import org.vorpal.blade.framework.v3.events.SubscriptionRegistrar;

/// Registers the dashboard's SettingsManager so it appears on the Admin Portal
/// deck and its configuration is Configurator-editable. The live settings are
/// stashed on the ServletContext so the data servlet reads current values
/// without a redeploy, beside the [AnalyticsStore] that owns the JPA factory.
@WebListener
public class DashboardSettingsStartup implements ServletContextListener {

	public static final String SETTINGS_ATTR = "org.vorpal.blade.dashboard.settings";

	/// The live settings, or null before they are registered.
	@SuppressWarnings("unchecked")
	static DashboardSettings settings(javax.servlet.ServletContext context) {
		Object sm = context.getAttribute(SETTINGS_ATTR);
		return (sm instanceof SettingsManager) ? ((SettingsManager<DashboardSettings>) sm).getCurrent() : null;
	}

	private static final Logger logger = Logger.getLogger(DashboardSettingsStartup.class.getName());

	private SettingsManager<DashboardSettings> settingsManager;
	private SubscriptionRegistrar ops;
	private ScheduledFuture<?> sampling;

	@Override
	public void contextInitialized(ServletContextEvent sce) {
		try {
			settingsManager = new SettingsManager<DashboardSettings>(sce) {
				@Override
				protected DashboardSettings sample() {
					return new DashboardSettingsSample();
				}

				@Override
				protected void refreshed(DashboardSettings config) {
				}
			};
			sce.getServletContext().setAttribute(SETTINGS_ATTR, settingsManager);
			logger.info("dashboard settings registered");
		} catch (Exception e) {
			logger.log(Level.SEVERE, "dashboard settings failed to register", e);
		}
		sce.getServletContext().setAttribute(AnalyticsStore.ATTR, new AnalyticsStore());
		// After the settings, not in a listener of its own: the settings carry
		// any `events.providerUrl` override, and a separate listener could start
		// first and look in the wrong place (the container does not order
		// annotated listeners).
		// What is open now, from the stored events, before the live events follow it.
		replayIssues((AnalyticsStore) sce.getServletContext().getAttribute(AnalyticsStore.ATTR));
		ops = SubscriptionRegistrar.named(OpsFeed.SUBSCRIPTION).types(OpsFeed.TYPES).live()
				.start(sce.getServletContext(), OpsFeed.FEED);
		// The dashboard publishes facts of its own now (AppSampling), so it
		// announces itself like any application: every event's row resolves to
		// this instance by its start time, and without one each would mint a
		// new application row.
		Analytics.applicationStart();
		Notifier.settings = () -> settingsManager == null ? null : settingsManager.getCurrent();
		sampling = AppSampling.start(Notifier.settings);
	}

	/// How far back the replay reads: as far as the history looks for an issue
	/// still open ([AnalyticsReports#ISSUE_LOOKBACK_MS]).
	private void replayIssues(AnalyticsStore store) {
		try {
			DashboardSettings settings = settingsManager == null ? null : settingsManager.getCurrent();
			AnalyticsReports reports = store.reports(settings == null ? "jdbc/BladeAnalytics" : settings.getAnalyticsDataSource());
			java.util.List<org.vorpal.blade.framework.v3.events.CloudEvent> history = new java.util.ArrayList<>();
			for (Object[] r : reports.issueEvents(new java.util.Date(System.currentTimeMillis() - AnalyticsReports.ISSUE_LOOKBACK_MS))) {
				org.vorpal.blade.framework.v3.events.CloudEvent e = OpsFeed.fromStored(r);
				if (e != null) {
					history.add(e);
				}
			}
			OpsFeed.FEED.replay(history);
			logger.info("dashboard: issues rebuilt from " + history.size() + " stored events");
		} catch (Exception e) {
			logger.log(Level.WARNING, "dashboard: issues not rebuilt from the stored events; Live shows them from their next event", e);
		}
	}

	@Override
	public void contextDestroyed(ServletContextEvent sce) {
		if (sampling != null) {
			sampling.cancel(false);
			sampling = null;
		}
		try {
			CrashRestarts.leaving((javax.management.MBeanServer) new javax.naming.InitialContext()
					.lookup("java:comp/env/jmx/domainRuntime"), System.currentTimeMillis());
		} catch (Throwable t) {
			CrashRestarts.leaving(null, System.currentTimeMillis());
		}
		Notifier.shutdown();
		Analytics.applicationStop();
		if (ops != null) {
			ops.stop();
		}
		Object store = sce.getServletContext().getAttribute(AnalyticsStore.ATTR);
		if (store instanceof AnalyticsStore) {
			((AnalyticsStore) store).close();
		}
		sce.getServletContext().removeAttribute(AnalyticsStore.ATTR);
		sce.getServletContext().removeAttribute(SETTINGS_ATTR);
		if (settingsManager != null) {
			try {
				settingsManager.unregister();
			} catch (Exception e) {
				logger.log(Level.WARNING, "dashboard settings unregister error", e);
			} finally {
				settingsManager = null;
			}
		}
	}
}
