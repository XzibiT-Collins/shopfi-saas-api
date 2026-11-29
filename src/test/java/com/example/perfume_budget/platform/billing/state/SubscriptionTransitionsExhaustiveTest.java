package com.example.perfume_budget.platform.billing.state;

import com.example.perfume_budget.entitlement.AccessState;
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
                        out.add(base.withRetryScheduled(retry).withGraceEnabled(grace).withHasCard(card).withViaAdmin(admin)
                                .withGraceEndsAt(NOW.plusSeconds(86400)));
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
            case TRIAL_STARTED:
                return false; // only from "none"
            case TRIAL_CHARGE_SUCCEEDED, RENEWAL_SUCCEEDED, CHARGE_STARTED, CHARGE_FAILED, PAYMENT_SETTLED, CANCEL_REQUESTED,
                 CANCEL_EFFECTIVE, ACCESS_RESTRICTED_MANUAL, ACCESS_RESTORED_MANUAL, TRIAL_EXTENDED:
                return doc.get(t).from().contains(l);
            case RETRY_FAILED, GRACE_EXPIRED:
                return doc.get(t).from().contains(l) && s.access() == AccessState.GRACE;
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
            if (t.tableId().equals("BRIDGE") || t == BillingEventType.TRIAL_STARTED) {
                continue;
            }
            assertThat(doc).as("row of " + t).containsKey(t);
            if (t != BillingEventType.CANCEL_REVERSED && t != BillingEventType.COMPLIMENTARY_GRANTED) { // "as E9", "any live or ended state"
                assertThat(doc.get(t).from()).as("source lifecycles of " + t).isNotEmpty();
            }
        }
        // spot checks that the parser reads the documented sets
        assertThat(doc.get(BillingEventType.CHARGE_FAILED).from()).containsExactlyInAnyOrder(LifecycleStatus.TRIALING, LifecycleStatus.ACTIVE);
        assertThat(doc.get(BillingEventType.CANCEL_EFFECTIVE).from()).containsExactlyInAnyOrder(LifecycleStatus.TRIALING, LifecycleStatus.ACTIVE, LifecycleStatus.PAST_DUE);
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
            if (t == BillingEventType.TRIAL_STARTED) {
                continue;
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
                assertThat(r.payment()).isEqualTo(e.retryScheduled() ? PaymentStatus.RETRYING : PaymentStatus.FAILED);
                assertThat(r.access()).isEqualTo(AccessState.GRACE);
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
                assertThat(r.manualRestriction()).isFalse();
                assertThat(r.mode()).as("E13 sets PAYSTACK, also from MANUAL").isEqualTo(BillingMode.PAYSTACK);
                assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
                assertThat(r.access()).isEqualTo(AccessState.FULL);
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
                if (s.complimentary()) {
                    assertThat(r.payment()).as("E19 keeps payment NONE while complimentary").isEqualTo(PaymentStatus.NONE);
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
            default -> throw new AssertionError("no oracle for " + t);
        }
        assertThat(r.tenantId()).isEqualTo(s.tenantId());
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
