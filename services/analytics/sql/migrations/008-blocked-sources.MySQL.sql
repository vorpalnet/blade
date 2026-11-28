-- Source addresses Fraud Detection (services/fraud) found probing or flooding.
-- proxy-block's blocked-sources.sql reads it, by the address a request came
-- from, until expires_at passes. Fraudsters rotate caller IDs; the address
-- their packets come from is the identity they cannot fake.
-- applied-if: table blocked_sources
CREATE TABLE blocked_sources (
   address    VARCHAR(45) NOT NULL PRIMARY KEY,
   treatment  VARCHAR(16) DEFAULT 'decline' NOT NULL,
   reason     VARCHAR(64),
   detail     VARCHAR(256),
   marked_by  VARCHAR(64),
   marked_at  DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3) NOT NULL,
   expires_at DATETIME(3) NOT NULL
);
CREATE INDEX blocked_sources_expires ON blocked_sources (expires_at);
