-- Quality evaluations: a call scored against a form. FORM holds the form as it
-- was when scored, so editing a form never changes a score already given.
-- ANSWERS is JSON, one entry per question. STATE runs DRAFT, SUBMITTED,
-- APPEALED, DECIDED; a discarded draft sets DELETED. CALIBRATION names a session
-- in which several evaluators score the same call to compare their judgement.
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
   DELETED      DATETIME(3)
);
CREATE INDEX BLADE_EVALUATION_CONV ON BLADE_EVALUATION (CONVERSATION);
CREATE INDEX BLADE_EVALUATION_AGENT ON BLADE_EVALUATION (AGENT);
