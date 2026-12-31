package com.example.ledger.service;

import com.example.ledger.model.Account;
import com.example.ledger.model.ApiException;
import com.example.ledger.model.IdempotencyRecord;
import com.example.ledger.model.LedgerEntry;
import com.example.ledger.model.Transfer;
import com.example.ledger.model.TransferResponse;
import com.example.ledger.model.TransferResult;
import com.example.ledger.repository.AccountRepository;
import com.example.ledger.repository.IdempotencyRepository;
import com.example.ledger.repository.TransferRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class TransferService {

    private final IdempotencyRepository idempotencyKeys;
    private final AccountRepository accounts;
    private final TransferRepository transfers;
    private final JsonMapper jsonMapper;

    public TransferService(
            IdempotencyRepository idempotencyKeys,
            AccountRepository accounts,
            TransferRepository transfers,
            JsonMapper jsonMapper) {
        this.idempotencyKeys = idempotencyKeys;
        this.accounts = accounts;
        this.transfers = transfers;
        this.jsonMapper = jsonMapper;
    }

    /**
     * Runs the whole transfer algorithm in one READ COMMITTED transaction.
     * The result is returned only after the transaction commits, because the
     * method returns through Spring's transactional proxy before the controller
     * writes the HTTP response.
     */
    @Transactional
    public TransferResult transfer(String idempotencyKey, long fromAccountId, long toAccountId, long amountPaise) {
        String requestHash = requestHash(fromAccountId, toAccountId, amountPaise);

        // Step 1: claim the key in-flight. A concurrent duplicate blocks here
        // until the first transaction commits or rolls back.
        int inserted = idempotencyKeys.insertIfAbsent(idempotencyKey, requestHash);

        // Step 2: a key already exists.
        if (inserted == 0) {
            IdempotencyRecord existing = idempotencyKeys.findByKey(idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("Idempotency key disappeared: " + idempotencyKey));

            if (!existing.requestHash().equals(requestHash)) {
                return new TransferResult(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        problemBody(HttpStatus.UNPROCESSABLE_ENTITY, "Unprocessable Entity",
                                "Idempotency-Key was already used with a different request"),
                        false);
            }

            if (existing.responseStatus() == null || existing.responseBody() == null) {
                throw new IllegalStateException("Idempotency key has no stored response: " + idempotencyKey);
            }

            return new TransferResult(
                    HttpStatus.valueOf(existing.responseStatus()),
                    existing.responseBody(),
                    true);
        }

        // Step 3: lock both accounts, always in ascending id order so two
        // opposite-direction transfers cannot deadlock each other.
        Optional<Account> fromAccount;
        Optional<Account> toAccount;
        if (fromAccountId < toAccountId) {
            fromAccount = accounts.findByIdForUpdate(fromAccountId);
            toAccount = accounts.findByIdForUpdate(toAccountId);
        } else {
            toAccount = accounts.findByIdForUpdate(toAccountId);
            fromAccount = accounts.findByIdForUpdate(fromAccountId);
        }

        // Step 4a: unknown account is a business rejection, stored under the key.
        if (fromAccount.isEmpty() || toAccount.isEmpty()) {
            long missingId = fromAccount.isEmpty() ? fromAccountId : toAccountId;
            return storeProblem(idempotencyKey, HttpStatus.NOT_FOUND, "Not Found",
                    "Account " + missingId + " not found");
        }

        Account sender = fromAccount.get();

        // Step 4b: insufficient funds is a business rejection, stored under the key.
        if (!sender.allowNegative() && sender.balance() < amountPaise) {
            return storeProblem(idempotencyKey, HttpStatus.UNPROCESSABLE_ENTITY, "Unprocessable Entity",
                    "Insufficient funds in account " + fromAccountId);
        }

        // Step 5: move the money.
        UUID transferId = UUID.randomUUID();
        Transfer transfer = transfers.insertTransfer(transferId, idempotencyKey, fromAccountId, toAccountId, amountPaise);
        LedgerEntry debit = transfers.insertEntry(transferId, fromAccountId, -amountPaise);
        LedgerEntry credit = transfers.insertEntry(transferId, toAccountId, amountPaise);
        transfers.updateBalance(fromAccountId, -amountPaise);
        transfers.updateBalance(toAccountId, amountPaise);

        TransferResponse response = new TransferResponse(
                transfer.id(),
                transfer.idempotencyKey(),
                transfer.fromAccountId(),
                transfer.toAccountId(),
                transfer.amountPaise(),
                transfer.createdAt(),
                List.of(debit, credit));

        // Step 6: store the response before commit so retries can replay it.
        String body = jsonMapper.writeValueAsString(response);
        idempotencyKeys.saveResponse(idempotencyKey, HttpStatus.CREATED.value(), body);
        return new TransferResult(HttpStatus.CREATED, body, false);
    }

    @Transactional(readOnly = true)
    public TransferResponse getTransfer(UUID id) {
        Transfer transfer = transfers.findById(id)
                .orElseThrow(() -> ApiException.notFound("Transfer " + id + " not found"));
        List<LedgerEntry> entries = transfers.findEntriesByTransferId(id);
        return new TransferResponse(
                transfer.id(),
                transfer.idempotencyKey(),
                transfer.fromAccountId(),
                transfer.toAccountId(),
                transfer.amountPaise(),
                transfer.createdAt(),
                entries);
    }

    public static String requestHash(long fromAccountId, long toAccountId, long amountPaise) {
        String canonical = fromAccountId + ":" + toAccountId + ":" + amountPaise;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", ex);
        }
    }

    private TransferResult storeProblem(String key, HttpStatus status, String title, String detail) {
        String body = problemBody(status, title, detail);
        idempotencyKeys.saveResponse(key, status.value(), body);
        return new TransferResult(status, body, false);
    }

    private String problemBody(HttpStatus status, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        return jsonMapper.writeValueAsString(problem);
    }
}
