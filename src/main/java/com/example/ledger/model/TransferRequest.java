package com.example.ledger.model;

public record TransferRequest(
        Long fromAccountId,
        Long toAccountId,
        Long amountPaise) {
}
