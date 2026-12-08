-- Legal holds: a call that must not be deleted while a matter is open. One row
-- per hold; a hold is released, never deleted, so the history of who held a
-- call and why survives the release. Anything that deletes recordings refuses a
-- conversation with an unreleased hold.
-- applied-if: table BLADE_HOLD
CREATE TABLE BLADE_HOLD (
   ID           NVARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION NVARCHAR(64) NOT NULL,
   MATTER       NVARCHAR(200) NOT NULL,
   PLACED_BY    NVARCHAR(128) NOT NULL,
   PLACED       DATETIME2(3) NOT NULL,
   RELEASED_BY  NVARCHAR(128),
   RELEASED     DATETIME2(3)
);
CREATE INDEX BLADE_HOLD_CONV ON BLADE_HOLD (CONVERSATION);
GO
