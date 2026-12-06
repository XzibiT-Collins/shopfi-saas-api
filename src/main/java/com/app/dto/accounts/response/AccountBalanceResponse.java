package com.app.dto.accounts.response;

import com.app.enums.AccountCategory;
import com.app.enums.AccountType;

import java.math.BigDecimal;

public record AccountBalanceResponse(
        String accountCode,
        String accountName,
        AccountType accountType,
        AccountCategory accountCategory,
        BigDecimal balance
) {}
