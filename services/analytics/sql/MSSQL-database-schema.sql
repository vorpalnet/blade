-- BLADE Analytics schema — Microsoft SQL Server (2016+).
--
-- Maintained side by side with MySQL-database-schema.sql and
-- Oracle-database-schema.sql, and kept in step with them and with the JPA
-- entities by SchemaAgreementTest. That test is not optional bookkeeping: the
-- Oracle script and the entities once disagreed quietly enough that the write
-- path had never worked at all.
--
-- **2016 or later is required, and the requirement is the payload column.**
-- ISJSON and JSON_VALUE arrive in 2016. On an older server there is no way to
-- constrain or index into `events.payload`, and the attribute bag would have to
-- go back to the normalized lookup tables this schema deliberately removed. Ask
-- before deploying to anything older; it is a different design, not a different
-- syntax.
--
-- Dialect notes:
--   * NO identity columns anywhere, by design. Every id is a 64-bit hash of the
--     row's natural key computed by the writer — see the framework's
--     v3.analytics.NaturalKey. This is what makes a third database cheap: the
--     provider is never asked to generate a key, so nothing here depends on
--     what it believes this platform can do.
--   * NVARCHAR rather than VARCHAR. SIP user parts are ASCII but display names
--     are not, and a caller's name reaching an attribute value is ordinary.
--     Widths below are CHARACTERS, matching the other two schemas.
--   * DATETIME2(3) for DATETIME(3)/TIMESTAMP. Millisecond precision is
--     load-bearing where a column feeds a key — see the two-timestamps note.
--   * TWO KINDS OF TIMESTAMP live here. `applications.created` and
--     `sessions.created` are IDENTITY: they feed the row's key and disambiguate
--     an X-Vorpal-ID that is only 32 bits and gets reused. `events.created` is
--     a FACT ABOUT TIME, and is what a report groups by. Never recompute a key
--     from a stored identity timestamp; read the id.
--
-- Run as the owner of the target schema. Adjust the schema name if the
-- deployment does not use dbo.

-- REQUIRED, and not optional politeness.
--
-- SQL Server refuses to create an index on a computed column unless the
-- connection has these set — and `sqlcmd` defaults QUOTED_IDENTIFIER **OFF**.
-- `idx_event_risk` over the computed `risk_score` is such an index. Without
-- these two lines the script appears to succeed, the tables and foreign keys
-- all build, and you are left with a database silently missing its risk index:
--
--   Msg 1934 ... CREATE INDEX failed because the following SET options have
--   incorrect settings: 'QUOTED_IDENTIFIER'.
--
-- Set here rather than passed as a client flag (sqlcmd -I) so the script
-- behaves the same from SSMS, Azure Data Studio, or a DBA's own tooling.
SET QUOTED_IDENTIFIER ON;
SET ANSI_NULLS ON;
GO

IF OBJECT_ID('dbo.events', 'U')        IS NOT NULL DROP TABLE dbo.events;
IF OBJECT_ID('dbo.session_keys', 'U')  IS NOT NULL DROP TABLE dbo.session_keys;
IF OBJECT_ID('dbo.sessions', 'U')      IS NOT NULL DROP TABLE dbo.sessions;
IF OBJECT_ID('dbo.applications', 'U')  IS NOT NULL DROP TABLE dbo.applications;
GO

-- application instances — unique deployments in time
CREATE TABLE applications(
   id BIGINT NOT NULL,                 -- hash of (name, domain, server, created)
   CONSTRAINT application_pk PRIMARY KEY(id),
   name NVARCHAR(32) NOT NULL,         -- e.g. 'transfer' (no version)
   version NVARCHAR(16) NULL,          -- e.g. '1.0.1'
   host NVARCHAR(128) NULL,            -- e.g. engine1.example_co.vorpal.net
   domain NVARCHAR(64) NULL,           -- weblogic cluster domain; not DNS
   server NVARCHAR(64) NULL,           -- weblogic server name; not hostname
   tenant NVARCHAR(64) NULL,           -- customer code for multi-tenant RLS; NULL = single-tenant
   created DATETIME2(3) NOT NULL CONSTRAINT application_created_df DEFAULT SYSUTCDATETIME(),
   destroyed DATETIME2(3) NULL,
   comments NVARCHAR(MAX) NULL,        -- user-defined data (JSON)

   -- An application INSTANCE is one app, on one server, with one configuration —
   -- a restart is a new instance, deliberately. These four columns are the
   -- identity, and the id above is their hash. Keeping the constraint means a
   -- hash collision fails loudly here rather than merging two instances.
   CONSTRAINT application_natural_uk UNIQUE (name, domain, server, created)
);
GO

-- tenant discriminator: session/event rows reach their tenant via
-- application_id. SQL Server's row-level security predicates read this column,
-- so it is worth its own index even though it is usually NULL.
CREATE INDEX idx_application_tenant ON applications(tenant);
GO

CREATE TABLE sessions(
   id BIGINT NOT NULL,                 -- hash of (cluster_name, vorpal_id, created)
   CONSTRAINT session_pk PRIMARY KEY(id),

   application_id BIGINT NOT NULL,
   CONSTRAINT session_fk1 FOREIGN KEY (application_id)
      REFERENCES applications(id) ON DELETE CASCADE,

   -- cluster_name is the hosting-environment id, stamped by the analytics
   -- server from its service config (AnalyticsConfig.domainId) — it
   -- differentiates domains whose WebLogic names are not unique (several
   -- clusters may all be called the same thing). vorpal_id is the call's
   -- environment-unique X-Vorpal-ID. Together they keep a call unique when
   -- several environments share one analytics database.
   cluster_name NVARCHAR(64) NOT NULL,
   vorpal_id    BIGINT       NOT NULL,

   -- Millisecond precision is load-bearing: this column is an input to the
   -- primary key, and it is what keeps the correlator unique over time, since
   -- the X-Vorpal-ID is 32 bits and is reused.
   created   DATETIME2(3) NOT NULL CONSTRAINT session_created_df DEFAULT SYSUTCDATETIME(),
   destroyed DATETIME2(3) NULL,
   tenant    NVARCHAR(64) NULL,  -- the call's tenant when it opened (X-Vorpal-ID tn)

   CONSTRAINT session_natural_uk UNIQUE (cluster_name, vorpal_id, created)
);
GO

-- No constraint keeps one open session per correlator: the id is reused, so
-- two calls can hold it at once (a lost stop, or stops from another server
-- arriving late). The key above keeps them apart.
CREATE INDEX idx_session_correlator ON sessions(cluster_name, vorpal_id, destroyed);
CREATE INDEX idx_session_created ON sessions(created);
CREATE INDEX idx_session_app_created ON sessions(application_id, created);
GO

-- index keys referencing a session (selectors, e.g. a correlation header or the caller)
CREATE TABLE session_keys(
   session_id BIGINT NOT NULL,
   CONSTRAINT session_key_fk1 FOREIGN KEY (session_id)
      REFERENCES sessions(id) ON DELETE CASCADE,
   name  NVARCHAR(64)  NOT NULL,
   value NVARCHAR(128) NOT NULL,
   CONSTRAINT session_key_pk PRIMARY KEY(session_id, name, value)
);
GO

CREATE INDEX idx_session_key_lookup ON session_keys(name, value);
GO

-- events associated with a session (and/or application for sessionless events)
CREATE TABLE events(
   -- hash of event_uid: a redelivered event computes the key it already has and
   -- resolves to its own row, so replay is a no-op rather than a duplicate.
   id BIGINT NOT NULL,
   CONSTRAINT event_pk PRIMARY KEY(id),

   -- Plain FK, NO cascade — the same as the other two schemas.
   --
   -- It matters more here. SQL Server refuses a constraint that gives a delete
   -- more than one cascade path to the same table (Msg 1785), and an
   -- application already reaches events through sessions. If a server still
   -- rejects the combination below, drop the CASCADE on session_fk1 and let
   -- sql/retention.sql delete in order; nothing in the writer depends on
   -- cascade behaviour.
   application_id BIGINT NOT NULL,
   CONSTRAINT event_fk1 FOREIGN KEY (application_id)
      REFERENCES applications(id),

   session_id BIGINT NULL,             -- null for sessionless events
   CONSTRAINT event_fk2 FOREIGN KEY (session_id)
      REFERENCES sessions(id) ON DELETE CASCADE,

   -- The event name, inline. It lived in an event_types lookup table for a
   -- while; that saved a few bytes a row and cost an interning cache, a race
   -- between cluster members creating the same lookup row, and a join on every
   -- read.
   type NVARCHAR(64) NOT NULL,

   -- The CloudEvent id this row was built from. NOT NULL, because the primary
   -- key is derived from it, and kept alongside because the derivation is one
   -- way and an operator holding an id from a producer log has to be able to
   -- find the row.
   event_uid CHAR(36) NOT NULL,
   CONSTRAINT event_uid_uk UNIQUE (event_uid),

   created DATETIME2(3) NOT NULL CONSTRAINT event_created_df DEFAULT SYSUTCDATETIME(),

   -- Who may see this event: the call's tenant and department when it was
   -- published, from X-Vorpal-ID. NULL when the call carried none; a reader
   -- falls back to applications.tenant (the deployment's blade.tenant).
   tenant NVARCHAR(64) NULL,
   department NVARCHAR(64) NULL,

   -- The event's attributes as one JSON object of name to value, replacing an
   -- attributes/attribute_names pair that cost one insert per attribute on
   -- write and a two-table join plus a cast on read.
   payload NVARCHAR(MAX) NULL,
   CONSTRAINT event_payload_json CHECK (payload IS NULL OR ISJSON(payload) = 1)
);
GO

CREATE INDEX idx_event_session ON events(session_id, created);
CREATE INDEX idx_event_type_created ON events(type, created);
CREATE INDEX idx_event_created ON events(created);
CREATE INDEX idx_event_scope ON events(tenant, department, created);
GO

-- Values are numbers, or numeric strings in rows written before the flat
-- payload. The reader's common question is numeric, so the conversion lives in a
-- persisted computed column rather than in every query — SQL Server cannot
-- index a JSON_VALUE expression directly, so it is materialised first.
--
-- NULL for an event that carries no risk score, which is most of them; the
-- filtered index keeps it to the rows that do.
ALTER TABLE events ADD risk_score AS
   TRY_CAST(JSON_VALUE(payload, '$.riskScore') AS DECIMAL(6,4)) PERSISTED;
GO

-- NOT filtered, though it wants to be.
--
-- `WHERE risk_score IS NOT NULL` would skip the majority of events, which
-- carry no risk score — but SQL Server refuses a filter expression that
-- references a computed column:
--
--   Msg 10609 ... Filtered index 'idx_event_risk' cannot be created on table
--   'events' because the column 'risk_score' in the filter expression is a
--   computed column.
--
-- So the index covers every row and stores a NULL for most of them. That is
-- cheap, and the alternative — filtering on `payload IS NOT NULL` instead —
-- narrows almost nothing, because nearly every event carries a payload and
-- only some carry a risk score.
CREATE INDEX idx_event_risk ON events(risk_score);
GO


-- ─────────────────────────────────────────────────────────────────────────
-- The call catalog (proto/catalog)
-- ─────────────────────────────────────────────────────────────────────────
-- A searchable cache of the recording archive, rebuilt by reading the
-- archive again; nothing here is the only copy. One row per conversation,
-- attribute, utterance (redacted text), protected value (a keyed hash, never
-- the value) and label. The full-text index on BLADE_UTTERANCE.TEXT is
-- optional and made by the catalog itself when its fullText setting is on.
CREATE TABLE BLADE_CONVERSATION (
   CONVERSATION      NVARCHAR(64) NOT NULL PRIMARY KEY,
   CALL_ID           NVARCHAR(64),
   EPOCH_UTC         DATETIME2(3),
   DURATION_MS       BIGINT,
   COMPLETE          SMALLINT,
   INCOMPLETE_REASON NVARCHAR(400),
   FROM_NUMBER       NVARCHAR(64),
   TO_NUMBER         NVARCHAR(64),
   UTTERANCES        BIGINT,
   HOLDS             BIGINT,
   MOVES             BIGINT,
   KINDS             NVARCHAR(400),
   NODE              NVARCHAR(64),
   INDEXED_UTC       DATETIME2(3),
   INDEX_VERSION     BIGINT
);
CREATE INDEX BLADE_CONVERSATION_EPOCH ON BLADE_CONVERSATION (EPOCH_UTC);
CREATE INDEX BLADE_CONVERSATION_CALL ON BLADE_CONVERSATION (CALL_ID);
CREATE INDEX BLADE_CONVERSATION_FROM ON BLADE_CONVERSATION (FROM_NUMBER);
CREATE INDEX BLADE_CONVERSATION_TO ON BLADE_CONVERSATION (TO_NUMBER);

CREATE TABLE BLADE_CONVERSATION_ATTR (
   CONVERSATION NVARCHAR(64) NOT NULL,
   NAME         NVARCHAR(64) NOT NULL,
   VALUE        NVARCHAR(400),
   PRIMARY KEY (CONVERSATION, NAME)
);
CREATE INDEX BLADE_CONVERSATION_ATTR_NV ON BLADE_CONVERSATION_ATTR (NAME, VALUE);

CREATE TABLE BLADE_UTTERANCE (
   CONVERSATION NVARCHAR(64) NOT NULL,
   TRANSCRIPT   NVARCHAR(32) NOT NULL,
   SEQUENCE     BIGINT NOT NULL,
   PARTY        NVARCHAR(64),
   START_MS     BIGINT,
   END_MS       BIGINT,
   TEXT         NVARCHAR(4000),
   KINDS        NVARCHAR(200),
   PRIMARY KEY (CONVERSATION, TRANSCRIPT, SEQUENCE)
);

CREATE TABLE BLADE_PROTECTED (
   CONVERSATION NVARCHAR(64) NOT NULL,
   KIND         NVARCHAR(64) NOT NULL,
   DIGEST       NVARCHAR(64) NOT NULL,
   PRIMARY KEY (CONVERSATION, KIND, DIGEST)
);
CREATE INDEX BLADE_PROTECTED_DIGEST ON BLADE_PROTECTED (DIGEST);

CREATE TABLE BLADE_LABEL (
   CONVERSATION      NVARCHAR(64) NOT NULL,
   LABEL             NVARCHAR(64) NOT NULL,
   CONFIDENCE        DOUBLE PRECISION,
   SOURCE            NVARCHAR(64) NOT NULL,
   EVIDENCE_SEQUENCE BIGINT,
   PRIMARY KEY (CONVERSATION, LABEL, SOURCE)
);
CREATE INDEX BLADE_LABEL_LABEL ON BLADE_LABEL (LABEL);
GO

-- Annotations on a call's transcript: comments and suggested corrections a
-- reviewer anchors to words, as in a word processor. A separate layer: the
-- recording, its manifest and its transcript are never changed by them.
-- An anchor is a transcript id, a line (SEQUENCE) and a word range; no word
-- range means the whole line. THREAD names the root of a reply. A delete
-- only sets DELETED, so replies and the access record keep their anchor.
CREATE TABLE BLADE_ANNOTATION (
   ID           NVARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION NVARCHAR(64) NOT NULL,
   TRANSCRIPT   NVARCHAR(32) NOT NULL,
   SEQUENCE     BIGINT NOT NULL,
   FIRST_WORD   BIGINT,
   LAST_WORD    BIGINT,
   QUOTE        NVARCHAR(1000),
   KIND         NVARCHAR(16) NOT NULL,
   BODY         NVARCHAR(4000),
   THREAD       NVARCHAR(36),
   AUTHOR       NVARCHAR(128) NOT NULL,
   VISIBILITY   NVARCHAR(16) NOT NULL,
   VIS_GROUP    NVARCHAR(128),
   CREATED      DATETIME2(3) NOT NULL,
   EDITED       DATETIME2(3),
   RESOLVED     DATETIME2(3),
   RESOLVED_BY  NVARCHAR(128),
   DELETED      DATETIME2(3)
);
CREATE INDEX BLADE_ANNOTATION_CONV ON BLADE_ANNOTATION (CONVERSATION);
GO

-- Legal holds: a call that must not be deleted while a matter is open. One row
-- per hold; a hold is released, never deleted, so the history of who held a
-- call and why survives the release. Anything that deletes recordings refuses a
-- conversation with an unreleased hold.
CREATE TABLE BLADE_HOLD (
   ID           NVARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION NVARCHAR(64) NOT NULL,
   MATTER       NVARCHAR(200) NOT NULL,
   PLACED_BY    NVARCHAR(128) NOT NULL,
   PLACED       DATETIME2(3) NOT NULL,
   RELEASED_BY  NVARCHAR(128),
   RELEASED     DATETIME2(3)
);
CREATE INDEX BLADE_HOLD_CONV ON BLADE_HOLD (CONVERSATION);
GO

-- Call summaries: the model's draft and every edit a person made to it. One row
-- per version; the newest is the summary shown. A summary is a reading of the
-- call, not the record, so editing it changes nothing recorded, and the rows
-- keep who wrote each version and when.
-- applied-if: table BLADE_SUMMARY
CREATE TABLE BLADE_SUMMARY (
   ID           NVARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION NVARCHAR(64) NOT NULL,
   TEXT         NVARCHAR(4000) NOT NULL,
   SOURCE       NVARCHAR(16) NOT NULL,
   AUTHOR       NVARCHAR(128) NOT NULL,
   CREATED      DATETIME2(3) NOT NULL
);
CREATE INDEX BLADE_SUMMARY_CONV ON BLADE_SUMMARY (CONVERSATION);
GO

-- Quality evaluations: a call scored against a form. FORM holds the form as it
-- was when scored, so editing a form never changes a score already given.
-- ANSWERS is JSON, one entry per question. STATE runs DRAFT, SUBMITTED,
-- APPEALED, DECIDED; a discarded draft sets DELETED. CALIBRATION names a session
-- in which several evaluators score the same call to compare their judgement.
-- COACHING is what the evaluator tells the agent; ACKNOWLEDGED is when the agent
-- read it.
-- applied-if: table BLADE_EVALUATION
CREATE TABLE BLADE_EVALUATION (
   ID           NVARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION NVARCHAR(64) NOT NULL,
   FORM_NAME    NVARCHAR(200) NOT NULL,
   FORM         NVARCHAR(MAX) NOT NULL,
   ANSWERS      NVARCHAR(MAX),
   SCORE        DECIMAL(5,1),
   STATE        NVARCHAR(16) NOT NULL,
   AGENT        NVARCHAR(128),
   EVALUATOR    NVARCHAR(128) NOT NULL,
   CALIBRATION  NVARCHAR(200),
   CREATED      DATETIME2(3) NOT NULL,
   SUBMITTED    DATETIME2(3),
   APPEAL       NVARCHAR(4000),
   APPEALED     DATETIME2(3),
   DECISION     NVARCHAR(4000),
   DECIDED_BY   NVARCHAR(128),
   DECIDED      DATETIME2(3),
   COACHING     NVARCHAR(4000),
   ACKNOWLEDGED DATETIME2(3),
   DELETED      DATETIME2(3)
);
CREATE INDEX BLADE_EVALUATION_CONV ON BLADE_EVALUATION (CONVERSATION);
CREATE INDEX BLADE_EVALUATION_AGENT ON BLADE_EVALUATION (AGENT);
GO

-- Words the recognizer gets wrong: what it writes (HEARD, lower case, single
-- spaced) and what was said (READS), such as "take silents" for "take Xeljanz".
-- LANGUAGE is a language tag (en, es-MX) or * for every language. Each media
-- server applies the PUBLISHED entries to every line it recognizes, in the
-- party's language (framework.v3.misheard). An entry is published by a person, or
-- by itself when enough reviewers' votes agree (BLADE_MISHEARD_VOTE: one per
-- reviewer, call and heard words); one the votes cannot settle is HELD.
CREATE TABLE BLADE_MISHEARD (
   ID           NVARCHAR(36) NOT NULL PRIMARY KEY,
   HEARD        NVARCHAR(200) NOT NULL,
   READS        NVARCHAR(200) NOT NULL,
   LANGUAGE     NVARCHAR(16) NOT NULL DEFAULT '*',
   NOTE         NVARCHAR(400),
   CREATED      DATETIME2(3) NOT NULL,
   CREATED_BY   NVARCHAR(128) NOT NULL,
   STATE        NVARCHAR(16) NOT NULL DEFAULT 'PUBLISHED',
   PUBLISHED    DATETIME2(3),
   PUBLISHED_BY NVARCHAR(128)
);
CREATE UNIQUE INDEX BLADE_MISHEARD_HEARD ON BLADE_MISHEARD (HEARD, LANGUAGE);
CREATE TABLE BLADE_MISHEARD_VOTE (
   ID           NVARCHAR(36) NOT NULL PRIMARY KEY,
   HEARD        NVARCHAR(200) NOT NULL,
   READS        NVARCHAR(200) NOT NULL,
   LANGUAGE     NVARCHAR(16) NOT NULL DEFAULT '*',
   CONVERSATION NVARCHAR(64) NOT NULL,
   REVIEWER     NVARCHAR(128) NOT NULL,
   CREATED      DATETIME2(3) NOT NULL
);
CREATE UNIQUE INDEX BLADE_MISHEARD_VOTE_ONE ON BLADE_MISHEARD_VOTE (HEARD, LANGUAGE, CONVERSATION, REVIEWER);
-- Words the recognizer was unsure of on a call (framework.v3.misheard.MisheardSuspect):
-- written by the catalog with the call's other rows, and grouped across calls into
-- the list of suspected misheard words a reviewer is asked about. A reviewer who
-- answers "not misheard" is BLADE_MISHEARD_DISMISSAL; FINAL marks an answer that
-- dismisses it for everyone (phi:misheard).
CREATE TABLE BLADE_MISHEARD_SUSPECT (
   CONVERSATION NVARCHAR(64) NOT NULL,
   TRANSCRIPT   NVARCHAR(32) NOT NULL,
   SEQUENCE     BIGINT NOT NULL,
   WORD         INT NOT NULL,
   HEARD        NVARCHAR(200) NOT NULL,
   LANGUAGE     NVARCHAR(16) NOT NULL,
   START_MS     BIGINT NOT NULL,
   END_MS       BIGINT NOT NULL,
   SCORE        DECIMAL(9,4) NOT NULL,
   PRIMARY KEY (CONVERSATION, TRANSCRIPT, SEQUENCE, WORD)
);
CREATE INDEX BLADE_MISHEARD_SUSPECT_HEARD ON BLADE_MISHEARD_SUSPECT (HEARD, LANGUAGE);
CREATE TABLE BLADE_MISHEARD_DISMISSAL (
   HEARD        NVARCHAR(200) NOT NULL,
   LANGUAGE     NVARCHAR(16) NOT NULL,
   REVIEWER     NVARCHAR(128) NOT NULL,
   FINAL        TINYINT NOT NULL,
   CREATED      DATETIME2(3) NOT NULL,
   PRIMARY KEY (HEARD, LANGUAGE, REVIEWER)
);

-- ─────────────────────────────────────────────────────────────────────────
-- Vorpal Phone accounts (admin/phone); see migrations 017, 018 (SIP digest) and 019 (photo)
-- ─────────────────────────────────────────────────────────────────────────
CREATE TABLE BLADE_PHONE_ACCOUNT (
   ID            NVARCHAR(36) NOT NULL PRIMARY KEY,
   EMAIL         NVARCHAR(254) NOT NULL,
   HANDLE        NVARCHAR(32) NOT NULL,
   DISPLAY_NAME  NVARCHAR(64),
   PASSWORD_HASH NVARCHAR(200) NOT NULL,
   SIP_HA1_MD5   NVARCHAR(32),
   SIP_HA1_SHA256 NVARCHAR(64),
   PHOTO         VARBINARY(MAX),
   VERIFIED      DATETIME2(3),
   CREATED       DATETIME2(3) NOT NULL,
   FAILED_LOGINS INT NOT NULL DEFAULT 0,
   LOCKED_UNTIL  DATETIME2(3),
   STATE         NVARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
);
CREATE UNIQUE INDEX BLADE_PHONE_ACCOUNT_EMAIL ON BLADE_PHONE_ACCOUNT (EMAIL);
CREATE UNIQUE INDEX BLADE_PHONE_ACCOUNT_HANDLE ON BLADE_PHONE_ACCOUNT (HANDLE);
CREATE TABLE BLADE_PHONE_SESSION (
   TOKEN_HASH    NVARCHAR(64) NOT NULL PRIMARY KEY,
   ACCOUNT_ID    NVARCHAR(36) NOT NULL,
   CREATED       DATETIME2(3) NOT NULL,
   EXPIRES       DATETIME2(3) NOT NULL,
   LAST_SEEN     DATETIME2(3),
   DEVICE        NVARCHAR(200)
);
CREATE INDEX BLADE_PHONE_SESSION_ACCOUNT ON BLADE_PHONE_SESSION (ACCOUNT_ID);
CREATE TABLE BLADE_PHONE_EMAIL_TOKEN (
   TOKEN_HASH    NVARCHAR(64) NOT NULL PRIMARY KEY,
   ACCOUNT_ID    NVARCHAR(36) NOT NULL,
   PURPOSE       NVARCHAR(16) NOT NULL,
   CREATED       DATETIME2(3) NOT NULL,
   EXPIRES       DATETIME2(3) NOT NULL,
   USED          DATETIME2(3)
);
CREATE INDEX BLADE_PHONE_EMAIL_TOKEN_ACCOUNT ON BLADE_PHONE_EMAIL_TOKEN (ACCOUNT_ID);

GO


-- ─────────────────────────────────────────────────────────────────────────
-- The block list (services/proxy-block, written by proto/agent)
-- ─────────────────────────────────────────────────────────────────────────
-- Numbers an agent marked. proxy-block's spam connector refuses or tarpits
-- them until the expiry passes, or for good when it is empty; treatment is
-- tarpit, review or decline.
CREATE TABLE spam_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   treatment  VARCHAR(16) DEFAULT 'tarpit' NOT NULL,
   reason     NVARCHAR(64),
   marked_by  NVARCHAR(64),
   marked     DATETIME2(3) DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires    DATETIME2(3) NULL
);
CREATE INDEX spam_numbers_expires ON spam_numbers (expires);
GO

-- ─────────────────────────────────────────────────────────────────────────
-- Source addresses Fraud Detection found probing or flooding. proxy-block's
-- blocked-sources connector refuses them until the expiry passes, or for good
-- when it is empty.
CREATE TABLE blocked_sources (
   address    VARCHAR(45) NOT NULL PRIMARY KEY,
   treatment  VARCHAR(16) DEFAULT 'decline' NOT NULL,
   reason     NVARCHAR(64),
   detail     NVARCHAR(256),
   marked_by  NVARCHAR(64),
   marked     DATETIME2(3) DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires    DATETIME2(3) NULL
);
CREATE INDEX blocked_sources_expires ON blocked_sources (expires);
GO

-- ─────────────────────────────────────────────────────────────────────────
-- Numbers that are never blocked: customers, partners, the company's own
-- callers. proxy-block's block-list lookup checks them first, so a spoofed
-- or mistyped block entry never stops them. Until the expiry, or for good
-- when it is empty.
CREATE TABLE allowed_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   reason     NVARCHAR(64),
   marked_by  NVARCHAR(64),
   marked     DATETIME2(3) DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires    DATETIME2(3) NULL
);
GO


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
   SEEN_BY      NVARCHAR(64),
   FIRST_SEEN   DATETIME2(3) NOT NULL,
   LAST_SEEN    DATETIME2(3) NOT NULL,
   SEEN_COUNT   BIGINT DEFAULT 1 NOT NULL,
   CITY         NVARCHAR(128),
   REGION       NVARCHAR(128),
   COUNTRY      VARCHAR(2),
   LAT          DECIMAL(9,6),
   LON          DECIMAL(9,6),
   LOCATED_FROM NVARCHAR(64),
   AS_NUMBER    BIGINT,
   AS_NAME      NVARCHAR(128),
   HOST_NAME    NVARCHAR(255),
   LOCATED_AT   DATETIME2(3)
);
CREATE INDEX BLADE_NETWORK_ADDRESS_SEEN ON BLADE_NETWORK_ADDRESS (LAST_SEEN);
CREATE INDEX BLADE_NETWORK_ADDRESS_TODO ON BLADE_NETWORK_ADDRESS (LOCATED_AT);
GO


-- ─────────────────────────────────────────────────────────────────────────
-- Retention
-- ─────────────────────────────────────────────────────────────────────────
-- Nothing deletes rows automatically; see sql/retention.sql. At volume the
-- answer here is a partitioned table on `created` with a sliding window, which
-- needs a partition function and scheme this script does not presume to create
-- — filegroup layout is the DBA's decision, not the application's.
