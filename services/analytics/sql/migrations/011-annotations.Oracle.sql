-- Annotations on a call's transcript: comments and suggested corrections a
-- reviewer anchors to words, as in a word processor. A separate layer: the
-- recording, its manifest and its transcript are never changed by them.
-- An anchor is a transcript id, a line (SEQUENCE) and a word range; no word
-- range means the whole line. THREAD names the root of a reply. A delete
-- only sets DELETED, so replies and the access record keep their anchor.
-- applied-if: table BLADE_ANNOTATION
CREATE TABLE BLADE_ANNOTATION (
   ID           VARCHAR2(36 CHAR) NOT NULL PRIMARY KEY,
   CONVERSATION VARCHAR2(64 CHAR) NOT NULL,
   TRANSCRIPT   VARCHAR2(32 CHAR) NOT NULL,
   SEQUENCE     NUMBER(19) NOT NULL,
   FIRST_WORD   NUMBER(19),
   LAST_WORD    NUMBER(19),
   QUOTE        VARCHAR2(1000 CHAR),
   KIND         VARCHAR2(16 CHAR) NOT NULL,
   BODY         VARCHAR2(4000 CHAR),
   THREAD       VARCHAR2(36 CHAR),
   AUTHOR       VARCHAR2(128 CHAR) NOT NULL,
   VISIBILITY   VARCHAR2(16 CHAR) NOT NULL,
   VIS_GROUP    VARCHAR2(128 CHAR),
   CREATED      TIMESTAMP NOT NULL,
   EDITED       TIMESTAMP,
   RESOLVED     TIMESTAMP,
   RESOLVED_BY  VARCHAR2(128 CHAR),
   DELETED      TIMESTAMP
);
CREATE INDEX BLADE_ANNOTATION_CONV ON BLADE_ANNOTATION (CONVERSATION);
