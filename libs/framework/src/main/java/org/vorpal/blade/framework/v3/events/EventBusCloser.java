package org.vorpal.blade.framework.v3.events;

import javax.servlet.ServletContextEvent;
import javax.servlet.ServletContextListener;

/// Closes the application's event-bus publishers and subscribers when it stops
/// ([EventBus#unregisterAll]), in every BLADE WAR, SIP or not.
///
/// A SIP application closes them in `AsyncSipServlet`; a plain web application
/// had nothing that did. Its publisher's JMS connection stayed open after
/// undeploy, and the JMS client keeps each open connection in a server-wide
/// table along with the class loader it was opened under, so every undeployed
/// copy of the application stayed loaded. On ashburn's AdminServer on
/// 2026-11-23 each Dashboard redeploy left one more copy in metaspace.
///
/// Declared in the framework JAR's `META-INF/web-fragment.xml`. Listeners stop
/// in the reverse of their start order, and an application's own annotated
/// listeners start after the fragment's, so this runs after them: an
/// application's last event (its stop) is still sent. Closing twice does
/// nothing.
public class EventBusCloser implements ServletContextListener {

	@Override
	public void contextInitialized(ServletContextEvent sce) {
		// Publishers and subscribers are opened by the application and its settings.
	}

	@Override
	public void contextDestroyed(ServletContextEvent sce) {
		EventBus.unregisterAll();
	}
}
