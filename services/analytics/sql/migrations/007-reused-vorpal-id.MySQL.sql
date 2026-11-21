-- A Vorpal-ID is reused, so two calls may hold the same one at once: a call
-- whose stop was lost, or a new call written before the old one's stop
-- arrived from another server. The key (cluster, id, birth) keeps them apart;
-- the "one open session per correlator" index refused the second for ever.
-- idx_session_correlator still serves the lookup.
ALTER TABLE sessions DROP INDEX session_open_uk, DROP COLUMN open_key;
