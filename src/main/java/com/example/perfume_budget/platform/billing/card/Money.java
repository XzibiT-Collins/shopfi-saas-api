package com.example.perfume_budget.platform.billing.card;

import java.math.BigDecimal;

/** Pesewas to the plain decimal the e-mail templates show ("149.00"); integers in, no floating point. */
public final class Money {

    private Money() {
    }

    public static String decimal(long pesewas) {
        return BigDecimal.valueOf(pesewas, 2).toPlainString();
    }
}
