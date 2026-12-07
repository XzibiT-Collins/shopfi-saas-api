package com.app.dto.accounts.request;

import com.app.enums.AccountCategory;
import com.app.enums.EntryType;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

public record JournalEntryLineRequest(
        @NotNull AccountCategory accountCategory,
        @NotNull EntryType entryType,
        @NotNull BigDecimal amount,
        String description
) {}