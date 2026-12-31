-- transfers and ledger_entries are append-only: the ledger must never be rewritten.
CREATE FUNCTION reject_ledger_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Table % is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER transfers_no_update_delete
    BEFORE UPDATE OR DELETE ON transfers
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

CREATE TRIGGER ledger_entries_no_update_delete
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

-- At commit time every transfer must have exactly two entries that sum to zero.
-- The constraint trigger is DEFERRABLE INITIALLY DEFERRED so the transfer row and
-- both of its entries can be inserted in any order inside one transaction.
CREATE FUNCTION enforce_transfer_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_transfer_id UUID;
    v_count BIGINT;
    v_sum BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'transfers' THEN
        v_transfer_id := NEW.id;
    ELSE
        v_transfer_id := NEW.transfer_id;
    END IF;

    SELECT count(*), COALESCE(sum(amount), 0)
      INTO v_count, v_sum
      FROM ledger_entries
     WHERE transfer_id = v_transfer_id;

    IF v_count <> 2 OR v_sum <> 0 THEN
        RAISE EXCEPTION 'Transfer % must have exactly two entries summing to zero (count=%, sum=%)',
            v_transfer_id, v_count, v_sum
            USING ERRCODE = '23514';
    END IF;

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER transfers_balanced
    AFTER INSERT ON transfers
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION enforce_transfer_balanced();

CREATE CONSTRAINT TRIGGER ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION enforce_transfer_balanced();
