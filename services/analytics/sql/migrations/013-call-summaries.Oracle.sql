-- Call summaries: the model's draft and every edit a person made to it. One row
-- per version; the newest is the summary shown. A summary is a reading of the
-- call, not the record, so editing it changes nothing recorded, and the rows
-- keep who wrote each version and when.
-- applied-if: table BLADE_SUMMARY
CREATE TABLE BLADE_SUMMARY (
   ID           VARCHAR2(36 CHAR) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   TEXT         VARCHAR2(4000 CHAR) NOT NULL,
   SOURCE       VARCHAR2(16 CHAR) NOT NULL,
   AUTHOR       VARCHAR2(128 CHAR) NOT NULL,
   CREATED      TIMESTAMP NOT NULL
);
CREATE INDEX BLADE_SUMMARY_CONV ON BLADE_SUMMARY (CONVERSATION);
