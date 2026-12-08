-- Quality evaluations: a call scored against a form. FORM holds the form as it
-- was when scored, so editing a form never changes a score already given.
-- ANSWERS is JSON, one entry per question. STATE runs DRAFT, SUBMITTED,
-- APPEALED, DECIDED; a discarded draft sets DELETED. CALIBRATION names a session
-- in which several evaluators score the same call to compare their judgement.
-- applied-if: table BLADE_EVALUATION
CREATE TABLE BLADE_EVALUATION (
   ID           VARCHAR2(36 CHAR) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   FORM_NAME    VARCHAR2(200 CHAR) NOT NULL,
   FORM         CLOB NOT NULL,
   ANSWERS      CLOB,
   SCORE        NUMBER(5,1),
   STATE        VARCHAR2(16 CHAR) NOT NULL,
   AGENT        VARCHAR2(128 CHAR),
   EVALUATOR    VARCHAR2(128 CHAR) NOT NULL,
   CALIBRATION  VARCHAR2(200 CHAR),
   CREATED      TIMESTAMP NOT NULL,
   SUBMITTED    TIMESTAMP,
   APPEAL       VARCHAR2(4000 CHAR),
   APPEALED     TIMESTAMP,
   DECISION     VARCHAR2(4000 CHAR),
   DECIDED_BY   VARCHAR2(128 CHAR),
   DECIDED      TIMESTAMP,
   DELETED      TIMESTAMP
);
CREATE INDEX BLADE_EVALUATION_CONV ON BLADE_EVALUATION (CONVERSATION);
CREATE INDEX BLADE_EVALUATION_AGENT ON BLADE_EVALUATION (AGENT);
