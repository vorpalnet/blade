-- Words the recognizer gets wrong: what it writes (HEARD, lower case, single
-- spaced) and what was said (READS), such as "take silents" for "take Xeljanz".
-- LANGUAGE is a language tag (en, es-MX) or * for every language. Each media
-- server applies the PUBLISHED entries to every line it recognizes, in the
-- party's language (framework.v3.misheard). An entry is published by a person, or
-- by itself when enough reviewers' votes agree (BLADE_MISHEARD_VOTE: one per
-- reviewer, call and heard words); one the votes cannot settle is HELD.
-- applied-if: table BLADE_MISHEARD
CREATE TABLE BLADE_MISHEARD (
   ID           VARCHAR2(36 CHAR) NOT NULL PRIMARY KEY,
   HEARD        VARCHAR2(200 CHAR) NOT NULL,
   READS        VARCHAR2(200 CHAR) NOT NULL,
   LANGUAGE     VARCHAR2(16 CHAR) DEFAULT '*' NOT NULL,
   NOTE         VARCHAR2(400 CHAR),
   CREATED      TIMESTAMP NOT NULL,
   CREATED_BY   VARCHAR2(128 CHAR) NOT NULL,
   STATE        VARCHAR2(16 CHAR) DEFAULT 'PUBLISHED' NOT NULL,
   PUBLISHED    TIMESTAMP,
   PUBLISHED_BY VARCHAR2(128 CHAR)
);
CREATE UNIQUE INDEX BLADE_MISHEARD_HEARD ON BLADE_MISHEARD (HEARD, LANGUAGE);
CREATE TABLE BLADE_MISHEARD_VOTE (
   ID           VARCHAR2(36 CHAR) NOT NULL PRIMARY KEY,
   HEARD        VARCHAR2(200 CHAR) NOT NULL,
   READS        VARCHAR2(200 CHAR) NOT NULL,
   LANGUAGE     VARCHAR2(16 CHAR) DEFAULT '*' NOT NULL,
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   REVIEWER     VARCHAR2(128 CHAR) NOT NULL,
   CREATED      TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX BLADE_MISHEARD_VOTE_ONE ON BLADE_MISHEARD_VOTE (HEARD, LANGUAGE, CONVERSATION, REVIEWER);
-- Words the recognizer was unsure of on a call (framework.v3.misheard.MisheardSuspect):
-- written by the catalog with the call's other rows, and grouped across calls into
-- the list of suspected misheard words a reviewer is asked about. A reviewer who
-- answers "not misheard" is BLADE_MISHEARD_DISMISSAL; FINAL marks an answer that
-- dismisses it for everyone (phi:misheard).
CREATE TABLE BLADE_MISHEARD_SUSPECT (
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   TRANSCRIPT   VARCHAR2(32 CHAR) NOT NULL,
   SEQUENCE     NUMBER(19) NOT NULL,
   WORD         NUMBER(10) NOT NULL,
   HEARD        VARCHAR2(200 CHAR) NOT NULL,
   LANGUAGE     VARCHAR2(16 CHAR) NOT NULL,
   START_MS     NUMBER(19) NOT NULL,
   END_MS       NUMBER(19) NOT NULL,
   SCORE        NUMBER(9,4) NOT NULL,
   PRIMARY KEY (CONVERSATION, TRANSCRIPT, SEQUENCE, WORD)
);
CREATE INDEX BLADE_MISHEARD_SUSPECT_HEARD ON BLADE_MISHEARD_SUSPECT (HEARD, LANGUAGE);
CREATE TABLE BLADE_MISHEARD_DISMISSAL (
   HEARD        VARCHAR2(200 CHAR) NOT NULL,
   LANGUAGE     VARCHAR2(16 CHAR) NOT NULL,
   REVIEWER     VARCHAR2(128 CHAR) NOT NULL,
   FINAL        NUMBER(1) NOT NULL,
   CREATED      TIMESTAMP NOT NULL,
   PRIMARY KEY (HEARD, LANGUAGE, REVIEWER)
);
