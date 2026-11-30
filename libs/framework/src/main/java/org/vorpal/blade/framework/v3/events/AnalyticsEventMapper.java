package org.vorpal.blade.framework.v3.events;

import java.util.Date;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// Builds the CloudEvents the framework's own analytics publishes.
///
/// Deliberately a **pure function of its arguments** — no JMS, no JNDI, no
/// `SettingsManager` — so every envelope this system emits can be checked against
/// its declared schema in a plain JVM. `AnalyticsEventMapperTest` does exactly
/// that, which is the only thing standing between the payloads and the schemas
/// drifting apart.
///
/// This was briefly a *translation* layer, turning JPA entities the producer had
/// filled in back into events. That is gone: the producer states facts now, and
/// this is where a fact is shaped. Three things the old wire format got wrong,
/// fixed here rather than carried forward:
///
/// 1. **Start and stop become distinct types.** On the old wire a `Session`
///    start and stop are the same class told apart by whether `destroyed` is
///    null. Every consumer had to infer intent from a null field.
/// 2. **`SessionKey` stops smuggling.** The old object carries the vorpal-id in
///    the primary key's `session_id` slot and the consumer rewrites it to the
///    database key. Here the correlator is in `subject` where it belongs and
///    `session_id` never appears on the wire at all.
/// 3. **`time` is publish time; domain times are fields.** The X-Vorpal-ID `ts`
///    records when the *Vorpal-ID* was created — the birth of the call — not
///    when an individual event happened. Collapsing them would stamp every event
///    in a call with the same instant.
///
/// The correlator is `vorpalId` **plus** the call's birth instant, because a
/// Vorpal-ID is 32 bits and is only checked for uniqueness among *live*
/// sessions: ids are reused, so the pair is an identity where the id alone is
/// only a correlator.
public final class AnalyticsEventMapper {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private AnalyticsEventMapper() {
	}

	/// The CloudEvents `subject` for a call: `<vorpalIdHex>.<tsHex>`.
	///
	/// Both halves are already on the SIP wire. A consumer that only wants the
	/// id splits on the dot.
	public static String subject(long vorpalId, Date created) {
		String id = String.format("%08X", vorpalId);
		return (created == null) ? id : id + "." + Long.toHexString(created.getTime());
	}

	/// `application.started` / `application.stopped`.
	///
	/// `host`, `tenant` and `version` ride only on these two events, never on a
	/// call-scoped one — they describe the instance, and repeating them on every
	/// call would pay for them thousands of times over. The consumer therefore
	/// learns them only when an application event arrives, which may be *after*
	/// the first call event has already created the instance's row; see the
	/// backfill in the analytics service's `ApplicationResolver`.
	public static CloudEvent application(String source, String appName, String domain, String server, String host,
			String tenant, String version, Date started, Date stopped) {

		ObjectNode data = MAPPER.createObjectNode();
		data.put("appName", appName);
		data.put("domain", domain);
		data.put("server", server);
		put(data, "host", host);
		put(data, "tenant", tenant);
		put(data, "version", version);
		put(data, "appStartedAt", started);

		String type = BladeEventTypes.APPLICATION_STARTED;
		if (stopped != null) {
			type = BladeEventTypes.APPLICATION_STOPPED;
			put(data, "stoppedAt", stopped);
		}
		// No subject: application lifecycle is not call-scoped.
		return CloudEvent.create(type, source, null, data, BladeEventCatalog.versionOf(type));
	}

	/// `session.started` / `session.stopped`.
	public static CloudEvent session(String source, long vorpalId, Date created, Date destroyed, String appName,
			String domain, String server, Date appStarted) {

		ObjectNode data = MAPPER.createObjectNode();
		data.put("vorpalId", String.format("%08X", vorpalId));
		put(data, "startedAt", created);
		data.put("appName", appName);
		data.put("domain", domain);
		data.put("server", server);
		put(data, "appStartedAt", appStarted);

		String type = BladeEventTypes.SESSION_STARTED;
		if (destroyed != null) {
			type = BladeEventTypes.SESSION_STOPPED;
			put(data, "stoppedAt", destroyed);
		}
		return CloudEvent.create(type, source, subject(vorpalId, created), data, BladeEventCatalog.versionOf(type));
	}

	/// `session.key` — an index key attached to a call.
	///
	/// Note what is absent: no `session_id`. The old wire object put the
	/// vorpal-id in that slot and the consumer overwrote it with the database
	/// key, one field carrying two meanings with a silent rewrite between them.
	///
	/// **The application identity is not decoration.** A session key may be the
	/// first thing a consumer sees for a call, so it has to be able to resolve the
	/// session — and a session row carries a `NOT NULL` foreign key to the
	/// application. Without these four fields the consumer had nothing to resolve
	/// it with, and the old path papered over that by inserting a stub session
	/// with `application_id = 0`, which violates the constraint unless a row with
	/// id 0 happens to exist.
	public static CloudEvent sessionKey(String source, long vorpalId, Date created, String name, String value,
			String appName, String domain, String server, Date appStarted) {

		ObjectNode data = MAPPER.createObjectNode();
		data.put("vorpalId", String.format("%08X", vorpalId));
		put(data, "startedAt", created);
		data.put("appName", appName);
		data.put("domain", domain);
		data.put("server", server);
		put(data, "appStartedAt", appStarted);
		data.put("name", name);
		data.put("value", value);
		return CloudEvent.create(BladeEventTypes.SESSION_KEY, source, subject(vorpalId, created), data,
				BladeEventCatalog.versionOf(BladeEventTypes.SESSION_KEY));
	}

	/// A named analytics event from the configuration-driven path, its
	/// extracted attributes laid flat in the payload as text fields.
	///
	/// **The type depends on the name.** The declared type when `eventName` is
	/// one the framework defines, so a consumer can select precisely on
	/// `eventType`; [BladeEventTypes#CALL_EVENT] otherwise, with the name in the
	/// payload's `eventName`, which is what keeps an operator's own names in an
	/// app's `analytics.events` configuration flowing without a catalog edit.
	///
	/// @param vorpalId null for a genuinely sessionless event
	public static CloudEvent callEvent(String source, String eventName, Long vorpalId, Date created, Date occurredAt,
			String appName, String domain, String server, Date appStarted,
			java.util.Map<String, String> attributes) {
		return callEvent(source, eventName, vorpalId, created, occurredAt, appName, domain, server, appStarted,
				attributes, null);
	}

	/// [#callEvent], with the call's session keys as one `keys` object beside
	/// the attributes (`"keys": {"caller": "demo"}`): what the application's
	/// session selectors found, the values the call can be found by. Apart, so
	/// an attribute and a key of the same name both reach the wire. Absent when
	/// there are none.
	public static CloudEvent callEvent(String source, String eventName, Long vorpalId, Date created, Date occurredAt,
			String appName, String domain, String server, Date appStarted,
			java.util.Map<String, String> attributes, java.util.Map<String, String> keys) {

		String type = BladeEventTypes.forEventName(eventName);
		ObjectNode fields = MAPPER.createObjectNode();
		if (BladeEventTypes.CALL_EVENT.equals(type)) {
			fields.put("eventName", eventName);
		}
		if (attributes != null) {
			for (java.util.Map.Entry<String, String> entry : attributes.entrySet()) {
				if (entry.getKey() != null) {
					fields.put(entry.getKey(), entry.getValue());
				}
			}
		}
		if (keys != null && !keys.isEmpty()) {
			ObjectNode k = fields.putObject("keys");
			for (java.util.Map.Entry<String, String> entry : keys.entrySet()) {
				if (entry.getKey() != null) {
					k.put(entry.getKey(), entry.getValue());
				}
			}
		}
		return callScoped(source, type, vorpalId, created, occurredAt, appName, domain, server, appStarted, fields);
	}

	/// A call-scoped event: the correlator and the publishing application,
	/// then the event's own fields beside them in one flat object.
	///
	/// **The envelope fields win a collision.** `vorpalId`, `startedAt`,
	/// `occurredAt`, `appName`, `domain`, `server` and `appStartedAt` identify
	/// the call and the publisher; a field of the same name is dropped rather
	/// than allowed to misfile the event. Null fields are dropped too, so a
	/// producer can set an optional value without testing it first.
	///
	/// @param vorpalId null for a genuinely sessionless event
	/// @param fields   the event's own facts; may be null
	public static CloudEvent callScoped(String source, String type, Long vorpalId, Date created, Date occurredAt,
			String appName, String domain, String server, Date appStarted, ObjectNode fields) {

		ObjectNode data = MAPPER.createObjectNode();
		if (vorpalId != null) {
			data.put("vorpalId", String.format("%08X", vorpalId.longValue()));
			put(data, "startedAt", created);
		}
		put(data, "occurredAt", (occurredAt == null) ? new Date() : occurredAt);
		data.put("appName", appName);
		data.put("domain", domain);
		data.put("server", server);
		put(data, "appStartedAt", appStarted);

		if (fields != null) {
			java.util.Iterator<java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode>> it = fields.fields();
			while (it.hasNext()) {
				java.util.Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> field = it.next();
				if (!ENVELOPE.contains(field.getKey()) && field.getValue() != null && !field.getValue().isNull()) {
					data.set(field.getKey(), field.getValue());
				}
			}
		}

		String subject = (vorpalId == null) ? null : subject(vorpalId.longValue(), created);
		return CloudEvent.create(type, source, subject, data, BladeEventCatalog.versionOf(type));
	}

	/// An event that is not about one call, laid out as [#callScoped] lays one
	/// out with no correlator, under its own `subject`.
	///
	/// **The publisher rides on every event.** The analytics sink files each
	/// event under the application instance that published it, found by
	/// `appName`, `domain`, `server` and `appStartedAt`. Without them a trunk
	/// registering or a configuration pushed could not be stored: the insert of
	/// a nameless application failed, and the bus parked the event on its
	/// error queue after the redeliveries ran out.
	///
	/// @param subject the CloudEvents `subject`; may be null
	/// @param fields  the event's own facts; may be null
	public static CloudEvent sessionless(String source, String type, String subject, String appName,
			String domain, String server, Date appStarted, ObjectNode fields) {
		CloudEvent event = callScoped(source, type, null, null, new Date(), appName, domain, server, appStarted,
				fields);
		event.setSubject(subject);
		return event;
	}

	/// The payload names [#callScoped] reserves for the correlator, the
	/// publishing application and the call's scope. A consumer that wants only
	/// the event's own facts (the analytics sink's `payload` column) removes
	/// these.
	public static final java.util.Set<String> ENVELOPE = java.util.Collections.unmodifiableSet(
			new java.util.LinkedHashSet<>(java.util.Arrays.asList("vorpalId", "startedAt", "occurredAt", "appName",
					"domain", "server", "appStartedAt", "tenant", "department")));

	/// Stamp a call event with the call's scope, `tenant` and `department`.
	/// Applied after the event is built, so it overwrites whatever a producer
	/// put under those names: a scope comes from the call, never from the
	/// producer's fields.
	///
	/// @param event a call-scoped event
	/// @param scope the call's scope; null or [CallScope#NONE] leaves both out
	/// @return the event
	public static CloudEvent scoped(CloudEvent event, CallScope scope) {
		if (event != null && event.getData() instanceof ObjectNode) {
			ObjectNode data = (ObjectNode) event.getData();
			data.remove("tenant");
			data.remove("department");
			if (scope != null) {
				put(data, "tenant", scope.getTenant());
				put(data, "department", scope.getDepartment());
			}
		}
		return event;
	}

	private static void put(ObjectNode node, String field, String value) {
		if (value != null && !value.isEmpty()) {
			node.put(field, value);
		}
	}

	/// Domain times go on the wire as ISO-8601 instants, never as epoch
	/// millis — a consumer in another language should not have to know which
	/// epoch or which precision.
	private static void put(ObjectNode node, String field, Date value) {
		if (value != null) {
			node.put(field, java.time.format.DateTimeFormatter.ISO_INSTANT
					.format(java.time.Instant.ofEpochMilli(value.getTime())));
		}
	}
}
