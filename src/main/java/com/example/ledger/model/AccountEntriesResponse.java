package com.example.ledger.model;

import java.util.List;

public record AccountEntriesResponse(
        List<LedgerEntry> entries,
        int page,
        int size,
        long totalElements) {
}
