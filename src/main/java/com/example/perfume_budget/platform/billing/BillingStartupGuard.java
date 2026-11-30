package com.example.perfume_budget.platform.billing;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * (prod wins: when {@code prod} is active together with dev or test the strict rules apply, QA L1.)
 * Startup refusals of the platform billing (BILL-01 AC5, billing.md 19.1, 21 items 2 and 17). Outside the {@code dev} and
 * {@code test} profiles (an UNSET profile counts as production) the application REFUSES TO START when
 * <ul>
 *   <li>{@code platform.encryption.key} or {@code billing.encryption.key} is the dev default or shorter than 32 chars;</li>
 *   <li>either environment's Paystack base URL is not exactly {@code https://api.paystack.co} (this is what keeps the
 *       fake Paystack, or any look-alike host, away from real keys);</li>
 *   <li>the hosted-checkout prefix is not exactly {@code https://checkout.paystack.com/}.</li>
 * </ul>
 * The message names the property and the rule, never a value (a key must not reach a log).
 */
@Component
public class BillingStartupGuard {

    public static final String DEV_DEFAULT_KEY = "dev-insecure-change-me";
    public static final int MIN_KEY_LENGTH = 32;

    public BillingStartupGuard(Environment env, BillingProperties props) {
        boolean lenient = env.acceptsProfiles(Profiles.of("dev", "test")) && !env.acceptsProfiles(Profiles.of("prod"));
        List<String> problems = problems(lenient, env.getProperty("platform.encryption.key", ""),
                env.getProperty("billing.encryption.key", ""), props);
        if (!lenient) {
            // the HMAC key of the card fingerprint (billing.md 21 item 35): when configured it may not be the dev default
            List<String> extra = new ArrayList<>();
            keyProblem("billing.card-fingerprint.key", env.getProperty("billing.card-fingerprint.key", ""), false, extra);
            problems = new ArrayList<>(problems);
            problems.addAll(extra);
            problems.addAll(callbackProblems(env.getProperty("billing.callback-base-url", ""), env.getProperty("tenant.base-domain", ""),
                    env.getProperty("tenant.platform-domains", "")));
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Refusing to start: " + String.join("; ", problems));
        }
    }

    /**
     * The card-step callback origin (billing.md 5.3): outside dev/test it must be set EXPLICITLY (no fallback to the API base URL),
     * {@code https}, an origin only (no path, query, fragment or user info) and its host must be the platform's own frontend host
     * ({@code tenant.base-domain} or one of {@code tenant.platform-domains}): Paystack sends the buyer, with the checkout reference,
     * to this URL. Pure and unit-tested; the messages never print the value.
     */
    public static List<String> callbackProblems(String raw, String baseDomain, String platformDomains) {
        List<String> out = new ArrayList<>();
        String name = "billing.callback-base-url";
        if (raw == null || raw.isBlank()) {
            out.add(name + " must be set (the platform frontend origin, https)");
            return out;
        }
        java.net.URI u;
        try {
            u = new java.net.URI(raw.trim());
        } catch (java.net.URISyntaxException e) {
            out.add(name + " is not a valid URL");
            return out;
        }
        if (!"https".equals(u.getScheme())) {
            out.add(name + " must use https");
        }
        if (u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null
                || (u.getRawPath() != null && !u.getRawPath().isEmpty() && !u.getRawPath().equals("/"))) {
            out.add(name + " must be an origin only (no path, query, fragment or user info)");
        }
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(java.util.Locale.ROOT);
        List<String> allowed = new ArrayList<>();
        if (baseDomain != null && !baseDomain.isBlank()) {
            allowed.add(baseDomain.trim().toLowerCase(java.util.Locale.ROOT));
        }
        if (platformDomains != null) {
            for (String d : platformDomains.split(",")) {
                if (!d.isBlank()) {
                    allowed.add(d.trim().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        if (host.isEmpty() || !allowed.contains(host)) {
            out.add(name + " host must be the platform frontend host (tenant.base-domain or tenant.platform-domains)");
        }
        return out;
    }

    /** Pure rule set, unit-tested directly. */
    public static List<String> problems(boolean lenientProfile, String platformKey, String billingKey, BillingProperties props) {
        List<String> out = new ArrayList<>();
        if (lenientProfile) {
            return out;
        }
        keyProblem("platform.encryption.key", platformKey, true, out);
        keyProblem("billing.encryption.key", billingKey, false, out);
        for (BillingEnvironment e : BillingEnvironment.values()) {
            if (!BillingProperties.PRODUCTION_PAYSTACK_URL.equals(props.baseUrl(e))) {
                out.add("billing.paystack." + e.pathValue() + "-base-url must be exactly " + BillingProperties.PRODUCTION_PAYSTACK_URL
                        + " outside the dev and test profiles");
            }
        }
        if (!BillingProperties.PRODUCTION_CHECKOUT_PREFIX.equals(props.checkoutUrlPrefix())) {
            out.add("billing.paystack.checkout-url-prefix must be exactly " + BillingProperties.PRODUCTION_CHECKOUT_PREFIX
                    + " outside the dev and test profiles");
        }
        return out;
    }

    private static void keyProblem(String property, String key, boolean required, List<String> out) {
        if (key == null || key.isBlank()) {
            if (required) {
                out.add(property + " must be set");
            }
            return;
        }
        if (DEV_DEFAULT_KEY.equals(key)) {
            out.add(property + " must not be the development default key");
        } else if (key.length() < MIN_KEY_LENGTH) {
            out.add(property + " must be at least " + MIN_KEY_LENGTH + " characters");
        }
    }
}
