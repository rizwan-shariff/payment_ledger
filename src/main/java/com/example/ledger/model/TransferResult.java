package com.example.ledger.model;

import org.springframework.http.HttpStatus;

/**
 * The exact HTTP outcome of a transfer request. It is returned from the
 * transactional service only after the transaction has committed.
 */
public record TransferResult(
        HttpStatus status,
        String body,
        boolean replayed) {
}
