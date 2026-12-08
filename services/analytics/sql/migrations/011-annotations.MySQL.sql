-- Annotations on a call's transcript: comments and suggested corrections a
-- reviewer anchors to words, as in a word processor. A separate layer: the
-- recording, its manifest and its transcript are never changed by them.
-- An anchor is a transcript id, a line (SEQUENCE) and a word range; no word
-- range means the whole line. THREAD names the root of a reply. A delete
-- only sets DELETED, so replies and the access record keep their anchor.
-- applied-if: table BLADE_ANNOTATION
CREATE TABLE BLADE_ANNOTATION (
   ID           VARCHAR(36) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR(64) NOT NULL,
   TRANSCRIPT   VARCHAR(32) NOT NULL,
   SEQUENCE     BIGINT NOT NULL,
   FIRST_WORD   BIGINT,
   LAST_WORD    BIGINT,
   QUOTE        VARCHAR(1000),
   KIND         VARCHAR(16) NOT NULL,
   BODY         VARCHAR(4000),
   THREAD       VARCHAR(36),
   AUTHOR       VARCHAR(128) NOT NULL,
   VISIBILITY   VARCHAR(16) NOT NULL,
   VIS_GROUP    VARCHAR(128),
   CREATED      DATETIME(3) NOT NULL,
   EDITED       DATETIME(3),
   RESOLVED     DATETIME(3),
   RESOLVED_BY  VARCHAR(128),
   DELETED      DATETIME(3)
);
CREATE INDEX BLADE_ANNOTATION_CONV ON BLADE_ANNOTATION (CONVERSATION);
