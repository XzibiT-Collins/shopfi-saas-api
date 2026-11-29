package com.example.perfume_budget.platform.billing.paystack;

/** Test access to the package-private circuit reset of the (singleton) client shared by cached test contexts. */
public final class CircuitTestAccess {

    private CircuitTestAccess() {
    }

    public static void reset(PaystackPlatformClient client) {
        client.resetCircuitsForTests();
    }
}
