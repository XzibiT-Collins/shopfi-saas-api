package com.app.platform.billing.state;

import com.app.entitlement.AccessState;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * billing.md 3.2: EVERY (state, event) pair over every legal starting state (the invariants of 3.1 filter the 1200 raw
 * combinations), against an oracle whose source-lifecycle sets and target lifecycles are PARSED from the contract table (the
 * rest of the oracle, the qualifiers of the table cells and the QA corrections, is written out here). A legal pair must give the
 * documented target, keep every invariant and write nothing else; an illegal pair must throw and change nothing.
 */
class SubscriptionTransitionsExhaustiveTest {

    private static final Instant NOW = Instant.parse("2027-01-10T00:00:00Z");
    private static final Instant P1 = Instant.parse("2027-02-01T00:00:00Z");
    private static final Instant P2 = Instant.parse("2027-03-01T00:00:00Z");
    private static final Instant NEXT = Instant.parse("2027-03-02T00:00:00Z");
    private static final Instant TRIAL = Instant.parse("2027-02-15T00:00:00Z");
    private static final Instant UNTIL = Instant.parse("2027-06-01T00:00:00Z");
    private static final Pattern ROW = Pattern.compile("^\\| (E\\d+) \\| `([A-Z_]+)`( / `([A-Z_]+)`)?[^|]*\\|(.*)$");
    private static final Set<LifecycleStatus> LIVE = EnumSet.of(LifecycleStatus.TRIALING, LifecycleStatus.ACTIVE, LifecycleStatus.PAST_DUE);

    /** event id and name to the cells: from lifecycle set, to lifecycle text. Parsed from the contract. */
    private record DocRow(String id, Set<LifecycleStatus> from, String toCell) {
    }

    private static Map<BillingEventType, DocRow> docTable() throws Exception {
        Map<BillingEventType, DocRow> out = new EnumMap<>(BillingEventType.class);
        for (String line : Files.readAllLines(Path.of("docs/api/billing.md"))) {
            Matcher m = ROW.matcher(line);
            if (!m.matches()) {
                continue;
            }
            String[] cells = line.split("\\|");
            // cells: "", E#, event, raised by, from, to, payment, access, ""
            Set<LifecycleStatus> from = EnumSet.noneOf(LifecycleStatus.class);
            Matcher t = Pattern.compile("`([A-Z_]+)`").matcher(cells[4].replaceAll("never `complimentary`.*", ""));
            while (t.find()) {
                try {
                    from.add(LifecycleStatus.valueOf(t.group(1)));
                } catch (IllegalArgumentException ignored) {
                    // MANUAL, TRIALING (MANUAL) etc. are qualifiers, handled below
                }
            }
            for (BillingEventType type : BillingEventType.values()) {
                if (type.tableId().equals(m.group(1)) && (type.name().equals(m.group(2)) || type.name().equals(m.group(4))
                        || (m.group(1).equals("E15") && (type == BillingEventType.ACCESS_RESTRICTED_MANUAL || type == BillingEventType.ACCESS_RESTORED_MANUAL)))) {
                    out.put(type, new DocRow(m.group(1), from, cells[5]));
                }
            }
        }
        return out;
    }

    private static List<SubState> allLegalStates() {
        List<SubState> out = new ArrayList<>();
        for (LifecycleStatus l : LifecycleStatus.values()) {
            for (PaymentStatus p : PaymentStatus.values()) {
                for (AccessState a : AccessState.values()) {
                    for (BillingMode m : BillingMode.values()) {
                        for (boolean cancel : new boolean[]{false, true}) {
                            for (boolean comp : new boolean[]{false, true}) {
                                for (boolean restriction : new boolean[]{false, true}) {
                                    SubState s = SubState.of(l, p, a, m, cancel, comp, restriction);
                                    if (StateInvariants.valid(s)) {
                                        out.add(s);
                                        out.add(s.withPending(5L, BillingInterval.ANNUAL, P1));
                                        if (l == LifecycleStatus.PAST_DUE) {
                                            out.add(s.withDates(null, null, null, NOW.plusSeconds(3600), null));
                                            out.add(s.withDates(null, null, null, NOW.minusSeconds(3600), null));
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    private static List<BillingEvent> variants(BillingEventType t) {
        List<BillingEvent> out = new ArrayList<>();
        BillingEvent base = BillingEvent.of(t, NOW);
        for (boolean retry : new boolean[]{false, true}) {
            for (boolean grace : new boolean[]{false, true}) {
                for (boolean card : new boolean[]{false, true}) {
                    for (boolean admin : new boolean[]{false, true}) {
                        BillingEvent plain = base.withRetryScheduled(retry).withGraceEnabled(grace).withHasCard(card).withViaAdmin(admin);
                        out.add(plain.withGraceEndsAt(NOW.plusSeconds(86400)));
                        // the same event carrying every date input: the contract says which of them each transition adopts
                        out.add(plain.withGraceEndsAt(NOW.plusSeconds(86400)).withPeriod(P1, P2).withNextBillingAt(NEXT).withTrialEndsAt(TRIAL)
                                .withComplimentaryUntil(UNTIL));
                        // ... and a plan change input: only E14 may act on it
                        out.add(plain.withPlan(99L, BillingInterval.ANNUAL).withLockedPrice(5000L).withPeriod(P1, P2).withNextBillingAt(NEXT));
                    }
                }
            }
        }
        return out;
    }

    /** The legality oracle: lifecycle sets from the contract table plus the written-out qualifiers. */
    private static boolean legal(BillingEventType t, SubState s, Map<BillingEventType, DocRow> doc, BillingEvent e) {
        if (s.complimentary() && t != BillingEventType.COMPLIMENTARY_GRANTED && t != BillingEventType.COMPLIMENTARY_ENDED
                && t != BillingEventType.CARD_ATTACHED) {
            return false; // complimentary accepts only E16, E17, E19 (QA N1)
        }
        LifecycleStatus l = s.lifecycle();
        switch (t) {
            case TRIAL_STARTED, AWAITING_PAYMENT_STARTED:
                return false; // only from "none" (E1, E21)
            case FIRST_PAYMENT_STARTED: // PLAN-07a E22: the member's first charge, never two in flight; PLAN-08c: never a MANUAL store
                return l == LifecycleStatus.AWAITING_PAYMENT && s.payment() != PaymentStatus.PENDING && s.mode() == BillingMode.PAYSTACK;
            case FIRST_PAYMENT_FAILED: // E23: only the outcome of the charge in flight
                return l == LifecycleStatus.AWAITING_PAYMENT && s.payment() == PaymentStatus.PENDING;
            case FIRST_PAYMENT_SUCCEEDED: // E24: a verified first payment (also a late success after E23)
                return doc.get(t).from().contains(l);
            case TRIAL_CHARGE_SUCCEEDED, RENEWAL_SUCCEEDED, CHARGE_STARTED, CHARGE_FAILED, PAYMENT_SETTLED, CANCEL_REQUESTED,
                 CANCEL_EFFECTIVE, ACCESS_RESTRICTED_MANUAL, ACCESS_RESTORED_MANUAL, TRIAL_EXTENDED:
                return doc.get(t).from().contains(l);
            case GRACE_EXPIRED:
                return doc.get(t).from().contains(l) && s.access() == AccessState.GRACE;
            case RETRY_FAILED: // BILL-04: also the failed attempt a member started after the grace ended (access stays as it is)
                return doc.get(t).from().contains(l);
            case CANCEL_REVERSED: // "as E9 with the flag set"
                return doc.get(BillingEventType.CANCEL_REQUESTED).from().contains(l) && s.cancelAtPeriodEnd();
            case TERM_ENDED:
                return doc.get(t).from().contains(l) && s.mode() == BillingMode.MANUAL;
            case RESUBSCRIBED:
                return l.ended() || (l == LifecycleStatus.ACTIVE && s.mode() == BillingMode.MANUAL);
            case PLAN_CHANGED:
                return l == LifecycleStatus.TRIALING || l == LifecycleStatus.ACTIVE || (l == LifecycleStatus.PAST_DUE && e.viaAdmin());
            case COMPLIMENTARY_GRANTED:
                return true; // any live or ended state, flag set or not
            case COMPLIMENTARY_ENDED:
                return l == LifecycleStatus.ACTIVE && s.complimentary();
            case CARD_ATTACHED:
                if (l == LifecycleStatus.AWAITING_PAYMENT) { // PLAN-08g: only the first payment of a MANUAL row with a price, in an environment
                    return s.mode() == BillingMode.MANUAL && s.payment() == PaymentStatus.NONE && e.environment() != null
                            && s.lockedPricePesewas() != null && s.lockedPricePesewas() > 0;
                }
                return doc.get(t).from().contains(l) && s.mode() == BillingMode.MANUAL;
            case TRIAL_NO_CARD_REACHED:
                return l == LifecycleStatus.TRIALING && s.mode() == BillingMode.MANUAL;
            case BRIDGE_ACTIVATED, BRIDGE_CANCELED:
                return s.mode() == BillingMode.MANUAL || l.ended();
            case BRIDGE_TRIAL_SET:
                return (s.mode() == BillingMode.MANUAL || l.ended()) && (l == LifecycleStatus.TRIALING || l == LifecycleStatus.CANCELED);
            default:
                return false;
        }
    }

    @Test
    void theContractTableIsParsed_everyEventHasARow() throws Exception {
        Map<BillingEventType, DocRow> doc = docTable();
        for (BillingEventType t : BillingEventType.values()) {
            if (t.tableId().equals("BRIDGE") || t.tableId().equals("BILL03") || t.tableId().equals("BILL06") || t.tableId().equals("PLAN08F")
                    || t == BillingEventType.TRIAL_STARTED) {
                continue; // BILL03 events are not rows of the contract table: SelfServiceTransitionsTest owns them
            }
            assertThat(doc).as("row of " + t).containsKey(t);
            if (t != BillingEventType.CANCEL_REVERSED && t != BillingEventType.COMPLIMENTARY_GRANTED
                    && t != BillingEventType.AWAITING_PAYMENT_STARTED) { // "as E9", "any live or ended state", E21 "none"
                assertThat(doc.get(t).from()).as("source lifecycles of " + t).isNotEmpty();
            }
        }
        // spot checks that the parser reads the documented sets
        assertThat(doc.get(BillingEventType.CHARGE_FAILED).from()).containsExactlyInAnyOrder(LifecycleStatus.TRIALING, LifecycleStatus.ACTIVE);
        assertThat(doc.get(BillingEventType.CANCEL_EFFECTIVE).from()).containsExactlyInAnyOrder(LifecycleStatus.TRIALING, LifecycleStatus.ACTIVE,
                LifecycleStatus.PAST_DUE, LifecycleStatus.AWAITING_PAYMENT);
        assertThat(doc.get(BillingEventType.FIRST_PAYMENT_STARTED).from()).containsExactly(LifecycleStatus.AWAITING_PAYMENT);
        assertThat(doc.get(BillingEventType.FIRST_PAYMENT_FAILED).from()).containsExactly(LifecycleStatus.AWAITING_PAYMENT);
        assertThat(doc.get(BillingEventType.FIRST_PAYMENT_SUCCEEDED).from()).containsExactly(LifecycleStatus.AWAITING_PAYMENT);
        assertThat(doc.get(BillingEventType.AWAITING_PAYMENT_STARTED).from()).isEmpty();
        assertThat(doc.get(BillingEventType.TRIAL_CHARGE_SUCCEEDED).from()).containsExactly(LifecycleStatus.TRIALING);
    }

    @Test
    void everyStateTimesEveryEvent_legalOnlyWhereTheContractSaysSo_andEveryResultKeepsTheInvariants() throws Exception {
        Map<BillingEventType, DocRow> doc = docTable();
        List<SubState> states = allLegalStates();
        assertThat(states.size()).as("legal starting states").isGreaterThan(200);
        long legalPairs = 0;
        long illegalPairs = 0;
        for (BillingEventType t : BillingEventType.values()) {
            if (t == BillingEventType.TRIAL_STARTED || t == BillingEventType.AWAITING_PAYMENT_STARTED || t.tableId().equals("BILL03")
                    || t.tableId().equals("BILL06") || t.tableId().equals("PLAN08F")) {
                continue; // BILL-06: AdminTransitionsTest; PLAN-08f: PaidPlanAssignedTransitionTest; E1 and E21 only create a row (tests below)
            }
            for (SubState s : states) {
                for (BillingEvent e : variants(t)) {
                    boolean expected = legal(t, s, doc, e);
                    if (!expected) {
                        illegalPairs++;
                        assertThatThrownBy(() -> SubscriptionTransitions.apply(s, e)).as(t + " from " + describe(s))
                                .isInstanceOf(IllegalBillingTransitionException.class);
                        continue;
                    }
                    legalPairs++;
                    SubState r = SubscriptionTransitions.apply(s, e);
                    assertThat(StateInvariants.violations(r)).as(t + " from " + describe(s) + " gave " + describe(r)).isEmpty();
                    assertTarget(t, s, r, e);
                }
            }
        }
        assertThat(legalPairs).isGreaterThan(5000);
        assertThat(illegalPairs).isGreaterThan(5000);
    }

    private static String describe(SubState s) {
        return s.lifecycle() + "/" + s.payment() + "/" + s.access() + " " + s.mode() + " cancel=" + s.cancelAtPeriodEnd()
                + " comp=" + s.complimentary() + " restricted=" + s.manualRestriction() + " graceEnds=" + s.graceEndsAt();
    }

    /** The documented effect of each event (billing.md 3.2 with the QA corrections). */
    private static void assertTarget(BillingEventType t, SubState s, SubState r, BillingEvent e) {
        AccessState fullOrRestricted = s.manualRestriction() ? AccessState.READ_ONLY : AccessState.FULL;
        switch (t) {
            case TRIAL_CHARGE_SUCCEEDED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
                assertThat(r.access()).isEqualTo(fullOrRestricted);
            }
            case CHARGE_STARTED -> {
                assertThat(r.lifecycle()).isEqualTo(s.lifecycle());
                assertThat(r.payment()).isEqualTo(PaymentStatus.PENDING);
                assertThat(r.access()).isEqualTo(s.access());
                assertThat(r.complimentary()).isFalse();
            }
            case RENEWAL_SUCCEEDED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
                assertThat(r.access()).isEqualTo(fullOrRestricted);
            }
            case CHARGE_FAILED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.PAST_DUE);
                assertThat(r.payment()).isEqualTo(e.retryScheduled() ? PaymentStatus.RETRYING : PaymentStatus.FAILED);
                assertThat(r.access()).isEqualTo(s.manualRestriction() ? AccessState.READ_ONLY : e.graceEnabled() ? AccessState.GRACE : AccessState.READ_ONLY);
                assertThat(r.cancelAtPeriodEnd()).isEqualTo(s.cancelAtPeriodEnd());
            }
            case RETRY_FAILED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.PAST_DUE);
                assertThat(r.payment()).isEqualTo(e.retryScheduled() && s.access() == AccessState.GRACE ? PaymentStatus.RETRYING : PaymentStatus.FAILED);
                assertThat(r.access()).isEqualTo(s.access());
            }
            case GRACE_EXPIRED -> {
                assertThat(r.access()).isEqualTo(AccessState.READ_ONLY);
                if (s.cancelAtPeriodEnd()) {
                    assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.CANCELED);
                    assertThat(r.cancelAtPeriodEnd()).as("E7 clears the flag").isFalse();
                    assertThat(r.payment()).isEqualTo(PaymentStatus.NONE);
                    assertThat(r.graceEndsAt()).isNull();
                } else {
                    assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.PAST_DUE);
                    assertThat(r.payment()).isEqualTo(PaymentStatus.FAILED);
                }
            }
            case PAYMENT_SETTLED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
                assertThat(r.access()).isEqualTo(fullOrRestricted);
                assertThat(r.graceEndsAt()).isNull();
            }
            case CANCEL_REQUESTED -> {
                assertThat(r.cancelAtPeriodEnd()).isTrue();
                assertThat(r.lifecycle()).isEqualTo(s.lifecycle());
                assertThat(r.payment()).isEqualTo(s.payment());
                assertThat(r.access()).isEqualTo(s.access());
            }
            case CANCEL_REVERSED -> {
                assertThat(r.cancelAtPeriodEnd()).isFalse();
                assertThat(r.access()).isEqualTo(s.access());
            }
            case CANCEL_EFFECTIVE, BRIDGE_CANCELED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.CANCELED);
                assertThat(r.cancelAtPeriodEnd()).as("E11 clears the flag").isFalse();
                assertThat(r.complimentary()).as("E11 clears complimentary").isFalse();
                assertThat(r.payment()).isEqualTo(PaymentStatus.NONE);
                assertThat(r.access()).isEqualTo(AccessState.READ_ONLY);
                assertThat(r.pendingPlanId()).isNull();
                assertThat(r.graceEndsAt()).isNull();
            }
            case TERM_ENDED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.EXPIRED);
                assertThat(r.cancelAtPeriodEnd()).as("E12 clears the flag").isFalse();
                assertThat(r.payment()).isEqualTo(PaymentStatus.NONE);
                assertThat(r.access()).isEqualTo(AccessState.READ_ONLY);
            }
            case RESUBSCRIBED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                assertThat(r.cancelAtPeriodEnd()).isFalse();
                assertThat(r.complimentary()).isFalse();
                // BILL-11: resubscribing never lifts an admin restriction; the store opens READ_ONLY until an admin restores it (as E24)
                assertThat(r.manualRestriction()).as("E13 keeps an admin restriction").isEqualTo(s.manualRestriction());
                assertThat(r.mode()).as("E13 sets PAYSTACK, also from MANUAL").isEqualTo(BillingMode.PAYSTACK);
                assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
                assertThat(r.access()).isEqualTo(s.manualRestriction() ? AccessState.READ_ONLY : AccessState.FULL);
                assertThat(r.graceEndsAt()).isNull();
                assertThat(r.pendingPlanId()).isNull();
            }
            case PLAN_CHANGED -> {
                assertThat(r.lifecycle()).isEqualTo(s.lifecycle());
                assertThat(r.payment()).isEqualTo(s.payment());
                assertThat(r.access()).isEqualTo(s.access());
                assertThat(s.complimentary()).as("CHANGE_PLAN is excluded for a complimentary subscription").isFalse();
            }
            case ACCESS_RESTRICTED_MANUAL -> {
                assertThat(r.access()).isEqualTo(AccessState.READ_ONLY);
                assertThat(r.manualRestriction()).isTrue();
                assertThat(r.lifecycle()).isEqualTo(s.lifecycle());
            }
            case ACCESS_RESTORED_MANUAL -> {
                assertThat(r.manualRestriction()).isFalse();
                assertThat(r.lifecycle()).isEqualTo(s.lifecycle());
                if (s.lifecycle() == LifecycleStatus.PAST_DUE) {
                    boolean inGrace = s.graceEndsAt() != null && NOW.isBefore(s.graceEndsAt());
                    assertThat(r.access()).as("a billing restriction after grace stays").isEqualTo(inGrace ? AccessState.GRACE : AccessState.READ_ONLY);
                } else {
                    assertThat(r.access()).isEqualTo(AccessState.FULL);
                }
            }
            case COMPLIMENTARY_GRANTED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                assertThat(r.complimentary()).isTrue();
                assertThat(r.cancelAtPeriodEnd()).isFalse();
                assertThat(r.payment()).isEqualTo(PaymentStatus.NONE);
                assertThat(r.access()).isEqualTo(AccessState.FULL);
                assertThat(r.manualRestriction()).isFalse();
                assertThat(r.graceEndsAt()).isNull();
                assertThat(r.pendingPlanId()).isNull();
            }
            case COMPLIMENTARY_ENDED -> {
                assertThat(r.complimentary()).as("E17 writes complimentary=false").isFalse();
                if (e.hasCard()) {
                    assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                    assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
                    assertThat(r.access()).isEqualTo(AccessState.FULL);
                } else {
                    assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.PAST_DUE);
                    assertThat(r.payment()).isEqualTo(PaymentStatus.FAILED);
                    assertThat(r.access()).isEqualTo(AccessState.GRACE);
                    assertThat(r.pastDueReason()).isEqualTo("NO_CARD");
                }
            }
            case TRIAL_EXTENDED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.TRIALING);
                assertThat(r.payment()).isEqualTo(s.payment());
                assertThat(r.access()).isEqualTo(s.access());
            }
            case CARD_ATTACHED -> {
                assertThat(r.mode()).isEqualTo(BillingMode.PAYSTACK);
                assertThat(r.lifecycle()).isEqualTo(s.lifecycle());
                assertThat(r.access()).isEqualTo(s.access());
                if (s.complimentary() || s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT) {
                    assertThat(r.payment()).as("E19 keeps payment NONE while complimentary or awaiting the first payment").isEqualTo(PaymentStatus.NONE);
                } else if (s.payment() == PaymentStatus.NONE) {
                    assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
                } else {
                    assertThat(r.payment()).isEqualTo(s.payment());
                }
            }
            case TRIAL_NO_CARD_REACHED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.PAST_DUE);
                assertThat(r.payment()).isEqualTo(PaymentStatus.FAILED);
                assertThat(r.access()).isEqualTo(AccessState.GRACE);
                assertThat(r.pastDueReason()).isEqualTo("NO_CARD");
            }
            case BRIDGE_ACTIVATED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                assertThat(r.mode()).isEqualTo(BillingMode.MANUAL);
                assertThat(r.access()).isEqualTo(AccessState.FULL);
            }
            case BRIDGE_TRIAL_SET -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.TRIALING);
                assertThat(r.mode()).isEqualTo(BillingMode.MANUAL);
            }
            case FIRST_PAYMENT_STARTED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.AWAITING_PAYMENT);
                assertThat(r.payment()).isEqualTo(PaymentStatus.PENDING);
                assertThat(r.access()).as("E22: still locked while the charge is in flight").isEqualTo(AccessState.LOCKED);
            }
            case FIRST_PAYMENT_FAILED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.AWAITING_PAYMENT);
                assertThat(r.payment()).isEqualTo(PaymentStatus.FAILED);
                assertThat(r.access()).as("E23: a decline keeps the lock, no grace").isEqualTo(AccessState.LOCKED);
                assertThat(r.graceEndsAt()).isNull();
            }
            case FIRST_PAYMENT_SUCCEEDED -> {
                assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
                // PLAN-08f review S-M1: full access at once, unless an admin restriction (kept by PAID_PLAN_ASSIGNED) applies
                assertThat(r.access()).as("E24: full access at once (unless E15 applies)").isEqualTo(fullOrRestricted);
                assertThat(r.mode()).isEqualTo(BillingMode.PAYSTACK);
                assertThat(r.cancelAtPeriodEnd()).isFalse();
                assertThat(r.complimentary()).isFalse();
                assertThat(r.manualRestriction()).isEqualTo(s.manualRestriction());
            }
            default -> throw new AssertionError("no oracle for " + t);
        }
        assertThat(r.tenantId()).isEqualTo(s.tenantId());
        assertDates(t, s, r, e);
    }

    /**
     * The DATE effects of every transition (billing.md 3.2, 7.2, 6.2): which of period, next_billing_at, trial end, grace end and
     * complimentary end a transition adopts, clears or leaves alone, plus the columns no transition may touch.
     */
    private static void assertDates(BillingEventType t, SubState s, SubState r, BillingEvent e) {
        boolean hasPeriod = e.periodStart() != null;
        Instant expPeriodStart = s.periodStart();
        Instant expPeriodEnd = s.periodEnd();
        Instant expNext = s.nextBillingAt();
        Instant expTrial = s.trialEndsAt();
        Instant expGrace = s.graceEndsAt();
        Instant expUntil = s.complimentaryUntil();
        switch (t) {
            case TRIAL_CHARGE_SUCCEEDED, RENEWAL_SUCCEEDED, PAYMENT_SETTLED -> {
                if (hasPeriod) {
                    expPeriodStart = e.periodStart();
                    expPeriodEnd = e.periodEnd();
                }
                expNext = e.nextBillingAt() != null ? e.nextBillingAt() : (e.periodEnd() != null ? e.periodEnd() : s.nextBillingAt());
                if (t == BillingEventType.PAYMENT_SETTLED) {
                    expGrace = null; // E8 clears the grace
                }
            }
            case CHARGE_FAILED -> {
                expGrace = e.graceEndsAt() != null ? e.graceEndsAt() : s.graceEndsAt();
                expNext = e.nextBillingAt() != null ? e.nextBillingAt() : s.nextBillingAt();
            }
            case RETRY_FAILED -> expNext = e.nextBillingAt() != null ? e.nextBillingAt() : s.nextBillingAt();
            case GRACE_EXPIRED, CANCEL_EFFECTIVE, TERM_ENDED, BRIDGE_ACTIVATED, BRIDGE_CANCELED -> {
                if (r.lifecycle() == LifecycleStatus.PAST_DUE) {
                    expGrace = s.graceEndsAt(); // E7 without the flag keeps the grace
                } else {
                    expGrace = null;
                }
                if (t == BillingEventType.BRIDGE_ACTIVATED) {
                    expNext = null;
                }
                if (r.lifecycle().ended()) {
                    expUntil = null;
                    expNext = null; // nothing is billed any more
                }
            }
            case RESUBSCRIBED, FIRST_PAYMENT_SUCCEEDED -> { // E24: the paid period starts at the payment (7.13)
                expPeriodStart = e.periodStart();
                expPeriodEnd = e.periodEnd();
                expNext = e.nextBillingAt();
                expGrace = null;
                expUntil = null;
            }
            case COMPLIMENTARY_GRANTED -> {
                expGrace = null;
                expNext = null;
                expUntil = e.complimentaryUntil();
            }
            case COMPLIMENTARY_ENDED -> {
                expUntil = null;
                if (e.hasCard()) {
                    expPeriodStart = e.periodStart() != null ? e.periodStart() : e.now();
                    expPeriodEnd = e.periodEnd();
                    expNext = e.nextBillingAt() != null ? e.nextBillingAt() : e.now();
                    expGrace = null;
                } else { // BILL-06 (8.7): the billed point is the end instant, so a card added during the grace is charged for the term that starts there
                    expPeriodStart = e.now();
                    expPeriodEnd = e.now();
                    expGrace = e.graceEndsAt();
                    expNext = null;
                }
            }
            case TRIAL_EXTENDED -> {
                expTrial = e.trialEndsAt() != null ? e.trialEndsAt() : s.trialEndsAt();
                if (s.mode() == BillingMode.PAYSTACK && e.trialEndsAt() != null) {
                    expNext = e.trialEndsAt(); // the first charge moves with the trial end
                }
            }
            case BRIDGE_TRIAL_SET -> {
                expTrial = e.trialEndsAt() != null ? e.trialEndsAt() : s.trialEndsAt();
                expGrace = null;
                expNext = null;
            }
            case TRIAL_NO_CARD_REACHED -> {
                expGrace = e.graceEndsAt();
                expNext = null;
            }
            default -> {
                // E3, E9, E10, E14, E15, E19: no date moves
            }
        }
        String ctx = t + " from " + describe(s);
        assertThat(r.periodStart()).as(ctx + " periodStart").isEqualTo(expPeriodStart);
        assertThat(r.periodEnd()).as(ctx + " periodEnd").isEqualTo(expPeriodEnd);
        assertThat(r.nextBillingAt()).as(ctx + " nextBillingAt").isEqualTo(expNext);
        assertThat(r.trialEndsAt()).as(ctx + " trialEndsAt").isEqualTo(expTrial);
        assertThat(r.graceEndsAt()).as(ctx + " graceEndsAt").isEqualTo(expGrace);
        assertThat(r.complimentaryUntil()).as(ctx + " complimentaryUntil").isEqualTo(expUntil);
        // columns no transition may touch
        boolean e14 = (t == BillingEventType.PLAN_CHANGED || t == BillingEventType.RESUBSCRIBED || t == BillingEventType.COMPLIMENTARY_GRANTED
                || t == BillingEventType.FIRST_PAYMENT_SUCCEEDED) && e.planId() != null; // E13 takes the plan of the new subscription (BILL-04, 7.5)
        assertThat(r.planId()).as(ctx + " planId (only E14 moves it)").isEqualTo(e14 ? e.planId() : s.planId());
        assertThat(r.interval()).as(ctx + " interval").isEqualTo(e14 && e.interval() != null ? e.interval() : s.interval());
        // PLAN-08f review Q-4: a MANUAL, non-complimentary row left TRIALING or ended carries no frozen price (it follows the catalog)
        boolean followsCatalog = r.mode() == BillingMode.MANUAL && !r.complimentary()
                && (r.lifecycle() == LifecycleStatus.TRIALING || r.lifecycle() == LifecycleStatus.CANCELED || r.lifecycle() == LifecycleStatus.EXPIRED);
        assertThat(r.lockedPricePesewas()).as(ctx + " locked price").isEqualTo(followsCatalog ? null
                : e14 && e.lockedPricePesewas() != null ? e.lockedPricePesewas() : s.lockedPricePesewas());
        assertThat(r.environment()).isEqualTo(s.environment());
        assertThat(r.authorizationReference()).isEqualTo(s.authorizationReference());
        assertThat(r.changeSequence()).isEqualTo(s.changeSequence());
        // BILL-03: a cancellation (7.4) and an applied plan change (E14: the pending change is spent or superseded) clear the pending change
        boolean clears = (t == BillingEventType.COMPLIMENTARY_GRANTED || t == BillingEventType.CANCEL_EFFECTIVE || t == BillingEventType.RESUBSCRIBED
                || t == BillingEventType.FIRST_PAYMENT_SUCCEEDED
                || t == BillingEventType.CANCEL_REQUESTED || (t == BillingEventType.PLAN_CHANGED && e.planId() != null)
                || t == BillingEventType.GRACE_EXPIRED || t == BillingEventType.TERM_ENDED || t == BillingEventType.BRIDGE_ACTIVATED
                || t == BillingEventType.BRIDGE_CANCELED || t == BillingEventType.BRIDGE_TRIAL_SET)
                && !(t == BillingEventType.GRACE_EXPIRED && r.lifecycle() == LifecycleStatus.PAST_DUE);
        if (!clears) {
            assertThat(r.pendingPlanId()).as(ctx + " pendingPlanId").isEqualTo(s.pendingPlanId());
            assertThat(r.pendingInterval()).as(ctx + " pendingInterval").isEqualTo(s.pendingInterval());
            assertThat(r.pendingEffectiveAt()).as(ctx + " pendingEffectiveAt").isEqualTo(s.pendingEffectiveAt());
        } else {
            assertThat(r.pendingPlanId()).as(ctx + " a clearing transition clears the pending change").isNull();
            assertThat(r.pendingInterval()).isNull();
            assertThat(r.pendingEffectiveAt()).isNull();
        }
    }

    /** The covered transitions: every contract row has an entry here and a date branch in {@link #assertDates}. */
    private static final java.util.Set<String> COVERED_IDS = java.util.Set.of("E1", "E2", "E3", "E4", "E5", "E6", "E7", "E8", "E9", "E10", "E11",
            "E12", "E13", "E14", "E15", "E16", "E17", "E18", "E19", "E20", "E21", "E22", "E23", "E24");
    /** SHA-256 of the 24 contract rows (E1..E24; PLAN-07a added E21..E24 and AWAITING_PAYMENT to E11 and E16; PLAN-08c: E21 also MANUAL, E22 PAYSTACK only; PLAN-08f review S-M1: E24 keeps an admin restriction; PLAN-08g: E19 also from a MANUAL AWAITING_PAYMENT row) the oracle was written against: a change of the table changes this and fails the test. */
    private static final String CONTRACT_TABLE_DIGEST = "f20e57e456f300eeec1803178ab5254f7eab38cd0b04ecdbadf16539d5f90a59";

    @Test
    void theOracleCoversTheContractTable_aNewOrChangedTransitionFailsHere() throws Exception {
        java.util.List<String> rows = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of("docs/api/billing.md"))) {
            if (line.matches("^\\| E\\d+ \\| `.*")) {
                rows.add(line.trim());
            }
        }
        java.util.Set<String> ids = new java.util.TreeSet<>();
        rows.forEach(r -> ids.add(r.substring(2, r.indexOf(' ', 2))));
        assertThat(ids).as("transition ids of the contract table vs the oracle").containsExactlyInAnyOrderElementsOf(COVERED_IDS);
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(String.join("\n", rows).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(digest).as("the contract transition table changed: review the oracle (legality, targets, dates) and then update the digest")
                .isEqualTo(CONTRACT_TABLE_DIGEST);
    }

    /** PLAN-07a E21: a store created without a trial is AWAITING_PAYMENT / NONE / LOCKED, only as the first state of a new row. */
    @Test
    void e21StartsAwaitingPayment_onlyFromNone_lockedWithNoBillingDate() {
        BillingEvent e = BillingEvent.of(BillingEventType.AWAITING_PAYMENT_STARTED, NOW).withPlan(7L, BillingInterval.MONTHLY)
                .withLockedPrice(14900L).withEnvironment("LIVE");
        SubState s = SubscriptionTransitions.awaitingPaymentStarted(12, e);
        assertThat(s.lifecycle()).isEqualTo(LifecycleStatus.AWAITING_PAYMENT);
        assertThat(s.payment()).isEqualTo(PaymentStatus.NONE);
        assertThat(s.access()).isEqualTo(AccessState.LOCKED);
        assertThat(s.mode()).isEqualTo(BillingMode.PAYSTACK);
        assertThat(s.nextBillingAt()).as("no job ever selects it").isNull();
        assertThat(s.trialEndsAt()).as("no trial").isNull();
        assertThat(s.periodStart()).isNull();
        assertThat(s.lockedPricePesewas()).isEqualTo(14900L);
        assertThat(s.planId()).isEqualTo(7L);
        assertThat(s.environment()).isEqualTo("LIVE");
        assertThat(StateInvariants.valid(s)).isTrue();
        for (SubState from : allLegalStates()) {
            assertThatThrownBy(() -> SubscriptionTransitions.apply(from, e)).isInstanceOf(IllegalBillingTransitionException.class);
        }
        assertThatThrownBy(() -> SubscriptionTransitions.awaitingPaymentStarted(12, BillingEvent.of(BillingEventType.AWAITING_PAYMENT_STARTED, NOW)))
                .as("a plan and a locked price are required").isInstanceOf(RuntimeException.class);
        // PLAN-08c: without an environment (no card step) the row is MANUAL: locked, awaiting activation, never payable
        SubState manual = SubscriptionTransitions.awaitingPaymentStarted(12, BillingEvent.of(BillingEventType.AWAITING_PAYMENT_STARTED, NOW)
                .withPlan(7L, BillingInterval.MONTHLY).withLockedPrice(14900L));
        assertThat(manual.mode()).isEqualTo(BillingMode.MANUAL);
        assertThat(manual.access()).isEqualTo(AccessState.LOCKED);
        assertThat(manual.environment()).isNull();
        assertThat(StateInvariants.valid(manual)).isTrue();
        assertThatThrownBy(() -> SubscriptionTransitions.apply(manual, BillingEvent.of(BillingEventType.FIRST_PAYMENT_STARTED, NOW)))
                .as("E22 never on a MANUAL store").isInstanceOf(IllegalBillingTransitionException.class);
    }

    /**
     * PLAN-08g (billing.md 7.13.3, E19): the member's first payment of a MANUAL store awaiting it converts the row to PAYSTACK in the
     * event's environment, still AWAITING_PAYMENT / NONE / LOCKED with plan, interval and locked price kept, so that E22 is legal next.
     * Without an environment, without a positive locked price, from a PAYSTACK row or while a charge is in flight it is illegal.
     */
    @Test
    void e19ConvertsAManualStoreAwaitingItsFirstPayment_onlyWithAnEnvironmentAndAPrice() {
        SubState manual = SubscriptionTransitions.awaitingPaymentStarted(12, BillingEvent.of(BillingEventType.AWAITING_PAYMENT_STARTED, NOW)
                .withPlan(7L, BillingInterval.ANNUAL).withLockedPrice(143040L));
        BillingEvent e19 = BillingEvent.of(BillingEventType.CARD_ATTACHED, NOW).withEnvironment("TEST");
        SubState r = SubscriptionTransitions.apply(manual, e19);
        assertThat(r.mode()).isEqualTo(BillingMode.PAYSTACK);
        assertThat(r.environment()).isEqualTo("TEST");
        assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.AWAITING_PAYMENT);
        assertThat(r.payment()).isEqualTo(PaymentStatus.NONE);
        assertThat(r.access()).isEqualTo(AccessState.LOCKED);
        assertThat(r.planId()).isEqualTo(7L);
        assertThat(r.interval()).isEqualTo(BillingInterval.ANNUAL);
        assertThat(r.lockedPricePesewas()).isEqualTo(143040L);
        assertThat(r.trialEndsAt()).isNull();
        assertThat(r.nextBillingAt()).isNull();
        assertThat(StateInvariants.valid(r)).isTrue();
        SubState pending = SubscriptionTransitions.apply(r, BillingEvent.of(BillingEventType.FIRST_PAYMENT_STARTED, NOW));
        assertThat(pending.payment()).as("E22 is legal after the conversion").isEqualTo(PaymentStatus.PENDING);
        // the price lock and the mode decide; a price-change event input is ignored
        assertThat(SubscriptionTransitions.apply(manual, e19.withLockedPrice(1L).withPlan(99L, BillingInterval.MONTHLY)).lockedPricePesewas())
                .isEqualTo(143040L);
        assertThatThrownBy(() -> SubscriptionTransitions.apply(manual, BillingEvent.of(BillingEventType.CARD_ATTACHED, NOW)))
                .as("no environment").isInstanceOf(IllegalBillingTransitionException.class);
        SubState free = manual.withPlan(7L, BillingInterval.ANNUAL, 0L);
        assertThatThrownBy(() -> SubscriptionTransitions.apply(free, e19)).as("nothing to pay").isInstanceOf(IllegalBillingTransitionException.class);
        SubState noPrice = manual.withPlan(7L, BillingInterval.ANNUAL, null);
        assertThatThrownBy(() -> SubscriptionTransitions.apply(noPrice, e19)).as("no locked price").isInstanceOf(IllegalBillingTransitionException.class);
        assertThatThrownBy(() -> SubscriptionTransitions.apply(r, e19)).as("already PAYSTACK").isInstanceOf(IllegalBillingTransitionException.class);
        assertThatThrownBy(() -> SubscriptionTransitions.apply(pending, e19)).as("a charge in flight").isInstanceOf(IllegalBillingTransitionException.class);
    }

    /** Invariant 7 (billing.md 3.1): AWAITING_PAYMENT if and only if LOCKED, and its money side is NONE, PENDING or FAILED. */
    @Test
    void invariant7_awaitingIffLocked() {
        for (SubState s : allLegalStates()) {
            assertThat(s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT).as(describe(s)).isEqualTo(s.access() == AccessState.LOCKED);
            if (s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT) {
                assertThat(s.payment()).isIn(PaymentStatus.NONE, PaymentStatus.PENDING, PaymentStatus.FAILED);
                assertThat(s.mode() == BillingMode.PAYSTACK || s.payment() == PaymentStatus.NONE).as(describe(s)).isTrue();
                assertThat(s.complimentary()).isFalse();
                assertThat(s.cancelAtPeriodEnd()).isFalse();
            }
        }
        assertThat(allLegalStates()).anyMatch(s -> s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT);
        SubState lockedActive = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.LOCKED, BillingMode.PAYSTACK, false, false, false);
        assertThat(StateInvariants.violations(lockedActive)).anyMatch(v -> v.startsWith("7"));
        SubState awaitingFull = SubState.of(LifecycleStatus.AWAITING_PAYMENT, PaymentStatus.NONE, AccessState.FULL, BillingMode.PAYSTACK, false, false, false);
        assertThat(StateInvariants.violations(awaitingFull)).anyMatch(v -> v.startsWith("7"));
        SubState awaitingCurrent = SubState.of(LifecycleStatus.AWAITING_PAYMENT, PaymentStatus.CURRENT, AccessState.LOCKED, BillingMode.PAYSTACK, false, false, false);
        assertThat(StateInvariants.violations(awaitingCurrent)).anyMatch(v -> v.startsWith("7"));
        // PLAN-08c: a MANUAL store awaiting activation is legal only with payment NONE (no charge can ever have run)
        SubState awaitingManual = SubState.of(LifecycleStatus.AWAITING_PAYMENT, PaymentStatus.NONE, AccessState.LOCKED, BillingMode.MANUAL, false, false, false);
        assertThat(StateInvariants.violations(awaitingManual)).isEmpty();
        assertThat(allLegalStates()).anyMatch(s -> s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT && s.mode() == BillingMode.MANUAL);
        for (PaymentStatus p : new PaymentStatus[]{PaymentStatus.PENDING, PaymentStatus.FAILED}) {
            SubState bad = SubState.of(LifecycleStatus.AWAITING_PAYMENT, p, AccessState.LOCKED, BillingMode.MANUAL, false, false, false);
            assertThat(StateInvariants.violations(bad)).as(p.name()).anyMatch(v -> v.startsWith("7"));
        }
    }

    @Test
    void e1StartsATrial_onlyFromNone_andNeverFromAnExistingState() {
        BillingEvent e = BillingEvent.of(BillingEventType.TRIAL_STARTED, NOW).withPlan(7L, BillingInterval.MONTHLY).withEnvironment("TEST");
        SubState s = SubscriptionTransitions.trialStarted(12, e);
        assertThat(s.lifecycle()).isEqualTo(LifecycleStatus.TRIALING);
        assertThat(s.payment()).isEqualTo(PaymentStatus.CURRENT);
        assertThat(s.access()).isEqualTo(AccessState.FULL);
        assertThat(s.mode()).isEqualTo(BillingMode.PAYSTACK);
        assertThat(StateInvariants.valid(s)).isTrue();
        for (SubState from : allLegalStates()) {
            assertThatThrownBy(() -> SubscriptionTransitions.apply(from, e)).isInstanceOf(IllegalBillingTransitionException.class);
        }
        assertThatThrownBy(() -> SubscriptionTransitions.apply(null, BillingEvent.of(BillingEventType.RENEWAL_SUCCEEDED, NOW)))
                .isInstanceOf(IllegalBillingTransitionException.class);
    }
}
