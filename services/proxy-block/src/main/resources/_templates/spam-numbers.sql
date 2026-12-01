-- Numbers agents marked as spam, for as long as the mark lasts (for good when
-- it has no expiry). block-list.sql reads this, allowed numbers and blocked
-- sources in one query.
-- ${ani} is bound as a parameter. Oracle reports the columns as LISTED and
-- TREATMENT, MySQL and PostgreSQL in lower case; the selectors' attributes must match.
SELECT 'block' AS listed, treatment
FROM spam_numbers
WHERE tn = ${ani}
  AND (expires IS NULL OR expires > CURRENT_TIMESTAMP)
