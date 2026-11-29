package com.example.perfume_budget.platform.billing.card;

/**
 * The card setup token as a request-handler argument. Spring logs every handler argument at TRACE; this wrapper prints nothing of
 * the token (billing.md 21 items 22 and 28). Built by Spring from the header string (single-String constructor).
 */
public final class SetupToken {

    private final String value;

    public SetupToken(String value) {
        this.value = value;
    }

    /** The raw token, for the lookup only. */
    public String value() {
        return value;
    }

    @Override
    public String toString() {
        return "SetupToken[**redacted**]";
    }
}
