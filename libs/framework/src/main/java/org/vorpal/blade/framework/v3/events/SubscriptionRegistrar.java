package org.vorpal.blade.framework.v3.events;

import java.util.List;
import java.util.function.Supplier;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v2.logging.Logger;

/// Keeps one consumer's subscription matching the catalog for as long as the
/// application is deployed.
///
/// **This is the piece that replaces `@MessageDriven` for an application.** An
/// MDB's activation config is a set of compile-time constants, so the only way
/// to change what a consumer listens to was to regenerate its source and
/// redeploy its WAR. A consumer built on this declares what it wants once, and
/// an operator can change it in the catalog afterwards.
///
/// A consuming application starts one of these per subscription from a
/// `ServletContextListener`, through [#named], and stops it on the way out.
/// [EventSourceGenerator] emits exactly that, so a generated consumer and a
/// hand-written one have the same shape.
///
/// ## What it does on a tick
///
/// Ask for the types wanted now, build the broker-side selector from them, and
/// hand both to [EventBus#reconcileSubscriber], which rebuilds the subscription
/// only if something that matters actually changed. Everything else is
/// reporting: a subscription that cannot be established says so loudly and
/// keeps trying, because a consumer silently receiving nothing is the failure
/// this whole area kept producing.
public final class SubscriptionRegistrar {

	/// How often to check whether the catalog now wants something different.
	/// Matches [EventCatalogFile]'s own reload throttle — checking faster than
	/// the catalog can change would only re-read the same answer.
	private static final long WATCH_INTERVAL_MS = 10_000L;

	private final String subscriptionName;
	private final Supplier<List<String>> types;
	private final java.util.function.BooleanSupplier durable;
	private final EventSubscriber.Handler handler;
	private final int batchSize;
	private final long batchMillis;

	private volatile boolean running;

	/// Consume only while this holds; null for always. See [Builder#when].
	private java.util.function.BooleanSupplier when;

	/// Removing this subscription from the broker while [#when] is false.
	private EventSubscriber discarder;

	/// Also take every call event but these types; null for off. See
	/// [Builder#callEventsExcept].
	private Supplier<List<String>> callEventsExcept;

	/// Whether "not provisioned" has been said, so it is said once.
	private volatile boolean notProvisionedSaid;
	private Thread watchdog;

	private SubscriptionRegistrar(String subscriptionName, Supplier<List<String>> types,
			java.util.function.BooleanSupplier durable, EventSubscriber.Handler handler, int batchSize,
			long batchMillis) {
		this.subscriptionName = subscriptionName;
		this.types = types;
		this.durable = durable;
		this.handler = handler;
		this.batchSize = batchSize;
		this.batchMillis = batchMillis;
	}

	/// Begin describing a subscription.
	///
	/// ```java
	/// registrar = SubscriptionRegistrar.named("blade-agent-console")
	///         .types(BladeEventTypes.CALL_UTTERANCE, BladeEventTypes.CALL_RISK_ASSESSED)
	///         .live()
	///         .start(context, handler);
	/// ```
	///
	/// Stop it with [#stop] from the same listener's `contextDestroyed`.
	///
	/// @param subscriptionName this SUBSCRIBER's name, never an event type's.
	///                         The broker knows the subscription by it, and its
	///                         counters are named for it
	public static Builder named(String subscriptionName) {
		return new Builder(subscriptionName);
	}

	/// What a subscription wants, stated once. Defaults: durable, one event per
	/// transaction.
	public static final class Builder {

		private final String name;
		private List<String> types;
		private Supplier<List<String>> computed;
		private boolean durable = true;
		private int batchSize = 1;
		private java.util.function.BooleanSupplier when;
		private Supplier<List<String>> callEventsExcept;

		private Builder(String name) {
			this.name = name;
		}

		/// The types this consumer handles.
		///
		/// **The catalog may override them.** When the catalog declares a
		/// subscription of this name, its types and its durability win, so an
		/// operator can change what a running consumer hears. An empty type
		/// list there switches the consumer off. With no declaration the
		/// consumer takes what it was built for, which is what makes a fresh
		/// domain work.
		public Builder types(String... types) {
			return types(java.util.Arrays.asList(types));
		}

		/// @see #types(String...)
		public Builder types(List<String> types) {
			this.types = types;
			this.computed = null;
			return this;
		}

		/// Types the application computes itself, asked again on every
		/// reconcile. The catalog's subscription entry is not consulted: this
		/// is for a consumer whose wants are derived, like the analytics sink,
		/// which takes every type the catalog marks persisted.
		public Builder typesFrom(Supplier<List<String>> types) {
			this.computed = types;
			this.types = null;
			return this;
		}

		/// Not durable: hear events only while deployed. Right for a screen,
		/// where an event replayed after a restart is stale rather than late.
		public Builder live() {
			this.durable = false;
			return this;
		}

		/// Events per transaction. 1 (the default) for an actor, which acts
		/// on each event; more for a sink, which cannot afford a commit per
		/// row. A handler that throws rolls its whole batch back.
		public Builder batch(int size) {
			this.batchSize = Math.max(1, size);
			return this;
		}

		/// Consume only while `condition` holds, asked again on every reconcile.
		/// While it does not, the subscription is removed from the broker,
		/// durable or not, backlog and all, so nothing piles up for a consumer
		/// that has nowhere to put it ([EventSubscriber#discard]). Nothing is
		/// logged here: the condition's owner says why. The analytics sink uses
		/// it to wait for a database somebody has set up; a database that is set
		/// up but down must keep the condition true, so its backlog survives.
		public Builder when(java.util.function.BooleanSupplier condition) {
			this.when = condition;
			return this;
		}

		/// Also take every call event, of any type, except the types `except`
		/// names (asked again on every reconcile). A call event is one about a
		/// single call, marked by its publisher; this is how the analytics sink
		/// persists an application's own call events without a catalog
		/// declaration, while an operator can still switch a type off.
		public Builder callEventsExcept(Supplier<List<String>> except) {
			this.callEventsExcept = except;
			return this;
		}

		/// Subscribe now and keep the subscription matching the catalog until
		/// [SubscriptionRegistrar#stop].
		///
		/// @param context this application's servlet context, for the
		///                subscription's counters; may be null
		/// @param handler what to do with each batch
		public SubscriptionRegistrar start(javax.servlet.ServletContext context, EventSubscriber.Handler handler) {
			if (context != null) {
				meter(context, name);
			}
			String subscriptionName = name;
			boolean coded = durable;
			if (computed != null) {
				return SubscriptionRegistrar.start(subscriptionName, computed, () -> coded, handler, batchSize,
						EventSubscriber.DEFAULT_BATCH_MILLIS, when, callEventsExcept);
			}
			List<String> built = (types == null) ? java.util.Collections.<String>emptyList() : types;
			Supplier<List<String>> wanted = () -> {
				List<String> fromCatalog = EventCatalogFile.declaredTypes(subscriptionName);
				return (fromCatalog != null) ? fromCatalog : built;
			};
			// Durability follows the catalog when the operator has declared this
			// subscription, because it is an operational decision rather than a
			// property of the code: a durable actor that has been down for a while
			// wakes to stale facts it should probably not act on, and whether that
			// matters depends on what the actor does.
			java.util.function.BooleanSupplier durability = () -> {
				EventSubscription declared = EventCatalogFile.declaredSubscription(subscriptionName);
				return (declared == null) ? coded : declared.isDurable();
			};
			return SubscriptionRegistrar.start(subscriptionName, wanted, durability, handler, batchSize,
					EventSubscriber.DEFAULT_BATCH_MILLIS, when, callEventsExcept);
		}
	}

	/// Register this subscription's counters with the application's metrics.
	/// [Builder#start] does this; call it directly only for a subscription
	/// started some other way.
	///
	/// The counters are the answer to "is this consumer actually doing
	/// anything", which the log alone cannot give once an application has been
	/// up for a week. **`failed` is the one worth watching**: it counts
	/// messages in a batch that was rolled back, each of which the broker will
	/// redeliver and eventually park on the error destination.
	///
	/// Counters are named per subscription rather than labelled, because two
	/// subscriptions in one application would otherwise have to agree on a
	/// label set at registration time — and the second one to register would
	/// silently get the first one's. Never fatal: an application that cannot
	/// count must still consume.
	public static void meter(javax.servlet.ServletContext context, String subscriptionName) {
		try {
			org.vorpal.blade.framework.v3.metrics.MetricsRegistry metrics =
					org.vorpal.blade.framework.v3.metrics.MetricsRegistry.from(context);
			if (metrics == null) {
				return;
			}
			EventBus.setSubscriberMeters(subscriptionName,
					metrics.counter("events.received." + subscriptionName,
							"CloudEvents taken off the bus by this subscription").series(),
					metrics.counter("events.handled." + subscriptionName,
							"CloudEvents this subscription committed").series(),
					metrics.counter("events.failed." + subscriptionName,
							"CloudEvents in a batch this subscription rolled back. Each one is "
									+ "redelivered, and repeats end up on the error destination.")
							.series());
		} catch (Throwable t) {
			warning("events: '" + subscriptionName + "' consume counters unavailable: " + t);
		}
	}

	private static SubscriptionRegistrar start(String subscriptionName, Supplier<List<String>> types,
			java.util.function.BooleanSupplier durable, EventSubscriber.Handler handler, int batchSize,
			long batchMillis, java.util.function.BooleanSupplier when, Supplier<List<String>> callEventsExcept) {

		SubscriptionRegistrar registrar = new SubscriptionRegistrar(subscriptionName, types, durable, handler,
				batchSize, batchMillis);
		registrar.when = when;
		registrar.callEventsExcept = callEventsExcept;
		registrar.running = true;

		// Reconcile once synchronously, so the log line reports the state the
		// application actually started in rather than one it will reach.
		registrar.reconcile(true);

		registrar.watchdog = new Thread(() -> {
			while (registrar.running) {
				try {
					Thread.sleep(WATCH_INTERVAL_MS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
				registrar.reconcile(false);
			}
		}, "blade-subscription-" + subscriptionName);
		registrar.watchdog.setDaemon(true);
		registrar.watchdog.start();
		return registrar;
	}

	/// Stop watching and close the subscription.
	///
	/// The durable subscription itself is left registered with the broker: that
	/// is what makes it durable, and it is how events accumulate for a consumer
	/// being redeployed rather than retired.
	public void stop() {
		running = false;
		if (watchdog != null) {
			watchdog.interrupt();
		}
		EventBus.unregisterSubscriber(subscriptionName);
		endDiscard();
	}

	private void endDiscard() {
		if (discarder != null) {
			discarder.close();
			discarder = null;
		}
	}

	/// Never throws.
	///
	/// It used to, and the consequence was worse than the failure it was
	/// reporting: this runs from `contextInitialized`, so an exception escaping
	/// here fails the whole application's deployment. A consumer that cannot
	/// reach the bus yet should say so and keep trying on the next tick — the
	/// bus may simply not be provisioned on this domain — not take the
	/// application down with it.
	private void reconcile(boolean announce) {
		try {
			if (when != null && !when.getAsBoolean()) {
				EventBus.unsubscribeSubscriber(subscriptionName);
				if (discarder == null) {
					EventSubscriber d = new EventSubscriber(EventBus.CONNECTION_FACTORY_JNDI, EventBus.TOPIC_JNDI,
							subscriptionName, null, durable.getAsBoolean(), null);
					try {
						d.discard();
					} catch (Exception e) {
						d.close();
						throw e;
					}
					discarder = d;
				} else {
					discarder.retryUnattached();
				}
				return;
			}
			endDiscard();
			List<String> wanted = types.get();

			if ((wanted == null || wanted.isEmpty()) && callEventsExcept == null) {
				// Stop consuming rather than subscribe with no selector. They
				// are opposite meanings that would otherwise collide here: an
				// empty type list is an operator saying "none", while a null
				// selector tells the broker "send everything". Getting this
				// backwards would turn switching a consumer off into
				// subscribing it to the entire bus.
				if (EventBus.unregisterSubscriber(subscriptionName) || announce) {
					warning("events: '" + subscriptionName + "' wants no event types and is not "
							+ "consuming. Declare types for it in the catalog to switch it back on.");
				}
				return;
			}

			String selector = selectorFor(subscriptionName, wanted, callEventsExcept);

			boolean rebuilt = EventBus.reconcileSubscriber(subscriptionName, EventBus.CONNECTION_FACTORY_JNDI,
					EventBus.TOPIC_JNDI, selector, durable.getAsBoolean(), handler, batchSize, batchMillis);

			EventSubscriber live = EventBus.subscriberFor(subscriptionName);

			// Every tick, re-attach any distributed-topic member that is available
			// but not being consumed. A member's attach can lose the one-active-
			// consumer race to a peer, and without this the survivor would never
			// take the partition over when that peer leaves — the failure that
			// left a single-node cluster silently not indexing.
			if (live != null) {
				live.retryUnattached();
				// The bus answers this subscriber, so a publisher that found
				// no bus when the settings loaded can find it now.
				EventBus.retryPublisher();
			}

			if (rebuilt || announce) {
				int count = (wanted == null) ? 0 : wanted.size();
				info("events: '" + subscriptionName + "' subscribed to " + EventBus.TOPIC_JNDI + ", "
						+ (selector == null
								? "taking every event and filtering in code (" + count
										+ " types wanted, too many for a selector)"
								: "filtering at the broker for " + count + " event type"
										+ (count == 1 ? "" : "s")
										+ (callEventsExcept == null ? "" : " and every call event"))
						+ (live == null ? "" : "; consumers=" + live.getConsumerCount()));
			}
		} catch (Throwable t) {
			EventBusSettings settings = SettingsManager.getEventBus();
			boolean asked = settings != null && Boolean.TRUE.equals(settings.isEnabled());
			if (t instanceof javax.naming.NamingException) {
				// Perhaps the bus is elsewhere: on the AdminServer it lives on the
				// engine cluster, which may only now be running. The next tick
				// uses whatever this finds.
				EventBus.locate(EventBus.TOPIC_JNDI);
			}
			if (t instanceof javax.naming.NamingException && !asked) {
				// The bus was never provisioned here and nobody asked for it: say
				// so once, and keep checking quietly, so provisioning it later
				// starts this consumer without a redeploy.
				if (!notProvisionedSaid) {
					notProvisionedSaid = true;
					info("events: event bus not provisioned; '" + subscriptionName
							+ "' is not subscribing until it is");
				}
				return;
			}
			severe("events: could not establish the '" + subscriptionName + "' subscription — THIS "
					+ "CONSUMER IS RECEIVING NOTHING: " + t);
		}
	}

	/// The broker-side filter for a set of types.
	///
	/// Built through [EventSubscription#selector] rather than assembled here,
	/// so every consumer's selector is produced by the code that also decides
	/// what the publisher stamps. A selector written twice is a selector that
	/// eventually disagrees.
	///
	/// With `callEventsExcept`, the named types OR any call event not excepted.
	/// Either half too large for a selector makes the whole null: the consumer
	/// then takes everything and filters in code.
	static String selectorFor(String subscriptionName, List<String> types,
			Supplier<List<String>> callEventsExcept) {
		String named = null;
		if (types != null && !types.isEmpty()) {
			EventSubscription subscription = new EventSubscription(subscriptionName);
			subscription.setSelectorMode(SelectorMode.DERIVED);
			subscription.setTypes(types);
			named = subscription.selector();
			if (named == null) {
				return null;
			}
		}
		if (callEventsExcept == null) {
			return named;
		}
		String calls = EventSubscription.callEventsSelector(callEventsExcept.get());
		if (calls == null) {
			return null;
		}
		return (named == null) ? calls : "(" + named + ") OR (" + calls + ")";
	}

	/// Logging that works in an application with no SIP servlet.
	///
	/// `SettingsManager.getSipLogger()` returns null until a SIP servlet has
	/// initialized, and some applications on this bus have none at all —
	/// `services/events` is HTTP and JMS only. A null logger here is how a
	/// failure report turned into a NullPointerException *inside the catch
	/// block that was reporting it*, which then escaped `contextInitialized`
	/// and failed the deployment. The diagnostic must never be the thing that
	/// breaks.
	private static void info(String message) {
		Logger sip = SettingsManager.getSipLogger();
		if (sip != null) {
			sip.info(message);
		} else {
			FALLBACK.info(message);
		}
	}

	private static void warning(String message) {
		Logger sip = SettingsManager.getSipLogger();
		if (sip != null) {
			sip.warning(message);
		} else {
			FALLBACK.warning(message);
		}
	}

	private static void severe(String message) {
		Logger sip = SettingsManager.getSipLogger();
		if (sip != null) {
			sip.severe(message);
		} else {
			FALLBACK.severe(message);
		}
	}

	private static final java.util.logging.Logger FALLBACK =
			java.util.logging.Logger.getLogger(SubscriptionRegistrar.class.getName());
}
