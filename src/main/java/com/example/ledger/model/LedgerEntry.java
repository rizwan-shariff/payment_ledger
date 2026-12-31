package com.example.ledger.model;

import java.time.OffsetDateTime;
import java.util.UUID;

public record LedgerEntry(
        Long id,
        UUID transferId,
        Long accountId,
        long amount,
        OffsetDateTime createdAt) {
}
