package com.example.ledger.model;

public record IdempotencyRecord(
        String key,
        String requestHash,
        Integer responseStatus,
        String responseBody) {
}
