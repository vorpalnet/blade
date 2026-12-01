-- Numbers that are never blocked: customers, partners, the company's own
-- callers. proxy-block's block-list.sql checks them before any block, and the
-- block-list API (/proxy-block/api/v1/allowed) writes them.
-- applied-if: table allowed_numbers
CREATE TABLE allowed_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   reason     VARCHAR(64),
   marked_by  VARCHAR(64),
   marked     DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3) NOT NULL,
   expires    DATETIME(3)
);
