-- Legal holds: a call that must not be deleted while a matter is open. One row
-- per hold; a hold is released, never deleted, so the history of who held a
-- call and why survives the release. Anything that deletes recordings refuses a
-- conversation with an unreleased hold.
-- applied-if: table BLADE_HOLD
CREATE TABLE BLADE_HOLD (
   ID           VARCHAR2(36 CHAR) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   MATTER       VARCHAR2(200 CHAR) NOT NULL,
   PLACED_BY    VARCHAR2(128 CHAR) NOT NULL,
   PLACED       TIMESTAMP NOT NULL,
   RELEASED_BY  VARCHAR2(128 CHAR),
   RELEASED     TIMESTAMP
);
CREATE INDEX BLADE_HOLD_CONV ON BLADE_HOLD (CONVERSATION);
