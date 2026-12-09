-- Coaching on a quality evaluation: what the evaluator tells the agent to do
-- differently, and when the agent acknowledged reading it.
-- applied-if: column BLADE_EVALUATION.COACHING
-- applied-if: column BLADE_EVALUATION.ACKNOWLEDGED
ALTER TABLE BLADE_EVALUATION ADD COACHING NVARCHAR(4000) NULL, ACKNOWLEDGED DATETIME2(3) NULL;
GO
