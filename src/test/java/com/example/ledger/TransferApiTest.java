package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class TransferApiTest extends AbstractIntegrationTest {

    @Test
    void successfulTransferMovesMoneyAndGetReturnsTransferWithItsTwoEntries() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");

        HttpResponse<String> deposit = transfer("deposit-1", 1L, alice, 1_000L);
        assertThat(deposit.statusCode()).isEqualTo(201);

        HttpResponse<String> response = transfer("transfer-1", alice, bob, 300L);
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
        assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();

        JsonNode body = json(response.body());
        UUID transferId = UUID.fromString(body.get("id").asText());
        assertThat(body.get("idempotencyKey").asText()).isEqualTo("transfer-1");
        assertThat(body.get("fromAccountId").longValue()).isEqualTo(alice);
        assertThat(body.get("toAccountId").longValue()).isEqualTo(bob);
        assertThat(body.get("amountPaise").longValue()).isEqualTo(300L);
        assertThat(body.get("createdAt").asText()).isNotBlank();
        assertThat(body.get("entries").size()).isEqualTo(2);

        JsonNode debit = body.get("entries").get(0);
        JsonNode credit = body.get("entries").get(1);
        assertThat(debit.get("accountId").longValue()).isEqualTo(alice);
        assertThat(debit.get("amount").longValue()).isEqualTo(-300L);
        assertThat(debit.get("transferId").asText()).isEqualTo(transferId.toString());
        assertThat(credit.get("accountId").longValue()).isEqualTo(bob);
        assertThat(credit.get("amount").longValue()).isEqualTo(300L);

        HttpResponse<String> fetched = get("/transfers/" + transferId);
        assertThat(fetched.statusCode()).isEqualTo(200);
        JsonNode fetchedBody = json(fetched.body());
        assertThat(fetchedBody.get("id").asText()).isEqualTo(transferId.toString());
        assertThat(fetchedBody.get("fromAccountId").longValue()).isEqualTo(alice);
        assertThat(fetchedBody.get("toAccountId").longValue()).isEqualTo(bob);
        assertThat(fetchedBody.get("amountPaise").longValue()).isEqualTo(300L);
        assertThat(fetchedBody.get("entries").size()).isEqualTo(2);
        assertThat(fetchedBody.get("entries").get(0).get("amount").longValue()).isEqualTo(-300L);
        assertThat(fetchedBody.get("entries").get(1).get("amount").longValue()).isEqualTo(300L);

        assertThat(balance(alice)).isEqualTo(700L);
        assertThat(balance(bob)).isEqualTo(300L);
        assertThat(balance(1L)).isEqualTo(-1_000L);

        HttpResponse<String> unknownTransfer = get("/transfers/" + UUID.randomUUID());
        assertThat(unknownTransfer.statusCode()).isEqualTo(404);
        assertThat(json(unknownTransfer.body()).get("status").intValue()).isEqualTo(404);
        assertThat(verifySqlViolations()).isEmpty();
    }

    @Test
    void sameKeySameBodyReplaysStoredResponseWithHeader() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        long system = 1L;
        assertThat(transfer("deposit-replay", system, alice, 1_000L).statusCode()).isEqualTo(201);

        HttpResponse<String> first = transfer("replay-key", alice, bob, 250L);
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(first.headers().firstValue("Idempotent-Replayed")).isEmpty();

        HttpResponse<String> second = transfer("replay-key", alice, bob, 250L);
        assertThat(second.statusCode()).isEqualTo(201);
        assertThat(second.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(second.headers().firstValue("Content-Type")).isEqualTo(first.headers().firstValue("Content-Type"));

        // Same key, different body -> 422, and the original row is not modified.
        HttpResponse<String> conflict = transfer("replay-key", alice, bob, 251L);
        assertThat(conflict.statusCode()).isEqualTo(422);
        assertThat(conflict.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(conflict.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
        JsonNode problem = json(conflict.body());
        assertThat(problem.get("status").intValue()).isEqualTo(422);
        assertThat(problem.get("detail").asText()).contains("different request");

        HttpResponse<String> third = transfer("replay-key", alice, bob, 250L);
        assertThat(third.statusCode()).isEqualTo(201);
        assertThat(third.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(third.body()).isEqualTo(first.body());

        assertThat(jdbc.sql("SELECT count(*) FROM transfers WHERE idempotency_key = 'replay-key'")
                .query(Long.class).single()).isEqualTo(1L);
        assertThat(balance(alice)).isEqualTo(750L);
        assertThat(balance(bob)).isEqualTo(250L);
        assertThat(verifySqlViolations()).isEmpty();
    }

    @Test
    void unknownAccountBusinessRejectionIsStoredAndReplayed() throws Exception {
        long bob = createAccount("Bob");
        String key = "missing-account";

        HttpResponse<String> first = transfer(key, 999_999L, bob, 100L);
        assertThat(first.statusCode()).isEqualTo(404);
        assertThat(first.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(first.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
        JsonNode problem = json(first.body());
        assertThat(problem.get("status").intValue()).isEqualTo(404);
        assertThat(problem.get("title").asText()).isEqualTo("Not Found");

        Map<String, Object> stored = jdbc.sql("""
                        SELECT response_status, response_body
                          FROM idempotency_keys
                         WHERE key = :key
                        """)
                .param("key", key)
                .query()
                .singleRow();
        assertThat(((Number) stored.get("response_status")).intValue()).isEqualTo(404);
        assertThat(stored.get("response_body")).isEqualTo(first.body());

        HttpResponse<String> replay = transfer(key, 999_999L, bob, 100L);
        assertThat(replay.statusCode()).isEqualTo(404);
        assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(replay.body()).isEqualTo(first.body());

        // Different body with the same key is rejected without touching the stored row.
        HttpResponse<String> conflict = transfer(key, bob, 1L, 100L);
        assertThat(conflict.statusCode()).isEqualTo(422);
        assertThat(conflict.headers().firstValue("Idempotent-Replayed")).isEmpty();

        HttpResponse<String> replayAgain = transfer(key, 999_999L, bob, 100L);
        assertThat(replayAgain.statusCode()).isEqualTo(404);
        assertThat(replayAgain.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(replayAgain.body()).isEqualTo(first.body());

        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isZero();
    }

    @Test
    void insufficientFundsBusinessRejectionIsStoredAndReplayed() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        String key = "insufficient-funds";

        HttpResponse<String> first = transfer(key, alice, bob, 100L);
        assertThat(first.statusCode()).isEqualTo(422);
        assertThat(first.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(first.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
        JsonNode problem = json(first.body());
        assertThat(problem.get("status").intValue()).isEqualTo(422);
        assertThat(problem.get("title").asText()).isEqualTo("Unprocessable Entity");

        Map<String, Object> stored = jdbc.sql("""
                        SELECT response_status, response_body
                          FROM idempotency_keys
                         WHERE key = :key
                        """)
                .param("key", key)
                .query()
                .singleRow();
        assertThat(((Number) stored.get("response_status")).intValue()).isEqualTo(422);
        assertThat(stored.get("response_body")).isEqualTo(first.body());

        HttpResponse<String> replay = transfer(key, alice, bob, 100L);
        assertThat(replay.statusCode()).isEqualTo(422);
        assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(replay.body()).isEqualTo(first.body());

        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entries").query(Long.class).single()).isZero();
        assertThat(balance(alice)).isZero();
        assertThat(balance(bob)).isZero();
    }

    @Test
    void invalidRequestsAreRejectedWith400AndNotStored() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        assertThat(transfer("deposit-validation", 1L, alice, 1_000L).statusCode()).isEqualTo(201);

        // Missing and blank Idempotency-Key.
        assertProblem(postJson("/transfers", "{\"fromAccountId\":" + alice + ",\"toAccountId\":" + bob
                + ",\"amountPaise\":10}"), 400);
        assertProblem(transfer("   ", alice, bob, 10L), 400);
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys").query(Long.class).single()).isEqualTo(1L);

        // Decimal, zero, negative and missing amounts.
        List<String> invalidBodies = List.of(
                "{\"fromAccountId\":" + alice + ",\"toAccountId\":" + bob + ",\"amountPaise\":10.5}",
                "{\"fromAccountId\":" + alice + ",\"toAccountId\":" + bob + ",\"amountPaise\":0}",
                "{\"fromAccountId\":" + alice + ",\"toAccountId\":" + bob + ",\"amountPaise\":-5}",
                "{\"fromAccountId\":" + alice + ",\"toAccountId\":" + bob + "}",
                "{\"fromAccountId\":" + alice + ",\"toAccountId\":" + alice + ",\"amountPaise\":10}",
                "{\"toAccountId\":" + bob + ",\"amountPaise\":10}",
                "{\"fromAccountId\":" + alice + ",\"toAccountId\":" + bob + ",\"amountPaise\":\"ten\"}",
                "not-json");
        for (int i = 0; i < invalidBodies.size(); i++) {
            String key = "validation-" + i;
            HttpResponse<String> response = postJson("/transfers", invalidBodies.get(i), key);
            assertProblem(response, 400);
        }

        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE key LIKE 'validation-%'")
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isEqualTo(1L);
        assertThat(balance(alice)).isEqualTo(1_000L);
        assertThat(balance(bob)).isZero();
        assertThat(verifySqlViolations()).isEmpty();
    }

    @Test
    void sameAccountIsRejectedBeforeTransactionEvenForIdsAboveLongCache() throws Exception {
        // Force the next account id above 127 so boxed Long reference equality would fail.
        jdbc.sql("SELECT setval(pg_get_serial_sequence('accounts', 'id'), 200, true)").query(Long.class).single();
        long largeId = createAccount("Large Id");
        assertThat(largeId).isGreaterThan(127L);
        seedTransfer(1L, largeId, 500L, "seed-large-id");

        String key = "same-account-large-id";
        HttpResponse<String> response = transfer(key, largeId, largeId, 10L);

        assertProblem(response, 400);
        assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE key = :key")
                .param("key", key).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM transfers WHERE idempotency_key = :key")
                .param("key", key).query(Long.class).single()).isZero();
        assertThat(balance(largeId)).isEqualTo(500L);
        assertThat(verifySqlViolations()).isEmpty();
    }

    private HttpResponse<String> transfer(String key, long from, long to, long amountPaise) throws Exception {
        String body = "{\"fromAccountId\":" + from
                + ",\"toAccountId\":" + to
                + ",\"amountPaise\":" + amountPaise + "}";
        return postJson("/transfers", body, key);
    }

    private long balance(long accountId) {
        return jdbc.sql("SELECT balance FROM accounts WHERE id = :id")
                .param("id", accountId)
                .query(Long.class)
                .single();
    }

    private void assertProblem(HttpResponse<String> response, int expectedStatus) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
        JsonNode problem = json(response.body());
        assertThat(problem.get("status").intValue()).isEqualTo(expectedStatus);
        assertThat(problem.get("title").asText()).isNotBlank();
        assertThat(problem.get("detail").asText()).isNotBlank();
    }
}
