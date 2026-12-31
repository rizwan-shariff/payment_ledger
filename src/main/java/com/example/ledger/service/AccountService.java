package com.example.ledger.service;

import com.example.ledger.model.Account;
import com.example.ledger.model.AccountEntriesResponse;
import com.example.ledger.model.ApiException;
import com.example.ledger.model.LedgerEntry;
import com.example.ledger.repository.AccountRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accounts;

    public AccountService(AccountRepository accounts) {
        this.accounts = accounts;
    }

    @Transactional
    public Account createAccount(String ownerName) {
        if (ownerName == null || ownerName.isBlank()) {
            throw ApiException.badRequest("ownerName must not be blank");
        }
        return accounts.insert(ownerName.trim());
    }

    @Transactional(readOnly = true)
    public Account getAccount(long id) {
        return accounts.findById(id)
                .orElseThrow(() -> ApiException.notFound("Account " + id + " not found"));
    }

    @Transactional(readOnly = true)
    public AccountEntriesResponse getEntries(long accountId, int page, int size) {
        if (page < 0) {
            throw ApiException.badRequest("page must be >= 0");
        }
        if (size < 1 || size > 100) {
            throw ApiException.badRequest("size must be between 1 and 100");
        }
        getAccount(accountId);

        long offset = (long) page * size;
        List<LedgerEntry> entries = accounts.findEntries(accountId, size, offset);
        long total = accounts.countEntries(accountId);
        return new AccountEntriesResponse(entries, page, size, total);
    }
}
