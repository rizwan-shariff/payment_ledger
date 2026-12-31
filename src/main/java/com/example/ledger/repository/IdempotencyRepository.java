package com.example.ledger.repository;

import com.example.ledger.model.IdempotencyRecord;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class IdempotencyRepository {

    private static final RowMapper<IdempotencyRecord> MAPPER = (rs, rowNum) -> new IdempotencyRecord(
            rs.getString("key"),
            rs.getString("request_hash"),
            rs.getObject("response_status", Integer.class),
            rs.getString("response_body"));

    private final JdbcClient jdbc;

    public IdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the key in-flight. If another transaction already inserted the
     * same key, PostgreSQL makes this statement wait for that transaction to
     * commit or roll back, then returns 0 rows inserted.
     */
    public int insertIfAbsent(String key, String requestHash) {
        return jdbc.sql("""
                        INSERT INTO idempotency_keys (key, request_hash)
                        VALUES (:key, :requestHash)
                        ON CONFLICT (key) DO NOTHING
                        """)
                .param("key", key)
                .param("requestHash", requestHash)
                .update();
    }

    public Optional<IdempotencyRecord> findByKey(String key) {
        return jdbc.sql("""
                        SELECT key, request_hash, response_status, response_body
                          FROM idempotency_keys
                         WHERE key = :key
                        """)
                .param("key", key)
                .query(MAPPER)
                .optional();
    }

    public int saveResponse(String key, int responseStatus, String responseBody) {
        return jdbc.sql("""
                        UPDATE idempotency_keys
                           SET response_status = :responseStatus,
                               response_body = :responseBody
                         WHERE key = :key
                        """)
                .param("responseStatus", responseStatus)
                .param("responseBody", responseBody)
                .param("key", key)
                .update();
    }
}
