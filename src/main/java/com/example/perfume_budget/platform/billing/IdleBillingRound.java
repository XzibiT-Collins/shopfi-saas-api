package com.example.perfume_budget.platform.billing;


import java.time.Instant;

/** A round that does nothing: the BILL-01 placeholder, kept for tests that need a BillingRound without the real jobs (not a bean). */
public class IdleBillingRound implements BillingRound {

    @Override
    public Result runOnce(Instant now) {
        return new Result(now, 0, 0, 0, 0, 0, 0);
    }
}
