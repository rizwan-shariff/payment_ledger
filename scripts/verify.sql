-- Invariant checks for the payment ledger.
-- Returns ONLY violating rows, each tagged with an invariant name.
-- Empty output means all invariants hold.
-- Run with: psql "$env:DB_URL" -U $env:DB_USER -v ON_ERROR_STOP=1 -tA -f scripts/verify.sql

SELECT 'ledger_entries_sum_not_zero'::text AS invariant,
       NULL::bigint AS account_id,
       NULL::uuid AS transfer_id,
       COALESCE(sum(amount), 0)::text AS details
  FROM ledger_entries
HAVING COALESCE(sum(amount), 0) <> 0

UNION ALL

SELECT 'account_balance_mismatch'::text,
       a.id,
       NULL::uuid,
       format('balance=%s entries_sum=%s', a.balance, COALESCE(sum(e.amount), 0))
  FROM accounts a
  LEFT JOIN ledger_entries e ON e.account_id = a.id
 GROUP BY a.id, a.balance
HAVING a.balance <> COALESCE(sum(e.amount), 0)

UNION ALL

SELECT 'negative_account_balance'::text,
       a.id,
       NULL::uuid,
       format('balance=%s', a.balance)
  FROM accounts a
 WHERE NOT a.allow_negative
   AND a.balance < 0

UNION ALL

SELECT 'idempotency_key_multiple_transfers'::text,
       NULL::bigint,
       NULL::uuid,
       format('key=%s transfers=%s', idempotency_key, count(*))
  FROM transfers
 GROUP BY idempotency_key
HAVING count(*) > 1

UNION ALL

SELECT 'transfer_entries_invalid'::text,
       NULL::bigint,
       t.id,
       format('entries=%s sum=%s', count(e.id), COALESCE(sum(e.amount), 0))
  FROM transfers t
  LEFT JOIN ledger_entries e ON e.transfer_id = t.id
 GROUP BY t.id
HAVING count(e.id) <> 2 OR COALESCE(sum(e.amount), 0) <> 0

ORDER BY invariant, account_id, transfer_id;
