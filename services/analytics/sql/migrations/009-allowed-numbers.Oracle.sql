-- Numbers that are never blocked: customers, partners, the company's own
-- callers. proxy-block's block-list.sql checks them before any block, and the
-- block-list API (/proxy-block/api/v1/allowed) writes them.
-- applied-if: table allowed_numbers
CREATE TABLE allowed_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   reason     VARCHAR2(64 CHAR),
   marked_by  VARCHAR2(64 CHAR),
   marked     TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires    TIMESTAMP
);
