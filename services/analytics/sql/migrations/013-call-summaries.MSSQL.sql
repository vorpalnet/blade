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
