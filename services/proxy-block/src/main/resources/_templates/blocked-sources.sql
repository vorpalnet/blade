-- Source addresses Fraud Detection flagged, for as long as the entry lasts (for
-- good when it has no expiry). block-list.sql reads this with the number lists.
-- ${source} is bound as a parameter: the address the INVITE came from (a sip
-- selector on the originIP attribute). Oracle reports the columns as LISTED and
-- TREATMENT, MySQL and PostgreSQL in lower case; the selectors' attributes must match.
SELECT 'block' AS listed, treatment
FROM blocked_sources
WHERE address = ${source}
  AND (expires IS NULL OR expires > CURRENT_TIMESTAMP)
