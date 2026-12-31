package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TransferConcurrencyTest extends AbstractIntegrationTest {

    @FunctionalInterface
    private interface IndexedCall {
        HttpResponse<String> call(int index) throws Exception;
    }

    private List<HttpResponse<String>> runConcurrently(int count, IndexedCall call) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < count; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    start.await();
                    return call.call(index);
                }));
            }
            start.countDown();
            List<HttpResponse<String>> results = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                results.add(future.get(180, TimeUnit.SECONDS));
            }
            return results;
        }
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

    private boolean isReplay(HttpResponse<String> response) {
        return response.headers().firstValue("Idempotent-Replayed").isPresent();
    }

    @Test
    void fiftySimultaneousRequestsWithOneKeyCreateExactlyOneTransfer() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        seedTransfer(1L, alice, 1_000L, "seed-key-race");
        String key = "same-key-50";

        List<HttpResponse<String>> responses = runConcurrently(50, i -> transfer(key, alice, bob, 100L));

        assertThat(responses).hasSize(50);
        assertThat(responses).allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(201));
        Set<String> bodies = new HashSet<>();
        for (HttpResponse<String> response : responses) {
            bodies.add(response.body());
        }
        assertThat(bodies).hasSize(1);
        long replays = responses.stream().filter(this::isReplay).count();
        assertThat(replays).isEqualTo(49L);

        assertThat(jdbc.sql("SELECT count(*) FROM transfers WHERE idempotency_key = :key")
                .param("key", key).query(Long.class).single()).isEqualTo(1L);
        assertThat(balance(alice)).isEqualTo(900L);
        assertThat(balance(bob)).isEqualTo(100L);
        assertThat(verifySqlViolations()).isEmpty();
    }

    @Test
    void thousandConcurrentTransfersInBothDirectionsDoNotDeadlock() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        seedTransfer(1L, alice, 1_000_000L, "seed-mixed-alice");
        seedTransfer(1L, bob, 1_000_000L, "seed-mixed-bob");

        List<HttpResponse<String>> responses = runConcurrently(1000, i -> {
            long from = (i % 2 == 0) ? alice : bob;
            long to = (i % 2 == 0) ? bob : alice;
            return transfer("mixed-" + i, from, to, 1L);
        });

        assertThat(responses).hasSize(1000);
        assertThat(responses).allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(201));
        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isEqualTo(1_002L);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entries").query(Long.class).single()).isEqualTo(2_004L);
        assertThat(balance(alice)).isEqualTo(1_000_000L);
        assertThat(balance(bob)).isEqualTo(1_000_000L);
        assertThat(balance(1L)).isEqualTo(-2_000_000L);
        assertThat(verifySqlViolations()).isEmpty();
    }

    @Test
    void twoHundredConcurrentTransfersOfTenFromBalanceOfOneHundredYieldExactlyTenSuccesses() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        seedTransfer(1L, alice, 100L, "seed-drain");

        List<HttpResponse<String>> responses = runConcurrently(200, i -> transfer("drain-" + i, alice, bob, 10L));

        long successes = responses.stream().filter(r -> r.statusCode() == 201).count();
        long insufficient = responses.stream().filter(r -> r.statusCode() == 422).count();
        assertThat(successes).isEqualTo(10L);
        assertThat(insufficient).isEqualTo(190L);

        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isEqualTo(11L);
        assertThat(balance(alice)).isZero();
        assertThat(balance(bob)).isEqualTo(100L);

        int failedIndex = -1;
        for (int i = 0; i < responses.size(); i++) {
            if (responses.get(i).statusCode() == 422) {
                failedIndex = i;
                break;
            }
        }
        assertThat(failedIndex).isNotNegative();
        HttpResponse<String> replay = transfer("drain-" + failedIndex, alice, bob, 10L);
        assertThat(replay.statusCode()).isEqualTo(422);
        assertThat(isReplay(replay)).isTrue();
        assertThat(replay.body()).isEqualTo(responses.get(failedIndex).body());
        assertThat(verifySqlViolations()).isEmpty();
    }

    @Test
    void verifySqlReturnsZeroRowsAfterConcurrentTransfers() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        long carol = createAccount("Carol");
        seedTransfer(1L, alice, 50_000L, "seed-verify-alice");
        seedTransfer(1L, bob, 50_000L, "seed-verify-bob");
        seedTransfer(1L, carol, 50_000L, "seed-verify-carol");

        List<HttpResponse<String>> responses = runConcurrently(300, i -> {
            int pick = i % 3;
            if (pick == 0) {
                return transfer("verify-mixed-a-" + i, alice, bob, 5L);
            }
            if (pick == 1) {
                return transfer("verify-mixed-b-" + i, bob, carol, 3L);
            }
            return transfer("verify-mixed-c-" + i, carol, alice, 2L);
        });

        assertThat(responses).allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(201));
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE key LIKE 'verify-mixed-%'")
                .query(Long.class).single()).isEqualTo(300L);
        assertThat(verifySqlViolations()).isEmpty();
    }
}
