package com.example.ledger.model;

import java.time.OffsetDateTime;

public record Account(
        Long id,
        String ownerName,
        long balance,
        boolean allowNegative,
        OffsetDateTime createdAt) {
}
