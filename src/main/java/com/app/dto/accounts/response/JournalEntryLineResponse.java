package com.app.dto.accounts.response;

import com.app.enums.EntryType;

import java.math.BigDecimal;

public record JournalEntryLineResponse(
        String accountCode,
        String accountName,
        EntryType entryType,
        BigDecimal amount,
        String description
) {}
