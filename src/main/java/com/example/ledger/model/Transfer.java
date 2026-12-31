package com.example.ledger.model;

import java.time.OffsetDateTime;
import java.util.UUID;

public record Transfer(
        UUID id,
        String idempotencyKey,
        long fromAccountId,
        long toAccountId,
        long amountPaise,
        OffsetDateTime createdAt) {
}
