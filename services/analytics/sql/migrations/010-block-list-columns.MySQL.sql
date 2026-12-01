-- The block-list tables' times are named for what they are: expires_at becomes
-- expires and marked_at becomes marked, as the rest of the schema names its
-- times (created). expires may now be empty: an entry with no expiry lasts
-- until it is removed. Numbers and addresses rotate, so the agent console and
-- Fraud Detection still set one; the API and an operator may not.
-- applied-if: column spam_numbers.expires
ALTER TABLE spam_numbers CHANGE marked_at marked DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3) NOT NULL;
ALTER TABLE spam_numbers CHANGE expires_at expires DATETIME(3) NULL;
ALTER TABLE blocked_sources CHANGE marked_at marked DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3) NOT NULL;
ALTER TABLE blocked_sources CHANGE expires_at expires DATETIME(3) NULL;
