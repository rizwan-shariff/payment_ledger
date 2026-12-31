package com.example.ledger.repository;

import com.example.ledger.model.Account;
import com.example.ledger.model.LedgerEntry;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

    private static final RowMapper<Account> ACCOUNT_MAPPER = (rs, rowNum) -> new Account(
            rs.getLong("id"),
            rs.getString("owner_name"),
            rs.getLong("balance"),
            rs.getBoolean("allow_negative"),
            rs.getObject("created_at", OffsetDateTime.class));

    private static final RowMapper<LedgerEntry> ENTRY_MAPPER = (rs, rowNum) -> new LedgerEntry(
            rs.getLong("id"),
            rs.getObject("transfer_id", UUID.class),
            rs.getLong("account_id"),
            rs.getLong("amount"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Account insert(String ownerName) {
        return jdbc.sql("""
                        INSERT INTO accounts (owner_name)
                        VALUES (:ownerName)
                        RETURNING id, owner_name, balance, allow_negative, created_at
                        """)
                .param("ownerName", ownerName)
                .query(ACCOUNT_MAPPER)
                .single();
    }

    public Optional<Account> findByIdForUpdate(long id) {
        return jdbc.sql("""
                        SELECT id, owner_name, balance, allow_negative, created_at
                          FROM accounts
                         WHERE id = :id
                           FOR UPDATE
                        """)
                .param("id", id)
                .query(ACCOUNT_MAPPER)
                .optional();
    }

    public Optional<Account> findById(long id) {
        return jdbc.sql("""
                        SELECT id, owner_name, balance, allow_negative, created_at
                          FROM accounts
                         WHERE id = :id
                        """)
                .param("id", id)
                .query(ACCOUNT_MAPPER)
                .optional();
    }

    public List<LedgerEntry> findEntries(long accountId, int limit, long offset) {
        return jdbc.sql("""
                        SELECT id, transfer_id, account_id, amount, created_at
                          FROM ledger_entries
                         WHERE account_id = :accountId
                         ORDER BY created_at DESC, id DESC
                         LIMIT :limit OFFSET :offset
                        """)
                .param("accountId", accountId)
                .param("limit", limit)
                .param("offset", offset)
                .query(ENTRY_MAPPER)
                .list();
    }

    public long countEntries(long accountId) {
        return jdbc.sql("SELECT count(*) FROM ledger_entries WHERE account_id = :accountId")
                .param("accountId", accountId)
                .query(Long.class)
                .single();
    }
}
