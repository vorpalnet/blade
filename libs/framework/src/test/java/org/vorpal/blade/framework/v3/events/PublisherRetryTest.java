package org.vorpal.blade.framework.v3.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Hashtable;

import javax.jms.Connection;
import javax.jms.ConnectionFactory;
import javax.jms.Destination;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.naming.NameNotFoundException;
import javax.naming.spi.InitialContextFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// A publisher that found no bus when its settings loaded starts publishing
/// once the bus is there, without a reload.
///
/// The rig, 2026-11-27: the AdminServer restarted while both engines, which
/// host the bus, were down. The dashboard's subscriber found the bus a minute
/// later; its publisher stayed `NOT_PROVISIONED` for an hour.
class PublisherRetryTest {

	/// Whether the naming directory below has the bus yet.
	static volatile boolean busUp;

	/// A naming directory that has no bus until [#busUp], then a bus that
	/// accepts a connection.
	public static class Directory implements InitialContextFactory {
		@Override
		public Context getInitialContext(Hashtable<?, ?> env) {
			return (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] { Context.class },
					(proxy, method, args) -> {
						if (!method.getName().equals("lookup")) {
							return null;
						}
						if (!busUp) {
							throw new NameNotFoundException("didn't find subcontext 'jms'");
						}
						String name = String.valueOf(args[0]);
						return name.contains("Factory") ? factory() : stub(Destination.class);
					});
		}

		private static ConnectionFactory factory() {
			return (ConnectionFactory) Proxy.newProxyInstance(ConnectionFactory.class.getClassLoader(),
					new Class<?>[] { ConnectionFactory.class },
					(proxy, method, args) -> method.getName().equals("createConnection") ? stub(Connection.class) : null);
		}

		private static Object stub(Class<?> type) {
			return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> null);
		}
	}

	private String was;

	@BeforeEach
	void directory() {
		was = System.getProperty(Context.INITIAL_CONTEXT_FACTORY);
		System.setProperty(Context.INITIAL_CONTEXT_FACTORY, Directory.class.getName());
		busUp = false;
	}

	@AfterEach
	void restore() {
		EventBus.unregisterAll();
		if (was == null) {
			System.clearProperty(Context.INITIAL_CONTEXT_FACTORY);
		} else {
			System.setProperty(Context.INITIAL_CONTEXT_FACTORY, was);
		}
	}

	@Test
	void aBusThatComesUpLaterIsPublishedTo() throws Exception {
		new InitialContext().close(); // the directory loads
		assertEquals(EventBus.Outcome.NOT_PROVISIONED, EventBus.reconcile(new EventBusSettings(), false),
				"the engines are down when the settings load");
		assertEquals(EventBus.Outcome.NOT_PROVISIONED, EventBus.retryPublisher(), "still down");

		busUp = true;
		assertEquals(EventBus.Outcome.PUBLISHING, EventBus.retryPublisher(),
				"the next tick after the engines start finds the bus");
		assertEquals(EventBus.Outcome.PUBLISHING, EventBus.retryPublisher(), "and leaves a working publisher be");
	}

	@Test
	void offStaysOff() {
		busUp = true;
		EventBusSettings off = new EventBusSettings();
		off.setEnabled(Boolean.FALSE);
		assertEquals(EventBus.Outcome.OFF, EventBus.reconcile(off, false));
		assertEquals(EventBus.Outcome.OFF, EventBus.retryPublisher());
	}

	/// The rig, 2026-11-27 17:20: the Configurator publishes and subscribes to
	/// nothing, so no subscriber's tick ever retried for it. Its own retry thread
	/// runs while the bus is missing, stops once it publishes, and stops at undeploy.
	@Test
	void anApplicationThatOnlyPublishesKeepsRetryingOnItsOwnThread() throws Exception {
		new InitialContext().close();
		assertEquals(EventBus.Outcome.NOT_PROVISIONED, EventBus.reconcile(new EventBusSettings(), false));
		assertTrue(EventBus.isRetrying(), "no bus: a thread retries for it");

		busUp = true;
		assertEquals(EventBus.Outcome.PUBLISHING, EventBus.retryPublisher(), "what that thread calls each minute");
		assertFalse(EventBus.isRetrying(), "publishing: the thread stops");

		EventBus.unregisterAll(); // a fresh start, the bus down again
		busUp = false;
		assertEquals(EventBus.Outcome.NOT_PROVISIONED, EventBus.reconcile(new EventBusSettings(), false));
		assertTrue(EventBus.isRetrying());
		EventBus.unregisterAll();
		assertFalse(EventBus.isRetrying(), "an undeploy stops it, or it would hold the application loaded");
	}
}
