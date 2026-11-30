package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.BillingEnvironment;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The deterministic reference format of billing.md section 1: {@code sub-<t|l>-<tenantId>-<kind>-<n>-<attempt>} and the card
 * hold {@code sub-card-<t|l>-<24 alphanumerics>}. A reference without the {@code sub-} prefix belongs to something else on
 * the same Paystack account.
 */
public final class BillingReferences {

    public static final String PREFIX = "sub-";
    private static final Pattern CHARGE = Pattern.compile("^sub-([tl])-(\\d{1,18})-(tc|rn|up|sb|mn)-(\\d{1,9})-(\\d{1,4})$");
    private static final Pattern CARD = Pattern.compile("^sub-card-([tl])-[a-z0-9]{24}$");

    private BillingReferences() {
    }

    public record Parsed(BillingEnvironment environment, Long tenantId, String kind) {
    }

    public static boolean hasBillingPrefix(String reference) {
        return reference != null && reference.startsWith(PREFIX);
    }

    public static char letter(BillingEnvironment env) {
        return env == BillingEnvironment.TEST ? 't' : 'l';
    }

    /** Empty for a reference that does not follow the billing format (even if it starts with {@code sub-}). */
    public static Optional<Parsed> parse(String reference) {
        if (reference == null) {
            return Optional.empty();
        }
        Matcher m = CHARGE.matcher(reference);
        if (m.matches()) {
            return Optional.of(new Parsed(env(m.group(1)), Long.parseLong(m.group(2)), m.group(3)));
        }
        m = CARD.matcher(reference);
        if (m.matches()) {
            return Optional.of(new Parsed(env(m.group(1)), null, "card"));
        }
        return Optional.empty();
    }

    /** The period index {@code n} of a {@code tc} / {@code rn} reference; empty for any other kind or format. */
    public static java.util.OptionalInt parseIndex(String reference) {
        if (reference == null) {
            return java.util.OptionalInt.empty();
        }
        Matcher m = CHARGE.matcher(reference);
        if (m.matches() && (m.group(3).equals("tc") || m.group(3).equals("rn"))) {
            return java.util.OptionalInt.of(Integer.parseInt(m.group(4)));
        }
        return java.util.OptionalInt.empty();
    }

    /** {@code sub-<t|l>-<tenantId>-<kind>-<n>-<attempt>} */
    public static String charge(BillingEnvironment env, long tenantId, String kind, int n, int attempt) {
        return PREFIX + letter(env) + "-" + tenantId + "-" + kind + "-" + n + "-" + attempt;
    }

    /** True when the reference has the billing format AND its environment letter is the one of {@code env}. */
    public static boolean matchesEnvironment(String reference, BillingEnvironment env) {
        return parse(reference).map(p -> p.environment() == env).orElse(false);
    }

    private static BillingEnvironment env(String letter) {
        return letter.equals("t") ? BillingEnvironment.TEST : BillingEnvironment.LIVE;
    }
}
