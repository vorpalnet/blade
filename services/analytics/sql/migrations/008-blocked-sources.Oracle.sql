-- Source addresses Fraud Detection (services/fraud) found probing or flooding.
-- proxy-block's blocked-sources.sql reads it, by the address a request came
-- from, until expires_at passes. Fraudsters rotate caller IDs; the address
-- their packets come from is the identity they cannot fake.
-- applied-if: table blocked_sources
CREATE TABLE blocked_sources (
   address    VARCHAR(45) NOT NULL PRIMARY KEY,
   treatment  VARCHAR(16) DEFAULT 'decline' NOT NULL,
   reason     VARCHAR2(64 CHAR),
   detail     VARCHAR2(256 CHAR),
   marked_by  VARCHAR2(64 CHAR),
   marked_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires_at TIMESTAMP NOT NULL
);
CREATE INDEX blocked_sources_expires ON blocked_sources (expires_at);
