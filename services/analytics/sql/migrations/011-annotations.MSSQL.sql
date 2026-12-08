-- Annotations on a call's transcript: comments and suggested corrections a
-- reviewer anchors to words, as in a word processor. A separate layer: the
-- recording, its manifest and its transcript are never changed by them.
-- An anchor is a transcript id, a line (SEQUENCE) and a word range; no word
-- range means the whole line. THREAD names the root of a reply. A delete
-- only sets DELETED, so replies and the access record keep their anchor.
-- applied-if: table BLADE_ANNOTATION
CREATE TABLE BLADE_ANNOTATION (
   ID           NVARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION NVARCHAR(64) NOT NULL,
   TRANSCRIPT   NVARCHAR(32) NOT NULL,
   SEQUENCE     BIGINT NOT NULL,
   FIRST_WORD   BIGINT,
   LAST_WORD    BIGINT,
   QUOTE        NVARCHAR(1000),
   KIND         NVARCHAR(16) NOT NULL,
   BODY         NVARCHAR(4000),
   THREAD       NVARCHAR(36),
   AUTHOR       NVARCHAR(128) NOT NULL,
   VISIBILITY   NVARCHAR(16) NOT NULL,
   VIS_GROUP    NVARCHAR(128),
   CREATED      DATETIME2(3) NOT NULL,
   EDITED       DATETIME2(3),
   RESOLVED     DATETIME2(3),
   RESOLVED_BY  NVARCHAR(128),
   DELETED      DATETIME2(3)
);
CREATE INDEX BLADE_ANNOTATION_CONV ON BLADE_ANNOTATION (CONVERSATION);
GO
