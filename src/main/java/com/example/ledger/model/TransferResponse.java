package com.example.ledger.model;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record TransferResponse(
        UUID id,
        String idempotencyKey,
        long fromAccountId,
        long toAccountId,
        long amountPaise,
        OffsetDateTime createdAt,
        List<LedgerEntry> entries) {
}
