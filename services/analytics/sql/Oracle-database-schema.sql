-- BLADE Analytics schema — Oracle (12c+).
--
-- Maintained side by side with MySQL-database-schema.sql and kept in step by a
-- test, not by a generator. This file previously said it was "generated from"
-- the MySQL one; nothing generated it, and by the time anyone ran it against a
-- real Oracle database the two had drifted enough that the write path did not
-- work at all.
--
-- Oracle dialect notes:
--   * Types: BIGINT -> NUMBER(19); VARCHAR(n) -> VARCHAR2(n CHAR); TEXT -> CLOB;
--     DATETIME(3) -> TIMESTAMP (which is fractional by default, 6 digits);
--     DEFAULT (UTC_TIMESTAMP(3)) -> DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP). Every
--     timestamp holds UTC wall-clock time; SYSTIMESTAMP alone is the database
--     server's zone.
--   * NO identity columns and NO sequences, by design. Every id is a 64-bit
--     hash of the row's natural key computed by the writer (see the
--     framework's v3.analytics.NaturalKey). This is not merely a preference
--     on Oracle: with
--     DB-assigned keys the provider cannot use identity columns here at all —
--     no EclipseLink Oracle platform reports native identity support, so it
--     silently substitutes one default sequence shared by every table.
--   * TWO KINDS OF TIMESTAMP live here. `applications.created` and
--     `sessions.created` are IDENTITY — they feed the row's key and
--     disambiguate an X-Vorpal-ID that is only 32 bits and gets reused.
--     `events.created` is a FACT ABOUT TIME, and is what a report groups by.
--     Never recompute a key from a stored identity timestamp; read the id.
--   * JSON is a CLOB with an IS JSON check rather than the native 21c+ JSON
--     type, so this script runs unchanged on a 19c Autonomous Database.
--     Swapping to the native type on 23ai is a column change, not a redesign.
--   * There is no DROP TABLE IF EXISTS — the PL/SQL block drops each table if
--     present. An Oracle schema is a DBA-provisioned user; run as that user.

-- Drop existing objects (ignores anything not present). The list includes the
-- three tables this schema no longer has, so re-running it over an older
-- deployment cleans up rather than leaving orphans behind.
BEGIN
   FOR t IN (SELECT table_name FROM user_tables
             WHERE table_name IN
               ('ATTRIBUTES','ATTRIBUTE_NAMES','EVENTS','EVENT_TYPES',
                'SESSION_KEYS','SESSIONS','APPLICATIONS')) LOOP
      -- PURGE, not just DROP. Without it the table goes to the recycle bin and
      -- takes its system-generated identity sequence (ISEQ$$_nnnnn) with it,
      -- so re-running this over an older deployment leaves a growing pile of
      -- orphaned sequences behind every time.
      EXECUTE IMMEDIATE 'DROP TABLE '||t.table_name||' CASCADE CONSTRAINTS PURGE';
   END LOOP;
   -- SEQ_GEN_IDENTITY was the provider's own fallback sequence, needed only
   -- because the schema used to ask for identity columns. Nothing generates
   -- keys now, so it is dropped and not recreated.
   FOR s IN (SELECT sequence_name FROM user_sequences
             WHERE sequence_name = 'SEQ_GEN_IDENTITY') LOOP
      EXECUTE IMMEDIATE 'DROP SEQUENCE '||s.sequence_name;
   END LOOP;
END;
/

-- application instances — unique deployments in time
CREATE TABLE applications(
   id        NUMBER(19) NOT NULL,           -- hash of (name, domain, server, created)
   CONSTRAINT application_pk PRIMARY KEY(id),
   name      VARCHAR2(32 CHAR) NOT NULL,
   version   VARCHAR2(16 CHAR),
   host      VARCHAR2(128 CHAR),
   domain    VARCHAR2(64 CHAR),             -- weblogic cluster domain; not DNS
   server    VARCHAR2(64 CHAR),             -- weblogic server name; not hostname
   tenant    VARCHAR2(64 CHAR),             -- customer code for multi-tenant RLS; NULL = single-tenant
   created   TIMESTAMP DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP) NOT NULL,
   destroyed TIMESTAMP,
   comments  CLOB,
   --
   -- The identity these four columns describe is what `id` above hashes.
   -- Retained so a hash collision fails the insert instead of merging two
   -- application instances into one row.
   CONSTRAINT application_natural_uk UNIQUE (name, domain, server, created)
);

-- tenant discriminator: session/event rows reach their tenant via application_id
CREATE INDEX idx_application_tenant ON applications(tenant);

CREATE TABLE sessions(
   id NUMBER(19) NOT NULL,                  -- hash of (cluster_name, vorpal_id, created)
   CONSTRAINT session_pk PRIMARY KEY(id),
   --
   application_id NUMBER(19) NOT NULL,
   CONSTRAINT session_fk1 FOREIGN KEY (application_id)
      REFERENCES applications(id) ON DELETE CASCADE,
   --
   -- cluster_name is the hosting-environment id, stamped by the analytics
   -- server from its service config (AnalyticsConfig.domainId). vorpal_id is
   -- the call's environment-unique X-Vorpal-ID. Together they keep a call
   -- unique when several environments share one analytics DB.
   cluster_name VARCHAR2(64 CHAR) NOT NULL,
   vorpal_id    NUMBER(19)        NOT NULL,
   --
   -- Millisecond precision is load-bearing: this column is an input to the
   -- primary key, and it is what keeps the correlator unique over time, since
   -- the X-Vorpal-ID is 32 bits and is reused.
   created   TIMESTAMP DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP) NOT NULL,
   destroyed TIMESTAMP,
   --
   -- The call's tenant when it opened (X-Vorpal-ID `tn`); NULL if none.
   tenant    VARCHAR2(64 CHAR),
   --
   CONSTRAINT session_natural_uk UNIQUE (cluster_name, vorpal_id, created)
);

-- No constraint keeps one open session per correlator: the id is reused, so
-- two calls can hold it at once (a lost stop, or stops from another server
-- arriving late). The key above keeps them apart.
CREATE INDEX idx_session_correlator ON sessions(cluster_name, vorpal_id, destroyed);
CREATE INDEX idx_session_created ON sessions(created);
CREATE INDEX idx_session_app_created ON sessions(application_id, created);

-- index keys referencing a session (selectors, e.g. 'Cisco-Gucid' or 'caller')
CREATE TABLE session_keys(
   session_id NUMBER(19) NOT NULL,
   CONSTRAINT session_key_fk1 FOREIGN KEY (session_id)
      REFERENCES sessions(id) ON DELETE CASCADE,
   name  VARCHAR2(64 CHAR)  NOT NULL,
   value VARCHAR2(128 CHAR) NOT NULL,
   CONSTRAINT session_key_pk PRIMARY KEY(session_id, name, value)
);

CREATE INDEX idx_session_key_lookup ON session_keys(name, value);

-- events associated with a session (and/or application for sessionless events)
CREATE TABLE events(
   -- hash of event_uid: a redelivered event computes the key it already has and
   -- collides with its own row, so replay is a no-op rather than a duplicate.
   id NUMBER(19) NOT NULL,
   CONSTRAINT event_pk PRIMARY KEY(id),
   --
   application_id NUMBER(19) NOT NULL,
   CONSTRAINT event_fk1 FOREIGN KEY (application_id)
      REFERENCES applications(id),                -- plain FK (no cascade)
   --
   session_id     NUMBER(19),                     -- null for sessionless events
   CONSTRAINT event_fk2 FOREIGN KEY (session_id)
      REFERENCES sessions(id) ON DELETE CASCADE,
   --
   -- The event name, inline. It lived in an event_types lookup table for a
   -- while; that saved a few bytes a row and cost an interning cache, a race
   -- between cluster members creating the same lookup row, and a join on every
   -- read.
   type VARCHAR2(64 CHAR) NOT NULL,
   --
   -- The CloudEvent id this row was built from. NOT NULL, because the primary
   -- key is derived from it, and kept alongside because the derivation is one
   -- way.
   event_uid CHAR(36 CHAR) NOT NULL,
   CONSTRAINT event_uid_uk UNIQUE (event_uid),
   --
   created TIMESTAMP DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP) NOT NULL,
   --
   -- Who may see this event: the call's tenant and department when it was
   -- published, from X-Vorpal-ID. NULL when the call carried none; a reader
   -- falls back to applications.tenant (the deployment's blade.tenant).
   tenant     VARCHAR2(64 CHAR),
   department VARCHAR2(64 CHAR),
   --
   -- The event's attributes as one JSON object of name to value, replacing an
   -- attributes/attribute_names pair that cost one insert per attribute on
   -- write and a two-table join plus a cast on read.
   payload CLOB,
   CONSTRAINT event_payload_json CHECK (payload IS JSON)
);

CREATE INDEX idx_event_session ON events(session_id, created);
CREATE INDEX idx_event_type_created ON events(type, created);
CREATE INDEX idx_event_created ON events(created);
CREATE INDEX idx_event_scope ON events(tenant, department, created);

-- Values are numbers, or numeric strings in rows written before the flat
-- payload. The reader's common question is numeric, so the conversion lives in an
-- index rather than in every query.
CREATE INDEX idx_event_risk ON events(JSON_VALUE(payload, '$.riskScore' RETURNING NUMBER));


-- ─────────────────────────────────────────────────────────────────────────
-- The call catalog (proto/catalog)
-- ─────────────────────────────────────────────────────────────────────────
-- A searchable cache of the recording archive, rebuilt by reading the
-- archive again; nothing here is the only copy. One row per conversation,
-- attribute, utterance (redacted text), protected value (a keyed hash, never
-- the value) and label. The full-text index on BLADE_UTTERANCE.TEXT is
-- optional and made by the catalog itself when its fullText setting is on.
CREATE TABLE BLADE_CONVERSATION (
   CONVERSATION      VARCHAR2(64 CHAR) NOT NULL PRIMARY KEY,
   CALL_ID           VARCHAR2(64 CHAR),
   EPOCH_UTC         TIMESTAMP,
   DURATION_MS       NUMBER(19),
   COMPLETE          SMALLINT,
   INCOMPLETE_REASON VARCHAR2(400 CHAR),
   FROM_NUMBER       VARCHAR2(64 CHAR),
   TO_NUMBER         VARCHAR2(64 CHAR),
   UTTERANCES        NUMBER(19),
   HOLDS             NUMBER(19),
   MOVES             NUMBER(19),
   KINDS             VARCHAR2(400 CHAR),
   NODE              VARCHAR2(64 CHAR),
   INDEXED_UTC       TIMESTAMP,
   INDEX_VERSION     NUMBER(19)
);
CREATE INDEX BLADE_CONVERSATION_EPOCH ON BLADE_CONVERSATION (EPOCH_UTC);
CREATE INDEX BLADE_CONVERSATION_CALL ON BLADE_CONVERSATION (CALL_ID);
CREATE INDEX BLADE_CONVERSATION_FROM ON BLADE_CONVERSATION (FROM_NUMBER);
CREATE INDEX BLADE_CONVERSATION_TO ON BLADE_CONVERSATION (TO_NUMBER);

CREATE TABLE BLADE_CONVERSATION_ATTR (
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   NAME         VARCHAR2(64 CHAR) NOT NULL,
   VALUE        VARCHAR2(400 CHAR),
   PRIMARY KEY (CONVERSATION, NAME)
);
CREATE INDEX BLADE_CONVERSATION_ATTR_NV ON BLADE_CONVERSATION_ATTR (NAME, VALUE);

CREATE TABLE BLADE_UTTERANCE (
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   TRANSCRIPT   VARCHAR2(32 CHAR) NOT NULL,
   SEQUENCE     NUMBER(19) NOT NULL,
   PARTY        VARCHAR2(64 CHAR),
   START_MS     NUMBER(19),
   END_MS       NUMBER(19),
   TEXT         VARCHAR2(4000 CHAR),
   KINDS        VARCHAR2(200 CHAR),
   PRIMARY KEY (CONVERSATION, TRANSCRIPT, SEQUENCE)
);

CREATE TABLE BLADE_PROTECTED (
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   KIND         VARCHAR2(64 CHAR) NOT NULL,
   DIGEST       VARCHAR2(64 CHAR) NOT NULL,
   PRIMARY KEY (CONVERSATION, KIND, DIGEST)
);
CREATE INDEX BLADE_PROTECTED_DIGEST ON BLADE_PROTECTED (DIGEST);

CREATE TABLE BLADE_LABEL (
   CONVERSATION      VARCHAR2(64 CHAR) NOT NULL,
   LABEL             VARCHAR2(64 CHAR) NOT NULL,
   CONFIDENCE        NUMBER,
   SOURCE            VARCHAR2(64 CHAR) NOT NULL,
   EVIDENCE_SEQUENCE NUMBER(19),
   PRIMARY KEY (CONVERSATION, LABEL, SOURCE)
);
CREATE INDEX BLADE_LABEL_LABEL ON BLADE_LABEL (LABEL);


-- ─────────────────────────────────────────────────────────────────────────
-- The block list (services/proxy-block, written by proto/agent)
-- ─────────────────────────────────────────────────────────────────────────
-- Numbers an agent marked. proxy-block's spam connector refuses or tarpits
-- them until the expiry passes, or for good when it is empty; treatment is
-- tarpit, review or decline.
CREATE TABLE spam_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   treatment  VARCHAR(16) DEFAULT 'tarpit' NOT NULL,
   reason     VARCHAR2(64 CHAR),
   marked_by  VARCHAR2(64 CHAR),
   marked     TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires    TIMESTAMP
);
CREATE INDEX spam_numbers_expires ON spam_numbers (expires);

-- ─────────────────────────────────────────────────────────────────────────
-- Source addresses Fraud Detection found probing or flooding. proxy-block's
-- blocked-sources connector refuses them until the expiry passes, or for good
-- when it is empty.
CREATE TABLE blocked_sources (
   address    VARCHAR(45) NOT NULL PRIMARY KEY,
   treatment  VARCHAR(16) DEFAULT 'decline' NOT NULL,
   reason     VARCHAR2(64 CHAR),
   detail     VARCHAR2(256 CHAR),
   marked_by  VARCHAR2(64 CHAR),
   marked     TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires    TIMESTAMP
);
CREATE INDEX blocked_sources_expires ON blocked_sources (expires);

-- ─────────────────────────────────────────────────────────────────────────
-- Numbers that are never blocked: customers, partners, the company's own
-- callers. proxy-block's block-list lookup checks them first, so a spoofed
-- or mistyped block entry never stops them. Until the expiry, or for good
-- when it is empty.
CREATE TABLE allowed_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   reason     VARCHAR2(64 CHAR),
   marked_by  VARCHAR2(64 CHAR),
   marked     TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires    TIMESTAMP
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
   SEEN_BY      VARCHAR2(64 CHAR),
   FIRST_SEEN   TIMESTAMP NOT NULL,
   LAST_SEEN    TIMESTAMP NOT NULL,
   SEEN_COUNT   NUMBER(19) DEFAULT 1 NOT NULL,
   CITY         VARCHAR2(128 CHAR),
   REGION       VARCHAR2(128 CHAR),
   COUNTRY      VARCHAR(2),
   LAT          NUMBER(9,6),
   LON          NUMBER(9,6),
   LOCATED_FROM VARCHAR2(64 CHAR),
   AS_NUMBER    NUMBER(19),
   AS_NAME      VARCHAR2(128 CHAR),
   HOST_NAME    VARCHAR2(255 CHAR),
   LOCATED_AT   TIMESTAMP
);
CREATE INDEX BLADE_NETWORK_ADDRESS_SEEN ON BLADE_NETWORK_ADDRESS (LAST_SEEN);
CREATE INDEX BLADE_NETWORK_ADDRESS_TODO ON BLADE_NETWORK_ADDRESS (LOCATED_AT);


-- ─────────────────────────────────────────────────────────────────────────
-- Time-based retention
-- ─────────────────────────────────────────────────────────────────────────
-- Either a scheduled time-based DELETE on events.created, or interval/range
-- partitioning on the same column (Enterprise Edition). Unlike MySQL, Oracle
-- does not require the partitioning key to appear in every unique index, so
-- partitioning here does not narrow the event_uid redelivery guarantee.
