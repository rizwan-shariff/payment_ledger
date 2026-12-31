package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;

class SchemaAndTriggersTest extends AbstractIntegrationTest {

    @Test
    void flywaySeedsSystemAccountWithNegativeBalanceAllowed() {
        Map<String, Object> system = jdbc.sql(
                        "SELECT id, owner_name, balance, allow_negative FROM accounts WHERE id = 1")
                .query()
                .singleRow();

        assertThat(((Number) system.get("id")).longValue()).isEqualTo(1L);
        assertThat(system.get("owner_name")).isEqualTo("SYSTEM");
        assertThat(((Number) system.get("balance")).longValue()).isZero();
        assertThat(system.get("allow_negative")).isEqualTo(true);
    }

    @Test
    void updateAndDeleteOnTransfersAndLedgerEntriesAreRejectedByDatabase() throws Exception {
        long alice = createAccount("Alice");
        UUID transferId = seedTransfer(1L, alice, 500L, "seed-immutable");

        assertThatThrownBy(() -> jdbc.sql("UPDATE transfers SET amount = 999 WHERE id = :id")
                .param("id", transferId).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbc.sql("DELETE FROM transfers WHERE id = :id")
                .param("id", transferId).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbc.sql("UPDATE ledger_entries SET amount = 999 WHERE account_id = :id")
                .param("id", alice).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbc.sql("DELETE FROM ledger_entries WHERE account_id = :id")
                .param("id", alice).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        // The rejected mutations left the original rows untouched.
        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isEqualTo(1L);
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entries").query(Long.class).single()).isEqualTo(2L);
        assertThat(jdbc.sql("SELECT balance FROM accounts WHERE id = :id").param("id", alice)
                .query(Long.class).single()).isEqualTo(500L);
    }

    @Test
    void transferWithoutEntriesIsRejectedAtCommitByDeferredTrigger() throws Exception {
        long alice = createAccount("Alice");
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        String key = "seed-unbalanced-missing-entries";

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            UUID transferId = UUID.randomUUID();
            jdbc.sql("INSERT INTO idempotency_keys (key, request_hash) VALUES (:key, 'h')")
                    .param("key", key).update();
            jdbc.sql("""
                            INSERT INTO transfers (id, idempotency_key, from_account_id, to_account_id, amount)
                            VALUES (:id, :key, 1, :toId, 100)
                            """)
                    .param("id", transferId).param("key", key).param("toId", alice).update();
        }))
                .hasStackTraceContaining("must have exactly two entries summing to zero");

        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM idempotency_keys").query(Long.class).single()).isZero();
    }

    @Test
    void transferWhoseEntriesDoNotSumToZeroIsRejectedAtCommit() throws Exception {
        long alice = createAccount("Alice");
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        String key = "seed-unbalanced-sum";

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            UUID transferId = UUID.randomUUID();
            jdbc.sql("INSERT INTO idempotency_keys (key, request_hash) VALUES (:key, 'h')")
                    .param("key", key).update();
            jdbc.sql("""
                            INSERT INTO transfers (id, idempotency_key, from_account_id, to_account_id, amount)
                            VALUES (:id, :key, 1, :toId, 100)
                            """)
                    .param("id", transferId).param("key", key).param("toId", alice).update();
            jdbc.sql("INSERT INTO ledger_entries (transfer_id, account_id, amount) VALUES (:id, 1, -100)")
                    .param("id", transferId).update();
            jdbc.sql("INSERT INTO ledger_entries (transfer_id, account_id, amount) VALUES (:id, :toId, 90)")
                    .param("id", transferId).param("toId", alice).update();
        }))
                .hasStackTraceContaining("must have exactly two entries summing to zero");

        assertThat(jdbc.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entries").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT balance FROM accounts WHERE id = :id").param("id", alice)
                .query(Long.class).single()).isZero();
    }

    @Test
    void balancedTransferCommitsAndVerifySqlReportsNoViolations() throws Exception {
        long alice = createAccount("Alice");
        long bob = createAccount("Bob");
        seedTransfer(1L, alice, 1_000L, "seed-a");
        seedTransfer(alice, bob, 250L, "seed-b");

        List<String> violations = verifySqlViolations();
        assertThat(violations).isEmpty();
        assertThat(jdbc.sql("SELECT balance FROM accounts WHERE id = :id").param("id", alice)
                .query(Long.class).single()).isEqualTo(750L);
        assertThat(jdbc.sql("SELECT balance FROM accounts WHERE id = :id").param("id", bob)
                .query(Long.class).single()).isEqualTo(250L);
        assertThat(jdbc.sql("SELECT balance FROM accounts WHERE id = 1").query(Long.class).single())
                .isEqualTo(-1_000L);
    }

    @Test
    void databaseRejectsNegativeBalanceOnNormalAccount() throws Exception {
        long alice = createAccount("Alice");

        assertThatThrownBy(() -> jdbc.sql("UPDATE accounts SET balance = balance - 1 WHERE id = :id")
                .param("id", alice).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("accounts_non_negative");
    }
}
