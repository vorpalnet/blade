-- Quality evaluations: a call scored against a form. FORM holds the form as it
-- was when scored, so editing a form never changes a score already given.
-- ANSWERS is JSON, one entry per question. STATE runs DRAFT, SUBMITTED,
-- APPEALED, DECIDED; a discarded draft sets DELETED. CALIBRATION names a session
-- in which several evaluators score the same call to compare their judgement.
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
   DELETED      DATETIME2(3)
);
CREATE INDEX BLADE_EVALUATION_CONV ON BLADE_EVALUATION (CONVERSATION);
CREATE INDEX BLADE_EVALUATION_AGENT ON BLADE_EVALUATION (AGENT);
GO
