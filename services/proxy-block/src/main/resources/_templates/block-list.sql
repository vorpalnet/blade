-- Allowed numbers, blocked numbers and blocked source addresses in one round
-- trip. The first row wins: an allowed number before any block, so a spoofed
-- or mistyped block entry never stops a customer; then the number's block,
-- then the address's. No row means the caller is on no list.
-- ${ani} and ${source} are bound as parameters. An entry with no expiry
-- lasts until it is removed. Oracle reports the columns as LISTED and
-- TREATMENT, MySQL and PostgreSQL in lower case; the selectors' attributes
-- must match.
SELECT listed, treatment FROM (
  SELECT 1 AS pick, 'allow' AS listed, CAST(NULL AS VARCHAR(16)) AS treatment
    FROM allowed_numbers
   WHERE tn = ${ani} AND (expires IS NULL OR expires > CURRENT_TIMESTAMP)
  UNION ALL
  SELECT 2, 'block', treatment
    FROM spam_numbers
   WHERE tn = ${ani} AND (expires IS NULL OR expires > CURRENT_TIMESTAMP)
  UNION ALL
  SELECT 3, 'block', treatment
    FROM blocked_sources
   WHERE address = ${source} AND (expires IS NULL OR expires > CURRENT_TIMESTAMP)
) lists
ORDER BY pick
