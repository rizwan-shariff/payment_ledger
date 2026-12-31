package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.example.ledger.repository.IdempotencyRepository;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

class TransferRollbackTest extends AbstractIntegrationTest {

    @MockitoSpyBean
    private IdempotencyRepository idempotencyRepository;

    @Test
    void forcedFailureAfterEntriesAreInsertedRollsBackEverythingAndRetrySucceeds() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        seedTransfer(1L, alice, 500L, "seed-rollback-funding");
        String key = "rollback-key";

        // saveResponse is the last step, called after the transfer, both entries
        // and both balance updates have been written inside the transaction.
        doThrow(new RuntimeException("simulated crash after entries were inserted"))
                .when(idempotencyRepository).saveResponse(anyString(), anyInt(), anyString());

        String body = "{\"fromAccountId\":" + alice + ",\"toAccountId\":" + bob + ",\"amountPaise\":100}";
        HttpResponse<String> failed = postJson("/transfers", body, key);

        assertThat(failed.statusCode()).isEqualTo(500);
        assertThat(failed.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/problem+json"));
        assertThat(json(failed.body()).get("status").intValue()).isEqualTo(500);
        verify(idempotencyRepository, times(1)).saveResponse(eq(key), eq(201), anyString());

        // Nothing from the failed attempt may persist: no key, no transfer, no entries, no balance change.
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE key = :key")
                .param("key", key).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entries").query(Long.class).single()).isEqualTo(2L);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entries WHERE account_id = :id")
                .param("id", bob).query(Long.class).single()).isZero();
        assertThat(balance(alice)).isEqualTo(500L);
        assertThat(balance(bob)).isZero();

        // The same key can now succeed on retry.
        doCallRealMethod().when(idempotencyRepository).saveResponse(anyString(), anyInt(), anyString());

        HttpResponse<String> retried = postJson("/transfers", body, key);
        assertThat(retried.statusCode()).isEqualTo(201);
        assertThat(retried.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys WHERE key = :key")
                .param("key", key).query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isEqualTo(2L);
        assertThat(balance(alice)).isEqualTo(400L);
        assertThat(balance(bob)).isEqualTo(100L);
        assertThat(verifySqlViolations()).isEmpty();
    }

    private long balance(long accountId) {
        return jdbc.sql("SELECT balance FROM accounts WHERE id = :id")
                .param("id", accountId)
                .query(Long.class)
                .single();
    }
}
