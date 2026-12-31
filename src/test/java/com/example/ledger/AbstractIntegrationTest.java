package com.example.ledger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base for integration tests that exercise the real HTTP API and a real
 * PostgreSQL database. Every test starts from a freshly migrated schema.
 *
 * <p>By default tests connect to the local PostgreSQL 18 database configured
 * by {@code DB_URL}, {@code DB_USER} and {@code DB_PASSWORD} (these default to
 * {@code ledger_test} with user/password {@code ledger}). Running Maven with
 * {@code -Dtestcontainers=true} starts a real {@code postgres:18} Testcontainer
 * instead and points the application at it.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class AbstractIntegrationTest {

    private static final boolean USE_TESTCONTAINERS = Boolean.getBoolean("testcontainers");
    private static final PostgreSQLContainer POSTGRES;

    static {
        if (USE_TESTCONTAINERS) {
            POSTGRES = new PostgreSQLContainer("postgres:18");
            POSTGRES.start();
        } else {
            POSTGRES = null;
        }
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        if (POSTGRES != null) {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
        }
    }

    protected static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort
    protected int port;

    @Autowired
    protected Flyway flyway;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetDatabase() {
        flyway.clean();
        flyway.migrate();
    }

    protected String baseUrl() {
        return "http://localhost:" + port;
    }

    protected HttpResponse<String> postJson(String path, String body) throws Exception {
        return postJson(path, body, null);
    }

    protected HttpResponse<String> postJson(String path, String body, String idempotencyKey) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + path))
                .GET()
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    protected JsonNode json(String body) {
        return JSON.readTree(body);
    }

    protected long createAccount(String ownerName) throws Exception {
        HttpResponse<String> response = postJson("/accounts", "{\"ownerName\":\"" + ownerName + "\"}");
        if (response.statusCode() != 201) {
            throw new IllegalStateException("Account creation failed: " + response.statusCode() + " " + response.body());
        }
        return json(response.body()).get("id").longValue();
    }

    /**
     * Inserts a complete, balanced transfer directly through SQL. Used only by
     * tests that need pre-existing ledger history without going through the
     * transfer API (which is added in Phase 3).
     */
    protected UUID seedTransfer(long fromAccountId, long toAccountId, long amount, String idempotencyKey) {
        UUID transferId = UUID.randomUUID();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            jdbc.sql("""
                            INSERT INTO idempotency_keys (key, request_hash, response_status, response_body)
                            VALUES (:key, 'seed-hash', 201, '{}')
                            """)
                    .param("key", idempotencyKey)
                    .update();
            jdbc.sql("""
                            INSERT INTO transfers (id, idempotency_key, from_account_id, to_account_id, amount)
                            VALUES (:id, :key, :fromId, :toId, :amount)
                            """)
                    .param("id", transferId)
                    .param("key", idempotencyKey)
                    .param("fromId", fromAccountId)
                    .param("toId", toAccountId)
                    .param("amount", amount)
                    .update();
            jdbc.sql("INSERT INTO ledger_entries (transfer_id, account_id, amount) VALUES (:id, :accountId, :amount)")
                    .param("id", transferId)
                    .param("accountId", fromAccountId)
                    .param("amount", -amount)
                    .update();
            jdbc.sql("INSERT INTO ledger_entries (transfer_id, account_id, amount) VALUES (:id, :accountId, :amount)")
                    .param("id", transferId)
                    .param("accountId", toAccountId)
                    .param("amount", amount)
                    .update();
            jdbc.sql("UPDATE accounts SET balance = balance - :amount WHERE id = :id")
                    .param("amount", amount)
                    .param("id", fromAccountId)
                    .update();
            jdbc.sql("UPDATE accounts SET balance = balance + :amount WHERE id = :id")
                    .param("amount", amount)
                    .param("id", toAccountId)
                    .update();
        });
        return transferId;
    }

    /**
     * Runs scripts/verify.sql with the same settings the shell scripts use
     * (tuples only, unaligned) and returns the violating rows.
     */
    protected List<String> verifySqlViolations() throws Exception {
        String sql = Files.readString(Path.of("scripts", "verify.sql"), StandardCharsets.UTF_8).trim();
        if (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1);
        }
        return jdbc.sql(sql)
                .query((rs, rowNum) -> rs.getString("invariant") + " | account=" + rs.getObject("account_id")
                        + " | transfer=" + rs.getObject("transfer_id") + " | " + rs.getString("details"))
                .list();
    }
}
