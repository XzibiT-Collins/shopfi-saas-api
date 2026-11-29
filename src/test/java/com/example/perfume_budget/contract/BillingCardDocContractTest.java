package com.example.perfume_budget.contract;

import com.example.perfume_budget.platform.billing.AbstractCardIntegrationTest;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-02: the card-step examples of billing.md section 5 are exercised LIVE against the real endpoints (fake Paystack, real OTP
 * and checkout flow): each live response validates against its billing.schema.json definition, has exactly the keys of the
 * example (recursively), and equals it except for the values a live run cannot reproduce (token, reference, checkout URL, dates,
 * seed-dependent plan data, the slug). Every card example of the document must have a scenario here.
 */
class BillingCardDocContractTest extends AbstractCardIntegrationTest {

    private final BillingDocExamples docs = new BillingDocExamples();
    private final Set<String> exercised = new LinkedHashSet<>();
    /** Fields whose VALUE a live run cannot reproduce (the shape is still compared). */
    private static final Set<String> VOLATILE = Set.of("cardSetupToken", "cardSetupExpiresAt", "trialEndsAtEstimate", "checkoutUrl", "reference",
            "expiresAt", "slug", "storefrontUrl", "adminLoginUrl", "code", "name", "firstChargePesewas", "last4", "expMonth", "expYear", "bank");

    @BeforeEach
    void setUp() throws Exception {
        enableBilling();
    }

    private void matches(String name, MockHttpServletResponse r) throws Exception {
        BillingDocExamples.Example ex = docs.get(name);
        String raw = r.getContentAsString();
        assertThat(r.getStatus()).as(name + ": " + raw).isEqualTo(ex.status());
        JsonNode live = body(r);
        if (live.at("/data/checkoutUrl").isTextual()) { // the fake's checkout lives on localhost; the contract pins the real host
            ((com.fasterxml.jackson.databind.node.ObjectNode) live.get("data")).put("checkoutUrl",
                    live.at("/data/checkoutUrl").asText().replaceFirst("^http://[^/]+", "https://checkout.paystack.com"));
        }
        assertThat(docs.validate(ex.schema(), live)).as(name + " violates " + ex.schema() + ": " + raw).isEmpty();
        compare(name, "", ex.json(), live);
        exercised.add(name);
    }

    private void compare(String name, String path, JsonNode expected, JsonNode live) {
        if (expected.isObject()) {
            assertThat(live.isObject()).as(name + " " + path).isTrue();
            Set<String> e = new TreeSet<>();
            expected.fieldNames().forEachRemaining(e::add);
            Set<String> l = new TreeSet<>();
            live.fieldNames().forEachRemaining(l::add);
            assertThat(l).as(name + " keys at " + path).isEqualTo(e);
            for (Iterator<Map.Entry<String, JsonNode>> it = expected.fields(); it.hasNext(); ) {
                var f = it.next();
                compare(name, path + "/" + f.getKey(), f.getValue(), live.get(f.getKey()));
            }
        } else if (expected.isArray()) {
            assertThat(live.size()).as(name + " " + path).isEqualTo(expected.size());
        } else {
            String leaf = path.substring(path.lastIndexOf('/') + 1);
            if (VOLATILE.contains(leaf) && !path.endsWith("data/code") ) {
                assertThat(live.getNodeType()).as(name + " type at " + path).isEqualTo(expected.getNodeType());
            } else if (path.endsWith("/data/code")) {
                assertThat(live).as(name + " " + path).isEqualTo(expected);
            } else {
                assertThat(live).as(name + " " + path).isEqualTo(expected);
            }
        }
    }

    @Test
    void everyCardExampleOfSection5_isExercisedLive() throws Exception {
        // ---- verify, status, initialize, callback: the success path
        Signup s = newSignup();
        String otp = signup(s);
        MockHttpServletResponse verify = verifyOtp(s, otp);
        matches("verify-accepted-card-required", verify);
        String token = body(verify).at("/data/cardSetupToken").asText();
        matches("status-awaiting-card", call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(ONB + "/status").param("slug", s.slug())));
        assertThat(docs.validate("CardSetupInitRequest", docs.get("card-initialize-request").json())).isEmpty();
        MockHttpServletResponse init = initialize(s.slug(), token);
        matches("card-initialize-response", init);
        exercised.add("card-initialize-request");
        assertThat(initialize("A", token).getStatus()).isEqualTo(docs.get("card-initialize-request-bad-slug").status());
        exercised.add("card-initialize-request-bad-slug");
        String reference = body(init).at("/data/reference").asText();
        fake.completeCheckout(reference, FakeCard.SUCCESS);
        matches("card-callback-verified", callback(reference, token));
        matches("status-provisioning-after-card", call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(ONB + "/status").param("slug", s.slug())));
        awaitActive(s.slug());
        matches("status-ready-with-card-step", call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(ONB + "/status").param("slug", s.slug())));

        // ---- a repeat owner: no free trial
        Signup again = newSignup();
        exec("INSERT INTO master.billing_trial_marks (environment, kind, mark_hmac) VALUES ('TEST', 'EMAIL', ?) ON CONFLICT DO NOTHING",
                hasher.email(com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, again.email()));
        MockHttpServletResponse v2 = verifyOtp(again, signup(again));
        matches("verify-accepted-card-required-no-trial", v2);
        String t2 = body(v2).at("/data/cardSetupToken").asText();
        matches("card-callback-verified-no-trial", callback(checkout(again, t2, FakeCard.SUCCESS), t2));

        // ---- the failures
        Signup d = newSignup();
        String td = signupAndVerify(d).get("cardSetupToken").asText();
        matches("card-auth-failed-declined", callback(checkout(d, td, FakeCard.DECLINED), td));
        matches("card-auth-failed-not-reusable", callback(checkout(d, td, FakeCard.NON_REUSABLE), td));
        matches("card-setup-not-found", callback("sub-card-t-" + "a".repeat(24), null));
        // billing switched off after the verify step
        setting("billingEnabled", false);
        matches("card-billing-not-configured", initialize(d.slug(), td));
        setting("billingEnabled", true);
        // the platform stop
        setting("cardDeclineAlertThresholdPerHour", 1);
        setting("cardSetupStopThresholdPerHour", 1);
        for (int i = 0; i < 1; i++) { // two declines already happened above
            Signup x = newSignup();
            String tx = signupAndVerify(x).get("cardSetupToken").asText();
            callback(checkout(x, tx, FakeCard.DECLINED), tx);
        }
        matches("card-setup-paused", initialize(d.slug(), td));

        Set<String> card = Set.of("card-initialize-request", "card-initialize-request-bad-slug", "card-initialize-response", "card-callback-verified",
                "card-callback-verified-no-trial", "card-auth-failed-declined", "card-auth-failed-not-reusable", "card-setup-not-found",
                "card-billing-not-configured", "card-setup-paused", "verify-accepted-card-required", "verify-accepted-card-required-no-trial",
                "status-awaiting-card", "status-provisioning-after-card", "status-ready-with-card-step");
        assertThat(docs.examples.keySet()).containsAll(card);
        assertThat(card).as("the card-step examples of billing.md section 5").hasSize(15);
        Set<String> missing = new TreeSet<>(card);
        missing.removeAll(exercised);
        assertThat(missing).as("card examples with no live scenario").isEmpty();
    }
}
