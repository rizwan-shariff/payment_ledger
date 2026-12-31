-- The SYSTEM account is allowed to go negative. Every deposit is a transfer
-- from SYSTEM, which keeps the sum of all ledger entries equal to zero.
INSERT INTO accounts (id, owner_name, allow_negative)
VALUES (1, 'SYSTEM', TRUE);

SELECT setval(pg_get_serial_sequence('accounts', 'id'), 1, TRUE);
