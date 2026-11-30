package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.example.perfume_budget.platform.billing.recon.ReconciliationService;
import com.example.perfume_budget.support.TestPlans;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * BILL-04 AC6 / billing.md 8.4: property-style, 200 randomized interleavings (seeded, reproducible) of the scheduled round, the clock,
 * a member "retry now", the late webhook of a charge that was in flight, reconciliation and scripted Paystack behaviour (declines,
 * timeouts, 5xx, delayed answers). After EVERY step: at most one SUCCESS per (subscription, period), the money actually charged at
 * the fake never exceeds the period price, no reference was ever charged twice, at most one payment is in flight.
 */
class NoDoubleChargeInterleavingTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    static final long PRICE = 39900;
    static final int ITERATIONS = 200;
    static final int STEPS = 7;

    @Autowired ReconciliationService recon;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billinterl");
    }

    private void resetIteration() {
        clearLedger();
        fake.reset();
        fake.acceptSecret(TEST_SK);
        fake.hangMillis(1200);
        memberThrottle.reset();
        billingClock.moveTo(now);
        storeCard(tenantId, FakeCard.SUCCESS);
        exec("UPDATE master.tenants SET owner_email = ? WHERE id = ?", tenant.adminEmail(), tenantId);
        putActive(GROWTH, "MONTHLY", PRICE, Instant.parse("2027-02-15T09:00:00Z"));
    }

    private static final FakeOutcome[] SCRIPTABLE = {FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.TIMEOUT, FakeOutcome.SERVER_ERROR,
            FakeOutcome.DELAYED, FakeOutcome.SUCCESS, FakeOutcome.INSUFFICIENT_FUNDS};

    @Test
    void twoHundredRandomInterleavings_neverDoubleChargeAPeriod() throws Exception {
        List<String> problems = new ArrayList<>();
        int sendsSeen = 0;
        int settled = 0;
        for (int it = 0; it < ITERATIONS; it++) {
            resetIteration();
            fake.delayedSeconds(2 * 86400);
            Random rnd = new Random(1000L + it);
            Instant clockNow = now;
            StringBuilder trace = new StringBuilder("seed " + (1000 + it) + ":");
            for (int step = 0; step < STEPS; step++) {
                int op = rnd.nextInt(7);
                trace.append(' ').append(op);
                switch (op) {
                    case 0 -> round.runOnce(clockNow);
                    case 1 -> {
                        clockNow = clockNow.plus(Duration.ofHours(1 + rnd.nextInt(60)));
                        billingClock.moveTo(clockNow);
                        round.runOnce(clockNow);
                    }
                    case 2 -> {
                        memberThrottle.reset();
                        adminPost("/retry-payment", null);
                    }
                    case 3 -> lateWebhookOfAnInFlightCharge();
                    case 4 -> recon.execute(recon.start(BillingEnvironment.TEST, false, "MANUAL"));
                    case 5 -> fake.script("sub-t-" + tenantId + "-rn", SCRIPTABLE[rnd.nextInt(SCRIPTABLE.length)]);
                    default -> {
                        clockNow = clockNow.plus(Duration.ofMinutes(5 + rnd.nextInt(90)));
                        billingClock.moveTo(clockNow);
                        recon.execute(recon.start(BillingEnvironment.TEST, false, "MANUAL"));
                    }
                }
                String bad = invariants();
                if (bad != null) {
                    problems.add(trace + " -> " + bad);
                    break;
                }
            }
            sendsSeen += fake.totalChargesCreated();
            settled += (int) scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND status = 'SUCCESS'", tenantId);
        }
        assertThat(problems).as("interleavings that charged a period twice or broke the one-in-flight rule").isEmpty();
        assertThat(sendsSeen).as("the interleavings really charged").isGreaterThan(ITERATIONS / 2);
        assertThat(settled).as("and really settled payments").isGreaterThan(ITERATIONS / 4);
    }

    /** Paystack completes a charge that was in flight (a delayed answer): the verified success arrives by webhook. */
    private void lateWebhookOfAnInFlightCharge() {
        List<Map<String, Object>> rows = jdbcRows("SELECT reference, amount_pesewas FROM master.billing_payments WHERE tenant_id = ? AND status IN ('INITIATED','PENDING') "
                + "AND NOT flagged ORDER BY id LIMIT 1");
        if (rows.isEmpty()) {
            return;
        }
        String ref = String.valueOf(rows.get(0).get("reference"));
        long amount = ((Number) rows.get(0).get("amount_pesewas")).longValue();
        if (fake.chargesCreated(ref) == 0) {
            return; // Paystack never received it: nothing can complete
        }
        try {
            fake.seedTransaction(ref, amount, ownerEmail(), "success");
            signedHook(chargeBody("charge.success", 900000 + Math.abs(ref.hashCode() % 90000), ref, amount, "success"));
            drainWorker();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<Map<String, Object>> jdbcRows(String sql) {
        return rows(sql, tenantId);
    }

    private static List<Map<String, Object>> rows(String sql, Object... args) {
        try (java.sql.Connection c = com.example.perfume_budget.support.PostgresTestDatabase.connect(); java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> out = new ArrayList<>();
                int cols = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) {
                        m.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                    }
                    out.add(m);
                }
                return out;
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return null when every invariant holds, else what broke */
    private String invariants() {
        // 1. at most one SUCCESS per (subscription, period)
        for (Map<String, Object> r : rows("SELECT period_start::text AS p, count(*) AS n, sum(amount_pesewas) AS total FROM master.billing_payments "
                + "WHERE tenant_id = ? AND status = 'SUCCESS' AND purpose IN ('TRIAL_CONVERSION','RENEWAL','RETRY') GROUP BY period_start", tenantId)) {
            if (((Number) r.get("n")).longValue() > 1 || ((Number) r.get("total")).longValue() > PRICE) {
                return "period " + r.get("p") + " has " + r.get("n") + " SUCCESS rows totalling " + r.get("total");
            }
        }
        // 2. no reference was ever charged twice at Paystack
        for (Map<String, Object> r : rows("SELECT reference FROM master.billing_payments WHERE tenant_id = ?", tenantId)) {
            String ref = String.valueOf(r.get("reference"));
            if (fake.chargesCreated(ref) > 1) {
                return "reference " + ref + " was charged " + fake.chargesCreated(ref) + " times";
            }
        }
        // 3. the money the fake really took per period never exceeds the price: charges created for DISTINCT references of one period
        Map<String, Long> takenByPeriod = new java.util.HashMap<>();
        for (Map<String, Object> r : rows("SELECT reference, period_start::text AS p, amount_pesewas FROM master.billing_payments WHERE tenant_id = ? "
                + "AND purpose IN ('TRIAL_CONVERSION','RENEWAL','RETRY')", tenantId)) {
            String ref = String.valueOf(r.get("reference"));
            if (fake.tookMoney(ref)) {
                takenByPeriod.merge(String.valueOf(r.get("p")), ((Number) r.get("amount_pesewas")).longValue(), Long::sum);
            }
        }
        for (var e : takenByPeriod.entrySet()) {
            if (e.getValue() > PRICE) {
                return "Paystack took " + e.getValue() + " for period " + e.getKey();
            }
        }
        // 4. at most one payment in flight (the partial unique index; a violation would have thrown)
        if (scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND status IN ('INITIATED','PENDING') AND purpose <> 'CARD_VERIFY'", tenantId) > 1) {
            return "two payments in flight";
        }
        return null;
    }
}
