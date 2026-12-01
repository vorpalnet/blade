-- The block-list tables' times are named for what they are: expires_at becomes
-- expires and marked_at becomes marked, as the rest of the schema names its
-- times (created). expires may now be empty: an entry with no expiry lasts
-- until it is removed. Numbers and addresses rotate, so the agent console and
-- Fraud Detection still set one; the API and an operator may not.
-- applied-if: column spam_numbers.expires
ALTER TABLE spam_numbers RENAME COLUMN expires_at TO expires;
ALTER TABLE spam_numbers RENAME COLUMN marked_at TO marked;
ALTER TABLE spam_numbers MODIFY (expires NULL);
ALTER TABLE blocked_sources RENAME COLUMN expires_at TO expires;
ALTER TABLE blocked_sources RENAME COLUMN marked_at TO marked;
ALTER TABLE blocked_sources MODIFY (expires NULL);
