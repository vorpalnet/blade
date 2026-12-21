-- BLADE Analytics schema — MySQL / InnoDB.
--
-- This file and its Oracle sibling are maintained side by side and kept in step
-- by a test, not by a generator. (The Oracle file used to claim it was
-- "generated from" this one. Nothing generated it, and the two had drifted far
-- enough apart that the Oracle side could not be written to at all.)
--
-- Design notes:
--   * NO key is assigned by the database. Every id is a 64-bit hash of the
--     row's natural key, computed by the writer — see the framework's
--     v3.analytics.NaturalKey, which also explains why. The natural-key
--     UNIQUE constraints below are retained on purpose: they are what turn a
--     hash
--     collision into a failed insert instead of two calls silently becoming
--     one row.
--   * TWO KINDS OF TIMESTAMP live here, and conflating them is a bug waiting
--     to happen. `applications.created` and `sessions.created` are IDENTITY:
--     they feed the row's key and exist to disambiguate an X-Vorpal-ID that
--     is only 32 bits and gets reused. `events.created` is a FACT ABOUT TIME
--     — when that event occurred — and is what a report groups by. A
--     callStarted occurs after the session it belongs to was born, so those
--     columns legitimately differ. Never recompute a key from a stored
--     identity timestamp; read the row's id instead.
--   * created/destroyed are DATETIME (not TIMESTAMP) to dodge the 2038 limit.
--   * DATETIME(3) wherever a column takes part in a natural key. The wire
--     carries ISO-8601 instants with milliseconds, and a DATETIME(0) column
--     silently truncates them — which, now that the timestamp is an input to
--     the key, would make two nodes compute two different ids for one call.
--   * `events.application_id` is a plain FK (no cascade); event cleanup flows
--     applications -> sessions -> events, plus time-based retention.
--   * Table names are plural — `session` (singular) is a reserved word in
--     Oracle, so the whole set is pluralized for portability and consistency.
--
-- Database creation:
--     CREATE DATABASE IF NOT EXISTS vorpal;   -- or JDBC createDatabaseIfNotExist=true

DROP TABLE IF EXISTS events;
DROP TABLE IF EXISTS session_keys;
DROP TABLE IF EXISTS sessions;
DROP TABLE IF EXISTS applications;

-- application instances — unique deployments in time
CREATE TABLE applications(
   -- hash of (name, domain, server, created); never auto-assigned
   id BIGINT NOT NULL,
   CONSTRAINT application_pk PRIMARY KEY(id),
   name VARCHAR(32) NOT NULL,          -- e.g. 'transfer' (no version)
   version VARCHAR(16) DEFAULT NULL,   -- e.g. '1.0.1'
   host VARCHAR(128) DEFAULT NULL,     -- e.g. engine1.replicated.vorpal.org
   domain VARCHAR(64) DEFAULT NULL,    -- weblogic cluster domain; not DNS
   server VARCHAR(64) DEFAULT NULL,    -- weblogic server name; not hostname
   tenant VARCHAR(64) DEFAULT NULL,    -- customer code for multi-tenant RLS; NULL = single-tenant
   created DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
   destroyed DATETIME(3) NULL DEFAULT NULL,
   comments TEXT NULL,                 -- user-defined data (JSON)

   -- An application INSTANCE is one app, on one server, with one configuration —
   -- a restart is a new instance, deliberately. These four columns are the
   -- identity, and the id above is their hash. Keeping the constraint means a
   -- hash collision fails loudly here rather than merging two instances.
   CONSTRAINT application_natural_uk UNIQUE (name, domain, server, created),

   -- tenant discriminator: session/event rows reach their tenant via
   -- application_id; this index keeps the RLS predicate (tenant = :TENANT) cheap.
   INDEX idx_application_tenant (tenant)
);

CREATE TABLE sessions(
   -- hash of (cluster_name, vorpal_id, created)
   id BIGINT NOT NULL,
   CONSTRAINT session_pk PRIMARY KEY(id),

   application_id BIGINT NOT NULL,
   CONSTRAINT session_fk1 FOREIGN KEY (application_id)
      REFERENCES applications(id) ON DELETE CASCADE,

   -- cluster_name is the hosting-environment id, stamped by the analytics
   -- server from its service config (AnalyticsConfig.domainId) — it
   -- differentiates domains whose WebLogic names are not unique (e.g. ten
   -- clusters all named SIPREC). vorpal_id is the call's environment-unique
   -- X-Vorpal-ID. Together they keep a call unique when several environments
   -- share one analytics DB.
   cluster_name VARCHAR(64) NOT NULL,
   vorpal_id    BIGINT      NOT NULL,

   -- Millisecond precision is load-bearing: this column is an input to the
   -- primary key, and the wire carries milliseconds. It is also what keeps the
   -- correlator unique over time — the X-Vorpal-ID is 32 bits and is reused.
   created   DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),  -- real call-start time
   destroyed DATETIME(3) NULL DEFAULT NULL,                      -- NULL while open
   tenant    VARCHAR(64) NULL DEFAULT NULL,  -- the call's tenant when it opened (X-Vorpal-ID tn)

   CONSTRAINT session_natural_uk UNIQUE (cluster_name, vorpal_id, created),

   -- No constraint keeps one open session per correlator: the id is reused,
   -- so two calls can hold it at once. The key above keeps them apart.
   INDEX idx_session_correlator (cluster_name, vorpal_id, destroyed),
   INDEX idx_session_created (created),
   INDEX idx_session_app_created (application_id, created)
);

-- index keys referencing a session (selectors, e.g. 'Cisco-Gucid' or 'caller')
CREATE TABLE session_keys(
   session_id BIGINT NOT NULL,
   CONSTRAINT session_key_fk1 FOREIGN KEY (session_id)
      REFERENCES sessions(id) ON DELETE CASCADE,
   name VARCHAR(64) NOT NULL,
   value VARCHAR(128) NOT NULL,
   CONSTRAINT session_key_pk PRIMARY KEY(session_id, name, value),
   INDEX idx_session_key_lookup (name, value)
);

-- events associated with a session (and/or application for sessionless events)
CREATE TABLE events(
   -- hash of event_uid: a redelivered event computes the key it already has and
   -- collides with its own row, so replay is a no-op rather than a duplicate.
   id BIGINT NOT NULL,
   CONSTRAINT event_pk PRIMARY KEY(id),

   application_id BIGINT NOT NULL,
   CONSTRAINT event_fk1 FOREIGN KEY (application_id)
      REFERENCES applications(id),                 -- plain FK (no cascade); see header

   session_id BIGINT NULL,                        -- null for sessionless events
   CONSTRAINT event_fk2 FOREIGN KEY (session_id)
      REFERENCES sessions(id) ON DELETE CASCADE,

   -- The event name, inline. It lived in an event_types lookup table for a
   -- while; that saved a few bytes a row and cost an interning cache, a race
   -- between cluster members creating the same lookup row, and a join on every
   -- read. Sixty-four characters is cheaper than all three.
   type VARCHAR(64) NOT NULL,

   -- The CloudEvent id this row was built from. NOT NULL, because the primary
   -- key is derived from it. Kept alongside the key because the derivation is
   -- one way and an operator holding an id from a producer log has to be able
   -- to find the row.
   event_uid CHAR(36) NOT NULL,
   CONSTRAINT event_uid_uk UNIQUE (event_uid),

   -- DATETIME, not TIMESTAMP: the 2038 limit the header calls out applies here
   -- too, and this column was the one place it had been missed.
   created DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),

   -- Who may see this event: the call's tenant and department when it was
   -- published, from X-Vorpal-ID. NULL when the call carried none; a reader
   -- falls back to applications.tenant (the deployment's blade.tenant).
   tenant VARCHAR(64) NULL DEFAULT NULL,
   department VARCHAR(64) NULL DEFAULT NULL,

   -- The event's attributes as one JSON object of name to value. This replaced
   -- an attributes/attribute_names pair that cost one insert per attribute on
   -- write and a two-table join plus a string-to-number cast on read.
   payload JSON NULL,

   INDEX idx_event_session (session_id, created),
   INDEX idx_event_type_created (type, created),
   INDEX idx_event_created (created),
   INDEX idx_event_scope (tenant, department, created),

   -- Values are numbers, or numeric strings in rows written before the flat
   -- payload. The reader's common question is numeric, so the cast lives in an
   -- index rather than in every query. MySQL 8.0.13+ for functional indexes.
   INDEX idx_event_risk ((CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.riskScore'))
                               AS DECIMAL(6,4))))
);


-- ─────────────────────────────────────────────────────────────────────────
-- The call catalog (proto/catalog)
-- ─────────────────────────────────────────────────────────────────────────
-- A searchable cache of the recording archive, rebuilt by reading the
-- archive again; nothing here is the only copy. One row per conversation,
-- attribute, utterance (redacted text), protected value (a keyed hash, never
-- the value) and label. The full-text index on BLADE_UTTERANCE.TEXT is
-- optional and made by the catalog itself when its fullText setting is on.
CREATE TABLE BLADE_CONVERSATION (
   CONVERSATION      VARCHAR(64) NOT NULL PRIMARY KEY,
   CALL_ID           VARCHAR(64),
   EPOCH_UTC         DATETIME(3),
   DURATION_MS       BIGINT,
   COMPLETE          SMALLINT,
   INCOMPLETE_REASON VARCHAR(400),
   FROM_NUMBER       VARCHAR(64),
   TO_NUMBER         VARCHAR(64),
   UTTERANCES        BIGINT,
   HOLDS             BIGINT,
   MOVES             BIGINT,
   KINDS             VARCHAR(400),
   NODE              VARCHAR(64),
   INDEXED_UTC       DATETIME(3),
   INDEX_VERSION     BIGINT
);
CREATE INDEX BLADE_CONVERSATION_EPOCH ON BLADE_CONVERSATION (EPOCH_UTC);
CREATE INDEX BLADE_CONVERSATION_CALL ON BLADE_CONVERSATION (CALL_ID);
CREATE INDEX BLADE_CONVERSATION_FROM ON BLADE_CONVERSATION (FROM_NUMBER);
CREATE INDEX BLADE_CONVERSATION_TO ON BLADE_CONVERSATION (TO_NUMBER);

CREATE TABLE BLADE_CONVERSATION_ATTR (
   CONVERSATION VARCHAR(64) NOT NULL,
   NAME         VARCHAR(64) NOT NULL,
   VALUE        VARCHAR(400),
   PRIMARY KEY (CONVERSATION, NAME)
);
CREATE INDEX BLADE_CONVERSATION_ATTR_NV ON BLADE_CONVERSATION_ATTR (NAME, VALUE);

CREATE TABLE BLADE_UTTERANCE (
   CONVERSATION VARCHAR(64) NOT NULL,
   TRANSCRIPT   VARCHAR(32) NOT NULL,
   SEQUENCE     BIGINT NOT NULL,
   PARTY        VARCHAR(64),
   START_MS     BIGINT,
   END_MS       BIGINT,
   TEXT         VARCHAR(4000),
   KINDS        VARCHAR(200),
   PRIMARY KEY (CONVERSATION, TRANSCRIPT, SEQUENCE)
);

CREATE TABLE BLADE_PROTECTED (
   CONVERSATION VARCHAR(64) NOT NULL,
   KIND         VARCHAR(64) NOT NULL,
   DIGEST       VARCHAR(64) NOT NULL,
   PRIMARY KEY (CONVERSATION, KIND, DIGEST)
);
CREATE INDEX BLADE_PROTECTED_DIGEST ON BLADE_PROTECTED (DIGEST);

CREATE TABLE BLADE_LABEL (
   CONVERSATION      VARCHAR(64) NOT NULL,
   LABEL             VARCHAR(64) NOT NULL,
   CONFIDENCE        DOUBLE PRECISION,
   SOURCE            VARCHAR(64) NOT NULL,
   EVIDENCE_SEQUENCE BIGINT,
   PRIMARY KEY (CONVERSATION, LABEL, SOURCE)
);
CREATE INDEX BLADE_LABEL_LABEL ON BLADE_LABEL (LABEL);

-- Annotations on a call's transcript: comments and suggested corrections a
-- reviewer anchors to words, as in a word processor. A separate layer: the
-- recording, its manifest and its transcript are never changed by them.
-- An anchor is a transcript id, a line (SEQUENCE) and a word range; no word
-- range means the whole line. THREAD names the root of a reply. A delete
-- only sets DELETED, so replies and the access record keep their anchor.
CREATE TABLE BLADE_ANNOTATION (
   ID           VARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR(64) NOT NULL,
   TRANSCRIPT   VARCHAR(32) NOT NULL,
   SEQUENCE     BIGINT NOT NULL,
   FIRST_WORD   BIGINT,
   LAST_WORD    BIGINT,
   QUOTE        VARCHAR(1000),
   KIND         VARCHAR(16) NOT NULL,
   BODY         VARCHAR(4000),
   THREAD       VARCHAR(36),
   AUTHOR       VARCHAR(128) NOT NULL,
   VISIBILITY   VARCHAR(16) NOT NULL,
   VIS_GROUP    VARCHAR(128),
   CREATED      DATETIME(3) NOT NULL,
   EDITED       DATETIME(3),
   RESOLVED     DATETIME(3),
   RESOLVED_BY  VARCHAR(128),
   DELETED      DATETIME(3)
);
CREATE INDEX BLADE_ANNOTATION_CONV ON BLADE_ANNOTATION (CONVERSATION);

-- Legal holds: a call that must not be deleted while a matter is open. One row
-- per hold; a hold is released, never deleted, so the history of who held a
-- call and why survives the release. Anything that deletes recordings refuses a
-- conversation with an unreleased hold.
CREATE TABLE BLADE_HOLD (
   ID           VARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR(64) NOT NULL,
   MATTER       VARCHAR(200) NOT NULL,
   PLACED_BY    VARCHAR(128) NOT NULL,
   PLACED       DATETIME(3) NOT NULL,
   RELEASED_BY  VARCHAR(128),
   RELEASED     DATETIME(3)
);
CREATE INDEX BLADE_HOLD_CONV ON BLADE_HOLD (CONVERSATION);

-- Call summaries: the model's draft and every edit a person made to it. One row
-- per version; the newest is the summary shown. A summary is a reading of the
-- call, not the record, so editing it changes nothing recorded, and the rows
-- keep who wrote each version and when.
-- applied-if: table BLADE_SUMMARY
CREATE TABLE BLADE_SUMMARY (
   ID           VARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR(64) NOT NULL,
   TEXT         VARCHAR(4000) NOT NULL,
   SOURCE       VARCHAR(16) NOT NULL,
   AUTHOR       VARCHAR(128) NOT NULL,
   CREATED      DATETIME(3) NOT NULL
);
CREATE INDEX BLADE_SUMMARY_CONV ON BLADE_SUMMARY (CONVERSATION);

-- Quality evaluations: a call scored against a form. FORM holds the form as it
-- was when scored, so editing a form never changes a score already given.
-- ANSWERS is JSON, one entry per question. STATE runs DRAFT, SUBMITTED,
-- APPEALED, DECIDED; a discarded draft sets DELETED. CALIBRATION names a session
-- in which several evaluators score the same call to compare their judgement.
-- COACHING is what the evaluator tells the agent; ACKNOWLEDGED is when the agent
-- read it.
-- applied-if: table BLADE_EVALUATION
CREATE TABLE BLADE_EVALUATION (
   ID           VARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR(64) NOT NULL,
   FORM_NAME    VARCHAR(200) NOT NULL,
   FORM         JSON NOT NULL,
   ANSWERS      JSON,
   SCORE        DECIMAL(5,1),
   STATE        VARCHAR(16) NOT NULL,
   AGENT        VARCHAR(128),
   EVALUATOR    VARCHAR(128) NOT NULL,
   CALIBRATION  VARCHAR(200),
   CREATED      DATETIME(3) NOT NULL,
   SUBMITTED    DATETIME(3),
   APPEAL       VARCHAR(4000),
   APPEALED     DATETIME(3),
   DECISION     VARCHAR(4000),
   DECIDED_BY   VARCHAR(128),
   DECIDED      DATETIME(3),
   COACHING     VARCHAR(4000),
   ACKNOWLEDGED DATETIME(3),
   DELETED      DATETIME(3)
);
CREATE INDEX BLADE_EVALUATION_CONV ON BLADE_EVALUATION (CONVERSATION);
CREATE INDEX BLADE_EVALUATION_AGENT ON BLADE_EVALUATION (AGENT);

-- Words the recognizer gets wrong: what it writes (HEARD, lower case, single
-- spaced) and what was said (READS), such as "take silents" for "take Xeljanz".
-- LANGUAGE is a language tag (en, es-MX) or * for every language. Each media
-- server applies the PUBLISHED entries to every line it recognizes, in the
-- party's language (framework.v3.misheard). An entry is published by a person, or
-- by itself when enough reviewers' votes agree (BLADE_MISHEARD_VOTE: one per
-- reviewer, call and heard words); one the votes cannot settle is HELD.
CREATE TABLE BLADE_MISHEARD (
   ID           VARCHAR(36) NOT NULL PRIMARY KEY,
   HEARD        VARCHAR(200) NOT NULL,
   READS        VARCHAR(200) NOT NULL,
   LANGUAGE     VARCHAR(16) NOT NULL DEFAULT '*',
   NOTE         VARCHAR(400),
   CREATED      DATETIME(3) NOT NULL,
   CREATED_BY   VARCHAR(128) NOT NULL,
   STATE        VARCHAR(16) NOT NULL DEFAULT 'PUBLISHED',
   PUBLISHED    DATETIME(3),
   PUBLISHED_BY VARCHAR(128)
);
CREATE UNIQUE INDEX BLADE_MISHEARD_HEARD ON BLADE_MISHEARD (HEARD, LANGUAGE);
CREATE TABLE BLADE_MISHEARD_VOTE (
   ID           VARCHAR(36) NOT NULL PRIMARY KEY,
   HEARD        VARCHAR(200) NOT NULL,
   READS        VARCHAR(200) NOT NULL,
   LANGUAGE     VARCHAR(16) NOT NULL DEFAULT '*',
   CONVERSATION VARCHAR(64) NOT NULL,
   REVIEWER     VARCHAR(128) NOT NULL,
   CREATED      DATETIME(3) NOT NULL
);
CREATE UNIQUE INDEX BLADE_MISHEARD_VOTE_ONE ON BLADE_MISHEARD_VOTE (HEARD, LANGUAGE, CONVERSATION, REVIEWER);
-- Words the recognizer was unsure of on a call (framework.v3.misheard.MisheardSuspect):
-- written by the catalog with the call's other rows, and grouped across calls into
-- the list of suspected misheard words a reviewer is asked about. A reviewer who
-- answers "not misheard" is BLADE_MISHEARD_DISMISSAL; FINAL marks an answer that
-- dismisses it for everyone (phi:misheard).
CREATE TABLE BLADE_MISHEARD_SUSPECT (
   CONVERSATION VARCHAR(64) NOT NULL,
   TRANSCRIPT   VARCHAR(32) NOT NULL,
   SEQUENCE     BIGINT NOT NULL,
   WORD         INT NOT NULL,
   HEARD        VARCHAR(200) NOT NULL,
   LANGUAGE     VARCHAR(16) NOT NULL,
   START_MS     BIGINT NOT NULL,
   END_MS       BIGINT NOT NULL,
   SCORE        DECIMAL(9,4) NOT NULL,
   PRIMARY KEY (CONVERSATION, TRANSCRIPT, SEQUENCE, WORD)
);
CREATE INDEX BLADE_MISHEARD_SUSPECT_HEARD ON BLADE_MISHEARD_SUSPECT (HEARD, LANGUAGE);
CREATE TABLE BLADE_MISHEARD_DISMISSAL (
   HEARD        VARCHAR(200) NOT NULL,
   LANGUAGE     VARCHAR(16) NOT NULL,
   REVIEWER     VARCHAR(128) NOT NULL,
   FINAL        TINYINT NOT NULL,
   CREATED      DATETIME(3) NOT NULL,
   PRIMARY KEY (HEARD, LANGUAGE, REVIEWER)
);

-- ─────────────────────────────────────────────────────────────────────────
-- Vorpal Phone accounts (admin/phone); see migrations 017, 018 (SIP digest) and 019 (photo)
-- ─────────────────────────────────────────────────────────────────────────
CREATE TABLE BLADE_PHONE_ACCOUNT (
   ID            VARCHAR(36) NOT NULL PRIMARY KEY,
   EMAIL         VARCHAR(254) NOT NULL,
   HANDLE        VARCHAR(32) NOT NULL,
   DISPLAY_NAME  VARCHAR(64),
   PASSWORD_HASH VARCHAR(200) NOT NULL,
   SIP_HA1_MD5   VARCHAR(32),
   SIP_HA1_SHA256 VARCHAR(64),
   PHOTO         MEDIUMBLOB,
   VERIFIED      DATETIME(3),
   CREATED       DATETIME(3) NOT NULL,
   FAILED_LOGINS INT NOT NULL DEFAULT 0,
   LOCKED_UNTIL  DATETIME(3),
   STATE         VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
);
CREATE UNIQUE INDEX BLADE_PHONE_ACCOUNT_EMAIL ON BLADE_PHONE_ACCOUNT (EMAIL);
CREATE UNIQUE INDEX BLADE_PHONE_ACCOUNT_HANDLE ON BLADE_PHONE_ACCOUNT (HANDLE);
CREATE TABLE BLADE_PHONE_SESSION (
   TOKEN_HASH    VARCHAR(64) NOT NULL PRIMARY KEY,
   ACCOUNT_ID    VARCHAR(36) NOT NULL,
   CREATED       DATETIME(3) NOT NULL,
   EXPIRES       DATETIME(3) NOT NULL,
   LAST_SEEN     DATETIME(3),
   DEVICE        VARCHAR(200)
);
CREATE INDEX BLADE_PHONE_SESSION_ACCOUNT ON BLADE_PHONE_SESSION (ACCOUNT_ID);
CREATE TABLE BLADE_PHONE_EMAIL_TOKEN (
   TOKEN_HASH    VARCHAR(64) NOT NULL PRIMARY KEY,
   ACCOUNT_ID    VARCHAR(36) NOT NULL,
   PURPOSE       VARCHAR(16) NOT NULL,
   CREATED       DATETIME(3) NOT NULL,
   EXPIRES       DATETIME(3) NOT NULL,
   USED          DATETIME(3)
);
CREATE INDEX BLADE_PHONE_EMAIL_TOKEN_ACCOUNT ON BLADE_PHONE_EMAIL_TOKEN (ACCOUNT_ID);



-- ─────────────────────────────────────────────────────────────────────────
-- The block list (services/proxy-block, written by proto/agent)
-- ─────────────────────────────────────────────────────────────────────────
-- Numbers an agent marked. proxy-block's spam connector refuses or tarpits
-- them until the expiry passes, or for good when it is empty; treatment is
-- tarpit, review or decline.
CREATE TABLE spam_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   treatment  VARCHAR(16) DEFAULT 'tarpit' NOT NULL,
   reason     VARCHAR(64),
   marked_by  VARCHAR(64),
   marked     DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3) NOT NULL,
   expires    DATETIME(3)
);
CREATE INDEX spam_numbers_expires ON spam_numbers (expires);

-- ─────────────────────────────────────────────────────────────────────────
-- Source addresses Fraud Detection found probing or flooding. proxy-block's
-- blocked-sources connector refuses them until the expiry passes, or for good
-- when it is empty.
CREATE TABLE blocked_sources (
   address    VARCHAR(45) NOT NULL PRIMARY KEY,
   treatment  VARCHAR(16) DEFAULT 'decline' NOT NULL,
   reason     VARCHAR(64),
   detail     VARCHAR(256),
   marked_by  VARCHAR(64),
   marked     DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3) NOT NULL,
   expires    DATETIME(3)
);
CREATE INDEX blocked_sources_expires ON blocked_sources (expires);

-- ─────────────────────────────────────────────────────────────────────────
-- Numbers that are never blocked: customers, partners, the company's own
-- callers. proxy-block's block-list lookup checks them first, so a spoofed
-- or mistyped block entry never stops them. Until the expiry, or for good
-- when it is empty.
CREATE TABLE allowed_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   reason     VARCHAR(64),
   marked_by  VARCHAR(64),
   marked     DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3) NOT NULL,
   expires    DATETIME(3)
);


-- ─────────────────────────────────────────────────────────────────────────
-- Network addresses (admin/dashboard, admin/callflow)
-- ─────────────────────────────────────────────────────────────────────────
-- Every network address the maps have seen that no configured site claims,
-- with where it is: from the geo-IP file for a public address, from the site
-- of the server that saw it for a private one. The dashboard records and
-- locates them; Trace records the hops of the calls it shows. The sites in
-- the dashboard's settings still claim first; this only places the rest.
CREATE TABLE BLADE_NETWORK_ADDRESS (
   ADDRESS      VARCHAR(255) NOT NULL PRIMARY KEY,
   SEEN_AS      VARCHAR(16),
   SEEN_BY      VARCHAR(64),
   FIRST_SEEN   DATETIME(3) NOT NULL,
   LAST_SEEN    DATETIME(3) NOT NULL,
   SEEN_COUNT   BIGINT DEFAULT 1 NOT NULL,
   CITY         VARCHAR(128),
   REGION       VARCHAR(128),
   COUNTRY      VARCHAR(2),
   LAT          DECIMAL(9,6),
   LON          DECIMAL(9,6),
   LOCATED_FROM VARCHAR(64),
   AS_NUMBER    BIGINT,
   AS_NAME      VARCHAR(128),
   HOST_NAME    VARCHAR(255),
   LOCATED_AT   DATETIME(3)
);
CREATE INDEX BLADE_NETWORK_ADDRESS_SEEN ON BLADE_NETWORK_ADDRESS (LAST_SEEN);
CREATE INDEX BLADE_NETWORK_ADDRESS_TODO ON BLADE_NETWORK_ADDRESS (LOCATED_AT);


-- ─────────────────────────────────────────────────────────────────────────
-- Time-based retention / partitioning (operator-enabled when policy is set)
-- ─────────────────────────────────────────────────────────────────────────
-- MySQL InnoDB requires the partitioning column in every UNIQUE index, so to
-- RANGE-partition `events` by `created`, fold it into the PK and the event_uid
-- constraint, then re-create:
--
--   ALTER TABLE events
--     DROP PRIMARY KEY,
--     ADD PRIMARY KEY (id, created),
--     DROP INDEX event_uid_uk,
--     ADD UNIQUE KEY event_uid_uk (event_uid, created),
--     PARTITION BY RANGE (TO_DAYS(created)) (
--       PARTITION p_2026 VALUES LESS THAN (TO_DAYS('2027-01-01')),
--       PARTITION p_2027 VALUES LESS THAN (TO_DAYS('2028-01-01')),
--       PARTITION p_future VALUES LESS THAN MAXVALUE
--     );
--   ALTER TABLE events DROP PARTITION p_2026;   -- annual retention drop
--
-- Note what widening event_uid_uk costs: redelivery is only deduped within a
-- partition. That is acceptable because redelivery happens within minutes of
-- the original and partitions are annual, but it is a real narrowing of the
-- guarantee and should be a deliberate choice, not a surprise.
