package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.console.AdminActions.Action;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** BILL-06 AC2 / AC7: the request bodies of the console writes are validated field by field (the schema shapes, one field map). */
class AdminRequestsTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Instant NOW = Instant.parse("2027-01-15T10:00:00Z");

    static JsonNode j(String s) {
        try {
            return JSON.readTree(s);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, String> fields(Runnable r) {
        try {
            r.run();
        } catch (PlanValidationException e) {
            return e.fields();
        }
        throw new AssertionError("no validation error");
    }

    @Test
    void everyActionShapeOfTheContractIsAccepted() throws Exception {
        assertThat(AdminRequests.action(j("{\"action\":\"ACTIVATE\",\"reason\":\"Paid by bank transfer\",\"expectedVersion\":9,\"until\":\"2027-03-11T09:30:00Z\"}"), NOW)
                .until()).isEqualTo(Instant.parse("2027-03-11T09:30:00Z"));
        for (String a : new String[]{"RESTRICT", "RESTORE", "CANCEL_NOW", "CANCEL_AT_PERIOD_END", "REACTIVATE", "RETRY_PAYMENT_NOW", "CLEAR_PENDING_CHANGE"}) {
            assertThat(AdminRequests.action(j("{\"action\":\"" + a + "\",\"reason\":\"Because we agreed\",\"expectedVersion\":0}"), NOW).action())
                    .isEqualTo(Action.valueOf(a));
        }
        AdminRequests.ActionRequest change = AdminRequests.action(j("{\"action\":\"CHANGE_PLAN\",\"reason\":\"Upgrade by phone\",\"expectedVersion\":9,"
                + "\"planId\":3,\"interval\":\"MONTHLY\",\"charge\":true}"), NOW);
        assertThat(change.charge()).isTrue();
        assertThat(change.needsIdempotencyKey()).isTrue();
        assertThat(AdminRequests.action(j("{\"action\":\"CHANGE_PLAN\",\"reason\":\"Upgrade by phone\",\"expectedVersion\":9,\"planId\":3}"), NOW)
                .needsIdempotencyKey()).as("a change without a charge moves no money").isFalse();
        assertThat(AdminRequests.action(j("{\"action\":\"EXTEND_TRIAL\",\"reason\":\"Onboarding delayed\",\"expectedVersion\":2,\"trialEndsAt\":\"2027-02-01T10:00:00Z\"}"), NOW)
                .trialEndsAt()).isEqualTo(Instant.parse("2027-02-01T10:00:00Z"));
    }

    @Test
    void reasonAndVersionAreAlwaysRequired_theUnknownActionIsRefused_everyViolationIsInOneMap() throws Exception {
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"RESTRICT\",\"expectedVersion\":9}"), NOW))).containsKey("reason");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"RESTRICT\",\"reason\":\"no\",\"expectedVersion\":9}"), NOW))).containsKey("reason");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"RESTRICT\",\"reason\":\"" + "x".repeat(501) + "\",\"expectedVersion\":9}"), NOW))).containsKey("reason");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"RESTRICT\",\"reason\":\"valid reason\"}"), NOW))).containsKey("expectedVersion");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"RESTRICT\",\"reason\":\"valid reason\",\"expectedVersion\":-1}"), NOW))).containsKey("expectedVersion");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"RESTRICT\",\"reason\":\"valid reason\",\"expectedVersion\":\"9\"}"), NOW))).containsKey("expectedVersion");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"DELETE_EVERYTHING\",\"reason\":\"valid reason\",\"expectedVersion\":9}"), NOW))).containsKey("action");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"GRANT_COMPLIMENTARY\",\"reason\":\"valid reason\",\"expectedVersion\":9}"), NOW)))
                .as("an action with its own route is not accepted here").containsKey("action");
        assertThat(fields(() -> AdminRequests.action(j("{\"reason\":\"valid reason\",\"expectedVersion\":9}"), NOW))).containsKey("action");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"RESTRICT\",\"reason\":\"x\",\"expectedVersion\":\"a\"}"), NOW))).containsKeys("reason", "expectedVersion");
    }

    @Test
    void aFieldOfAnotherActionIsAnUnknownField() throws Exception {
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"RESTRICT\",\"reason\":\"valid reason\",\"expectedVersion\":9,\"planId\":3}"), NOW)))
                .containsKey("planId");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"CANCEL_NOW\",\"reason\":\"valid reason\",\"expectedVersion\":9,\"charge\":true}"), NOW)))
                .containsKey("charge");
    }

    @Test
    void datesMustBeUtcFutureAndBounded() throws Exception {
        String base = "{\"action\":\"EXTEND_TRIAL\",\"reason\":\"valid reason\",\"expectedVersion\":2,\"trialEndsAt\":";
        assertThat(fields(() -> AdminRequests.action(j(base + "\"2027-01-15T10:00:00Z\"}"), NOW))).as("not after now").containsKey("trialEndsAt");
        assertThat(fields(() -> AdminRequests.action(j(base + "\"2028-01-16T10:00:01Z\"}"), NOW))).as("more than 365 days").containsKey("trialEndsAt");
        assertThat(fields(() -> AdminRequests.action(j(base + "\"2027-02-01T10:00:00+00:00\"}"), NOW))).containsKey("trialEndsAt");
        assertThat(fields(() -> AdminRequests.action(j(base + "\"tomorrow\"}"), NOW))).containsKey("trialEndsAt");
        assertThat(fields(() -> AdminRequests.action(j(base + "null}"), NOW))).containsKey("trialEndsAt");
        assertThat(fields(() -> AdminRequests.action(j("{\"action\":\"ACTIVATE\",\"reason\":\"valid reason\",\"expectedVersion\":2,\"until\":\"2033-01-15T10:00:00Z\"}"), NOW)))
                .as("more than 5 years").containsKey("until");
    }

    @Test
    void changePlan_needsAPositiveIntegerPlan_aKnownInterval_andBooleans() throws Exception {
        String b = "{\"action\":\"CHANGE_PLAN\",\"reason\":\"valid reason\",\"expectedVersion\":2,";
        assertThat(fields(() -> AdminRequests.action(j(b + "\"planId\":0}"), NOW))).containsKey("planId");
        assertThat(fields(() -> AdminRequests.action(j(b + "\"planId\":1.5}"), NOW))).containsKey("planId");
        assertThat(fields(() -> AdminRequests.action(j(b + "\"x\":1}"), NOW))).containsKeys("planId", "x");
        assertThat(fields(() -> AdminRequests.action(j(b + "\"planId\":3,\"interval\":\"WEEKLY\"}"), NOW))).containsKey("interval");
        assertThat(fields(() -> AdminRequests.action(j(b + "\"planId\":3,\"charge\":\"yes\"}"), NOW))).containsKey("charge");
        assertThat(fields(() -> AdminRequests.action(j(b + "\"planId\":3,\"allowInactive\":1}"), NOW))).containsKey("allowInactive");
    }

    @Test
    void grant_requiresUntilToBePresent_nullMeansOpenEnded() throws Exception {
        assertThat(AdminRequests.grant(j("{\"planId\":3,\"until\":null,\"reason\":\"Strategic partner\",\"expectedVersion\":9}"), NOW).until()).isNull();
        assertThat(AdminRequests.grant(j("{\"planId\":3,\"until\":\"2027-06-30T23:59:59Z\",\"reason\":\"Launch partner\",\"expectedVersion\":9,\"allowInactive\":true}"), NOW)
                .allowInactive()).isTrue();
        assertThat(fields(() -> AdminRequests.grant(j("{\"planId\":3,\"reason\":\"Launch partner\",\"expectedVersion\":9}"), NOW))).containsKey("until");
        assertThat(fields(() -> AdminRequests.grant(j("{\"until\":null,\"reason\":\"Launch partner\",\"expectedVersion\":9}"), NOW))).containsKey("planId");
        assertThat(fields(() -> AdminRequests.grant(j("{\"planId\":3,\"until\":\"2026-01-01T00:00:00Z\",\"reason\":\"Launch partner\",\"expectedVersion\":9}"), NOW)))
                .as("a past end").containsKey("until");
        assertThat(fields(() -> AdminRequests.grant(j("{\"planId\":3,\"until\":null,\"reason\":\"Launch partner\",\"expectedVersion\":9,\"extra\":1}"), NOW)))
                .containsKey("extra");
    }

    @Test
    void end_andRelease_needOnlyAReason() throws Exception {
        assertThat(AdminRequests.end(j("{\"reason\":\"Partnership ended early\",\"expectedVersion\":10}")).expectedVersion()).isEqualTo(10);
        assertThat(fields(() -> AdminRequests.end(j("{\"reason\":\"Partnership ended early\"}")))).containsKey("expectedVersion");
        assertThat(AdminRequests.reasonOnly(j("{\"reason\":\"Checked at Paystack, never settled\"}")).reason()).isEqualTo("Checked at Paystack, never settled");
        assertThat(fields(() -> AdminRequests.reasonOnly(j("{\"reason\":\"valid reason\",\"force\":true}")))).containsKey("force");
        assertThatThrownBy(() -> AdminRequests.reasonOnly(j("{}"))).isInstanceOf(PlanValidationException.class);
    }

    @Test
    void refund_amountIsAWholePositiveNumber_confirmationIsValidatedSeparately() throws Exception {
        AdminRequests.RefundRequest r = AdminRequests.refund(j("{\"amountPesewas\":5000,\"reason\":\"Goodwill refund\",\"cancelSubscription\":true,\"confirmAmountPesewas\":5000}"));
        assertThat(r.amountPesewas()).isEqualTo(5000);
        assertThat(r.cancelSubscription()).isTrue();
        assertThat(r.confirmAmountPesewas()).isEqualTo(5000L);
        assertThat(fields(() -> AdminRequests.refund(j("{\"amountPesewas\":0,\"reason\":\"Goodwill refund\"}")))).containsKey("amountPesewas");
        assertThat(fields(() -> AdminRequests.refund(j("{\"amountPesewas\":10.5,\"reason\":\"Goodwill refund\"}")))).containsKey("amountPesewas");
        assertThat(fields(() -> AdminRequests.refund(j("{\"amountPesewas\":\"100\",\"reason\":\"Goodwill refund\"}")))).containsKey("amountPesewas");
        assertThat(fields(() -> AdminRequests.refund(j("{\"amountPesewas\":100}")))).containsKey("reason");
        assertThat(fields(() -> AdminRequests.refund(j("{\"reason\":\"Goodwill refund\"}")))).containsKey("amountPesewas");
        assertThat(fields(() -> AdminRequests.refund(j("{\"amountPesewas\":100,\"reason\":\"Goodwill refund\",\"cancelSubscription\":\"x\"}")))).containsKey("cancelSubscription");
        assertThat(fields(() -> AdminRequests.refund(j("{\"amountPesewas\":100,\"reason\":\"Goodwill refund\",\"confirmAmountPesewas\":0}")))).containsKey("confirmAmountPesewas");
    }

    @Test
    void theIdempotencyHashIgnoresKeyOrder_butNotValues() throws Exception {
        assertThat(AdminIdempotency.hash("e", j("{\"a\":1,\"b\":{\"x\":2,\"y\":[1,2]}}"))).isEqualTo(AdminIdempotency.hash("e", j("{\"b\":{\"y\":[1,2],\"x\":2},\"a\":1}")));
        assertThat(AdminIdempotency.hash("e", j("{\"a\":1}"))).isNotEqualTo(AdminIdempotency.hash("e", j("{\"a\":2}")));
        assertThat(AdminIdempotency.hash("e", j("{\"a\":1}"))).isNotEqualTo(AdminIdempotency.hash("f", j("{\"a\":1}")));
        assertThat(AdminIdempotency.hash("e", j("{\"a\":[1,2]}"))).isNotEqualTo(AdminIdempotency.hash("e", j("{\"a\":[2,1]}")));
    }
}
