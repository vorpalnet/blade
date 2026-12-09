-- Coaching on a quality evaluation: what the evaluator tells the agent to do
-- differently, and when the agent acknowledged reading it.
-- applied-if: column BLADE_EVALUATION.COACHING
-- applied-if: column BLADE_EVALUATION.ACKNOWLEDGED
ALTER TABLE BLADE_EVALUATION ADD COLUMN COACHING VARCHAR(4000) NULL, ADD COLUMN ACKNOWLEDGED DATETIME(3) NULL;
