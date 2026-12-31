package com.example.ledger.repository;

import com.example.ledger.model.LedgerEntry;
import com.example.ledger.model.Transfer;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TransferRepository {

    private static final RowMapper<Transfer> TRANSFER_MAPPER = (rs, rowNum) -> new Transfer(
            rs.getObject("id", UUID.class),
            rs.getString("idempotency_key"),
            rs.getLong("from_account_id"),
            rs.getLong("to_account_id"),
            rs.getLong("amount"),
            rs.getObject("created_at", OffsetDateTime.class));

    private static final RowMapper<LedgerEntry> ENTRY_MAPPER = (rs, rowNum) -> new LedgerEntry(
            rs.getLong("id"),
            rs.getObject("transfer_id", UUID.class),
            rs.getLong("account_id"),
            rs.getLong("amount"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    public TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Transfer insertTransfer(UUID id, String idempotencyKey, long fromAccountId, long toAccountId, long amount) {
        return jdbc.sql("""
                        INSERT INTO transfers (id, idempotency_key, from_account_id, to_account_id, amount)
                        VALUES (:id, :idempotencyKey, :fromAccountId, :toAccountId, :amount)
                        RETURNING id, idempotency_key, from_account_id, to_account_id, amount, created_at
                        """)
                .param("id", id)
                .param("idempotencyKey", idempotencyKey)
                .param("fromAccountId", fromAccountId)
                .param("toAccountId", toAccountId)
                .param("amount", amount)
                .query(TRANSFER_MAPPER)
                .single();
    }

    public LedgerEntry insertEntry(UUID transferId, long accountId, long signedAmount) {
        return jdbc.sql("""
                        INSERT INTO ledger_entries (transfer_id, account_id, amount)
                        VALUES (:transferId, :accountId, :amount)
                        RETURNING id, transfer_id, account_id, amount, created_at
                        """)
                .param("transferId", transferId)
                .param("accountId", accountId)
                .param("amount", signedAmount)
                .query(ENTRY_MAPPER)
                .single();
    }

    public int updateBalance(long accountId, long delta) {
        return jdbc.sql("""
                        UPDATE accounts
                           SET balance = balance + :delta
                         WHERE id = :accountId
                        """)
                .param("delta", delta)
                .param("accountId", accountId)
                .update();
    }

    public Optional<Transfer> findById(UUID id) {
        return jdbc.sql("""
                        SELECT id, idempotency_key, from_account_id, to_account_id, amount, created_at
                          FROM transfers
                         WHERE id = :id
                        """)
                .param("id", id)
                .query(TRANSFER_MAPPER)
                .optional();
    }

    public List<LedgerEntry> findEntriesByTransferId(UUID transferId) {
        return jdbc.sql("""
                        SELECT id, transfer_id, account_id, amount, created_at
                          FROM ledger_entries
                         WHERE transfer_id = :transferId
                         ORDER BY id ASC
                        """)
                .param("transferId", transferId)
                .query(ENTRY_MAPPER)
                .list();
    }
}
