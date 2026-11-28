-- Source addresses Fraud Detection flagged, for as long as the entry lasts.
-- ${source} is bound as a parameter: the address the INVITE came from (a sip
-- selector on the originIP attribute). Oracle reports the columns as LISTED and
-- TREATMENT, MySQL and PostgreSQL in lower case; the selectors' attributes must match.
SELECT 'block' AS listed, treatment
FROM blocked_sources
WHERE address = ${source}
  AND expires_at > CURRENT_TIMESTAMP
