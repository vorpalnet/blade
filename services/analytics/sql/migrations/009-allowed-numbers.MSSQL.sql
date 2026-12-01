-- Numbers that are never blocked: customers, partners, the company's own
-- callers. proxy-block's block-list.sql checks them before any block, and the
-- block-list API (/proxy-block/api/v1/allowed) writes them.
-- applied-if: table allowed_numbers
CREATE TABLE allowed_numbers (
   tn         VARCHAR(15) NOT NULL PRIMARY KEY,
   reason     NVARCHAR(64),
   marked_by  NVARCHAR(64),
   marked     DATETIME2(3) DEFAULT CURRENT_TIMESTAMP NOT NULL,
   expires    DATETIME2(3) NULL
);
GO
