-- Words the recognizer gets wrong: what it writes (HEARD, lower case, single
-- spaced) and what was said (READS), such as "take silents" for "take Xeljanz".
-- LANGUAGE is a language tag (en, es-MX) or * for every language. Each media
-- server applies the PUBLISHED entries to every line it recognizes, in the
-- party's language (framework.v3.misheard). An entry is published by a person, or
-- by itself when enough reviewers' votes agree (BLADE_MISHEARD_VOTE: one per
-- reviewer, call and heard words); one the votes cannot settle is HELD.
-- applied-if: table BLADE_MISHEARD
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
