-- The block-list tables' times are named for what they are: expires_at becomes
-- expires and marked_at becomes marked, as the rest of the schema names its
-- times (created). expires may now be empty: an entry with no expiry lasts
-- until it is removed. Numbers and addresses rotate, so the agent console and
-- Fraud Detection still set one; the API and an operator may not.
-- applied-if: column spam_numbers.expires
-- SQL Server will not change a column an index covers, so each expiry index is
-- dropped around the change and made again.
DROP INDEX spam_numbers_expires ON spam_numbers;
EXEC sp_rename 'spam_numbers.expires_at', 'expires', 'COLUMN';
EXEC sp_rename 'spam_numbers.marked_at', 'marked', 'COLUMN';
GO
ALTER TABLE spam_numbers ALTER COLUMN expires DATETIME2(3) NULL;
CREATE INDEX spam_numbers_expires ON spam_numbers (expires);
GO
DROP INDEX blocked_sources_expires ON blocked_sources;
EXEC sp_rename 'blocked_sources.expires_at', 'expires', 'COLUMN';
EXEC sp_rename 'blocked_sources.marked_at', 'marked', 'COLUMN';
GO
ALTER TABLE blocked_sources ALTER COLUMN expires DATETIME2(3) NULL;
CREATE INDEX blocked_sources_expires ON blocked_sources (expires);
GO
