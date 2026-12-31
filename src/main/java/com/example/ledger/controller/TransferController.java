package com.example.ledger.controller;

import com.example.ledger.model.ApiException;
import com.example.ledger.model.TransferRequest;
import com.example.ledger.model.TransferResponse;
import com.example.ledger.model.TransferResult;
import com.example.ledger.service.TransferService;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/transfers")
public class TransferController {

    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping
    public ResponseEntity<String> createTransfer(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody TransferRequest request) {

        // All request validation happens before the transaction and is never stored.
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required and must not be blank");
        }
        if (request == null || request.fromAccountId() == null || request.toAccountId() == null
                || request.amountPaise() == null) {
            throw ApiException.badRequest("fromAccountId, toAccountId and amountPaise are required integers");
        }
        if (request.fromAccountId().longValue() == request.toAccountId().longValue()) {
            throw ApiException.badRequest("fromAccountId and toAccountId must be different accounts");
        }
        if (request.amountPaise() <= 0) {
            throw ApiException.badRequest("amountPaise must be greater than zero");
        }

        TransferResult result = transferService.transfer(
                idempotencyKey,
                request.fromAccountId(),
                request.toAccountId(),
                request.amountPaise());

        ResponseEntity.BodyBuilder response = ResponseEntity.status(result.status())
                .contentType(result.status().is2xxSuccessful()
                        ? MediaType.APPLICATION_JSON
                        : MediaType.APPLICATION_PROBLEM_JSON);
        if (result.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(result.body());
    }

    @GetMapping("/{id}")
    public TransferResponse getTransfer(@PathVariable UUID id) {
        return transferService.getTransfer(id);
    }
}
