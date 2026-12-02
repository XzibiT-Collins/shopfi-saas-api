package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog.CatalogPlan;
import com.example.perfume_budget.platform.billing.member.MemberViews.Actions;
import com.example.perfume_budget.platform.billing.member.MemberViews.Banner;
import com.example.perfume_budget.platform.billing.member.MemberViews.BannerParams;
import com.example.perfume_budget.platform.billing.member.MemberViews.BillingBannerView;
import com.example.perfume_budget.platform.billing.member.MemberViews.BillingSummary;
import com.example.perfume_budget.platform.billing.member.MemberViews.Card;
import com.example.perfume_budget.platform.billing.member.MemberViews.Grace;
import com.example.perfume_budget.platform.billing.member.MemberViews.NextBilling;
import com.example.perfume_budget.platform.billing.member.MemberViews.PendingChange;
import com.example.perfume_budget.platform.billing.member.MemberViews.PlanRef;
import com.example.perfume_budget.platform.billing.member.MemberViews.PriceChange;
import com.example.perfume_budget.platform.billing.lock.LockReason;
import com.example.perfume_budget.platform.billing.lock.StoreLock;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code GET /api/v1/admin/billing/summary} (billing.md 9.1-9.3): ONE consistent read of the caller's own subscription, card,
 * pending change and notices, turned into the three independent state fields, the dates, {@code nextBilling}, {@code actions} and the
 * prioritized banner CODES. Every value is computed here on the server (the client formats and does no money maths). The tenant
 * comes from the caller, never a parameter. A tenant without a subscription row (a legacy tenant that never met billing) reads as
 * its MANUAL projection and NO row is created by a read.
 */
@Service
@NotPlanGated(reason = "member billing summary: master tables only, never plan-gated and answered while READ_ONLY (billing.md 17.2)")
public class MemberSummaryService {

    private static final Duration INVOICE_BANNER_WINDOW = Duration.ofDays(7);

    private final SubscriptionRepository subscriptions;
    private final BillingPlanCatalog catalog;
    private final AuthorizationStore authorizations;
    private final BillingSettingsService settings;
    private final PriceChangeNotices notices;
    private final BillingPaymentRepository payments;
    private final BillingClock clock;
    private final JdbcTemplate jdbc;
    private final MemberBillingGate gate;

    public MemberSummaryService(SubscriptionRepository subscriptions, BillingPlanCatalog catalog, AuthorizationStore authorizations,
                                BillingSettingsService settings, PriceChangeNotices notices,
                                BillingPaymentRepository payments, BillingClock clock, JdbcTemplate jdbc, MemberBillingGate gate) {
        this.gate = gate;
        this.subscriptions = subscriptions;
        this.catalog = catalog;
        this.authorizations = authorizations;
        this.settings = settings;
        this.notices = notices;
        this.payments = payments;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    /** The ADMIN view (billing.md 9.1, {@code view: FULL}). */
    @Transactional(readOnly = true)
    public BillingSummary full(long tenantId) {
        return build(tenantId, clock.now());
    }

    /** The FRONT_DESK view: the access state and the non-financial banners only. */
    @Transactional(readOnly = true)
    public BillingBannerView banner(long tenantId) {
        BillingSummary s = build(tenantId, clock.now());
        List<Banner> out = new ArrayList<>();
        for (Banner b : s.banners()) {
            switch (b.kind()) {
                // PLAN-07a: the lock screen of FRONT_DESK (no amount, no card: the owner pays)
                case "FIRST_PAYMENT_REQUIRED" -> out.add(new Banner(b.kind(), b.severity(), b.dismissible(), BannerParams.builder().build()));
                case "ACCESS_RESTRICTED", "PAYMENT_FAILED_GRACE" -> out.add(new Banner(b.kind(), b.severity(), b.dismissible(),
                        BannerParams.builder().graceEndsAt(b.params().graceEndsAt()).build()));
                case "TRIAL_ENDING" -> out.add(new Banner(b.kind(), b.severity(), b.dismissible(),
                        BannerParams.builder().trialEndsAt(b.params().trialEndsAt()).daysLeft(b.params().daysLeft()).build()));
                default -> {
                    // financial or card banners: never shown to FRONT_DESK
                }
            }
        }
        return new BillingBannerView("BANNER", s.serverTime(), s.state().accessState(), out);
    }

    // ------------------------------------------------------------------------------------------------------------ build

    BillingSummary build(long tenantId, Instant now) {
        BillingSettingsData cfg = settings.current();
        SubState sub = subscriptions.find(tenantId).orElseGet(() -> synthesize(tenantId));
        CatalogPlan plan = catalog.find(sub.planId()).orElseThrow(() -> new IllegalStateException("the subscription's plan does not exist"));
        boolean enabled = cfg.billingEnabled();
        BillingEnvironment env = sub.environment() != null ? BillingEnvironment.valueOf(sub.environment()) : cfg.activeEnvironment();
        Optional<AuthorizationStore.CardView> cardRow = authorizations.defaultCard(tenantId, env);
        Card card = cardRow.map(c -> card(c, now)).orElse(null);
        long lock = sub.lockedPricePesewas() != null ? sub.lockedPricePesewas() : plan.price(sub.interval());
        Instant cancelEffectiveAt = cancelEffectiveAt(sub);
        Optional<PriceChangeNotices.Notice> notice = noticeFor(tenantId, sub);
        Grace grace = grace(tenantId, sub, cfg, env);
        NextBilling next = nextBilling(sub, plan, cfg, notice, grace);
        PendingChange pending = pending(sub, cfg);
        Long inFlight = payments.inFlightId(tenantId).orElse(null);
        // PLAN-08c: an unpaid store is always LOCKED; the reason only says what the lock screen offers (pay, wait for activation, retry later)
        LockReason lockReason = StoreLock.reason(sub, cfg.billingEnabled(), gate.usable(cfg));
        Actions actions = actions(sub, enabled, cardRow.isPresent(), inFlight != null, lockReason);
        List<Banner> banners = banners(tenantId, sub, plan, cfg, card, cardRow.isPresent(), grace, next, notice, now, inFlight, lock,
                sub.access() == AccessState.LOCKED);
        return new BillingSummary("FULL", now.truncatedTo(ChronoUnit.SECONDS), enabled, sub.mode().name(),
                new PlanRef(plan.id(), plan.code(), plan.name(), plan.monthlyPricePesewas(), plan.annualPricePesewas()), sub.interval().name(),
                new MemberViews.State(sub.lifecycle().name(), sub.cancelAtPeriodEnd(), sub.complimentary(), sub.payment().name(), sub.access().name()),
                sec(sub.trialEndsAt()), sub.periodStart() == null || sub.periodEnd() == null ? null
                        : new MemberViews.Period(sec(sub.periodStart()), sec(sub.periodEnd())),
                sec(cancelEffectiveAt), sec(sub.complimentaryUntil()), next, lock, grace, pending,
                notice.map(n -> new PriceChange(n.oldPricePesewas(), n.newPricePesewas(), sec(n.notifiedAt()), sec(n.earliestEffectiveAt()),
                        n.interval().name())).orElse(null), card, actions, banners, sub.version());
    }

    String planName(long planId) {
        return catalog.find(planId).map(CatalogPlan::name).orElse("");
    }

    private Optional<PriceChangeNotices.Notice> noticeFor(long tenantId, SubState sub) {
        if (!sub.lifecycle().live() || sub.complimentary()) {
            return Optional.empty();
        }
        return notices.find(tenantId).filter(n -> n.planId() == sub.planId() && n.interval() == sub.interval()
                && sub.lockedPricePesewas() != null && n.newPricePesewas() != sub.lockedPricePesewas());
    }

    /** A legacy tenant without a subscription row: its MANUAL projection (billing.md 3.1 item 6), read only. */
    private SubState synthesize(long tenantId) {
        Map<String, Object> t = jdbc.queryForMap("SELECT plan_id, subscription_status, trial_ends_at FROM master.tenants WHERE id = ?", tenantId);
        String status = String.valueOf(t.get("subscription_status"));
        LifecycleStatus l = switch (status) {
            case "CANCELED" -> LifecycleStatus.CANCELED;
            case "ACTIVE", "PAST_DUE" -> LifecycleStatus.ACTIVE;
            default -> LifecycleStatus.TRIALING;
        };
        Object trial = t.get("trial_ends_at");
        return new SubState(tenantId, ((Number) t.get("plan_id")).longValue(), BillingInterval.MONTHLY, l, false, false, null,
                PaymentStatus.NONE, l == LifecycleStatus.CANCELED ? AccessState.READ_ONLY
                : AccessState.FULL, BillingMode.MANUAL, false, null, null, null, null,
                trial == null ? null : ((java.sql.Timestamp) trial).toInstant(), null, null, null, null, 0, null, null, null, null, null, List.of(), 0);
    }

    private static Instant sec(Instant i) {
        return i == null ? null : i.truncatedTo(ChronoUnit.SECONDS);
    }

    public static Card card(AuthorizationStore.CardView c, Instant now) {
        YearMonth nowYm = YearMonth.from(now.atZone(ZoneOffset.UTC));
        YearMonth exp = YearMonth.of(Math.max(c.expYear(), 2000), Math.min(Math.max(c.expMonth(), 1), 12));
        boolean soon = !exp.isAfter(nowYm.plusMonths(1)); // this month, next month, or already past
        return new Card(c.brand() == null ? "card" : c.brand(), c.last4(), Math.max(c.expMonth(), 1), Math.max(c.expYear(), 2000), c.bank(), soon);
    }

    /** billing.md 9.1: the trial end while TRIALING, the period end while ACTIVE, the grace end while PAST_DUE. */
    public static Instant cancelEffectiveAt(SubState s) {
        if (!s.cancelAtPeriodEnd()) {
            return null;
        }
        return switch (s.lifecycle()) {
            case TRIALING -> s.trialEndsAt();
            case ACTIVE -> s.periodEnd();
            case PAST_DUE -> s.graceEndsAt();
            default -> null;
        };
    }

    private NextBilling nextBilling(SubState s, CatalogPlan plan, BillingSettingsData cfg, Optional<PriceChangeNotices.Notice> notice, Grace grace) {
        if (s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT) { // PLAN-07a (7.13): due now, charged only when the member pays
            long owed = s.lockedPricePesewas() != null ? s.lockedPricePesewas() : plan.price(s.interval());
            return new NextBilling(sec(clock.now()), ChangeMath.charged(owed, cfg), plan.code(), s.interval().name(), "FIRST_PAYMENT");
        }
        if (s.lifecycle() == LifecycleStatus.PAST_DUE) { // the next scheduled retry attempt, while one is scheduled (9.1)
            if (s.mode() != BillingMode.PAYSTACK || s.complimentary() || grace == null || grace.nextRetryAt() == null
                    || s.access() != AccessState.GRACE || s.payment() == PaymentStatus.FAILED) {
                return null;
            }
            long owed = s.lockedPricePesewas() != null ? s.lockedPricePesewas() : plan.price(s.interval());
            return new NextBilling(grace.nextRetryAt(), ChangeMath.charged(owed, cfg), plan.code(), s.interval().name(), "RETRY");
        }
        if (s.mode() != BillingMode.PAYSTACK || s.cancelAtPeriodEnd() || s.complimentary() || !s.lifecycle().live()) {
            return null;
        }
        long lock = s.lockedPricePesewas() != null ? s.lockedPricePesewas() : plan.price(s.interval());
        if (s.lifecycle() == LifecycleStatus.TRIALING) {
            if (s.trialEndsAt() == null) {
                return null;
            }
            return new NextBilling(sec(s.trialEndsAt()), ChangeMath.charged(lock, cfg), plan.code(), s.interval().name(), "TRIAL_CONVERSION");
        }
        if (s.periodEnd() == null) {
            return null;
        }
        // the change that applies at the renewal comes first (7.7), then the price change notice (6.4)
        CatalogPlan nextPlan = plan;
        BillingInterval nextInterval = s.interval();
        long price = lock;
        if (s.pendingPlanId() != null && s.pendingEffectiveAt() != null && !s.pendingEffectiveAt().isAfter(s.periodEnd())) {
            nextPlan = catalog.find(s.pendingPlanId()).orElse(plan);
            nextInterval = s.pendingInterval();
            price = nextPlan.price(nextInterval);
        } else if (notice.isPresent() && !notice.get().earliestEffectiveAt().isAfter(s.periodEnd())) {
            price = notice.get().newPricePesewas();
        }
        return new NextBilling(sec(s.periodEnd()), ChangeMath.charged(price, cfg), nextPlan.code(), nextInterval.name(), "RENEWAL");
    }

    private PendingChange pending(SubState s, BillingSettingsData cfg) {
        if (s.pendingPlanId() == null) {
            return null;
        }
        return pendingView(s);
    }

    public PendingChange pendingView(SubState s) {
        CatalogPlan p = catalog.find(s.pendingPlanId()).orElseThrow(() -> new IllegalStateException("the pending plan does not exist"));
        String kind = s.pendingPlanId() == s.planId() ? "INTERVAL_CHANGE" : "DOWNGRADE";
        return new PendingChange(kind, p.id(), p.code(), p.name(), s.pendingInterval().name(), sec(s.pendingEffectiveAt()), p.price(s.pendingInterval()));
    }

    /**
     * The grace block while PAST_DUE (9.1): the instant of the first failure and the grace end as STORED at that failure (a settings edit
     * does not move them), the next scheduled attempt and how many scheduled attempts are still to be made. An attempt already made
     * (scheduled, or one the member started) uses its slot; a charge in flight counts as made. {@code nextRetryAt} is null and
     * {@code retriesRemaining} 0 when no attempt is scheduled (retries used up, no card, grace over).
     */
    private Grace grace(long tenantId, SubState s, BillingSettingsData cfg, BillingEnvironment env) {
        if (s.lifecycle() != LifecycleStatus.PAST_DUE || s.graceEndsAt() == null) {
            return null;
        }
        Instant started = s.graceStartedAt() != null ? s.graceStartedAt() : s.graceEndsAt().minus(Duration.ofDays(Math.max(cfg.graceDays(), 0)));
        Instant next = null;
        int remaining = 0;
        Instant billed = s.periodEnd() != null ? s.periodEnd() : s.trialEndsAt();
        if (s.access() == AccessState.GRACE && s.payment() != PaymentStatus.FAILED && !s.retrySchedule().isEmpty() && billed != null) {
            int last = Math.max(1, payments.lastAttemptNo(tenantId, env, billed));
            remaining = Math.max(0, s.retrySchedule().size() - (last - 1));
            next = remaining > 0 ? s.nextRetryAt(last) : null;
        }
        return new Grace(sec(started), sec(s.graceEndsAt()), sec(next), remaining, "NO_CARD".equals(s.pastDueReason()) ? "NO_CARD" : "PAYMENT_FAILED");
    }

    private static Actions actions(SubState s, boolean enabled, boolean hasCard, boolean inFlight, LockReason lockReason) {
        String reason = lockReason == null ? null : lockReason.name();
        if (!enabled) {
            return new Actions(false, false, false, false, false, false, false, reason);
        }
        boolean paystack = s.mode() == BillingMode.PAYSTACK;
        boolean live = s.lifecycle().live();
        boolean canChange = paystack && (s.lifecycle() == LifecycleStatus.TRIALING || s.lifecycle() == LifecycleStatus.ACTIVE)
                && !s.complimentary() && !inFlight && s.payment() != PaymentStatus.PENDING;
        boolean canCancel = paystack && live && !s.cancelAtPeriodEnd() && !s.complimentary();
        boolean canReactivate = paystack && live && s.cancelAtPeriodEnd();
        boolean canRetry = s.lifecycle() == LifecycleStatus.PAST_DUE && hasCard && !inFlight && s.payment() != PaymentStatus.PENDING
                && paystack && !"NO_CARD".equals(s.pastDueReason());
        boolean canSubscribe = s.lifecycle().ended() || (!paystack && hasCard && s.lifecycle() != LifecycleStatus.AWAITING_PAYMENT);
        boolean canPayFirst = lockReason == LockReason.PAYMENT_REQUIRED && hasCard && !inFlight && s.payment() != PaymentStatus.PENDING;
        return new Actions(canChange, canCancel, canReactivate, true, canRetry, canSubscribe, canPayFirst, reason);
    }

    // ------------------------------------------------------------------------------------------------------------ banners

    private List<Banner> banners(long tenantId, SubState s, CatalogPlan plan, BillingSettingsData cfg, Card card, boolean hasCard, Grace grace,
                                 NextBilling next, Optional<PriceChangeNotices.Notice> notice, Instant now, Long inFlight, long lock,
                                 boolean locked) {
        List<Banner> out = new ArrayList<>();
        long owed = ChangeMath.charged(lock, cfg);
        if (locked) { // PLAN-07a / PLAN-08c (7.13): the store is LOCKED until its first payment: the frontend shows only the lock screen
            out.add(new Banner("FIRST_PAYMENT_REQUIRED", "CRITICAL", false, BannerParams.builder().amount(owed).cardOnFile(hasCard).build()));
        }
        if (s.access() == AccessState.READ_ONLY) {
            BannerParams.Builder b = BannerParams.builder();
            if (s.lifecycle() == LifecycleStatus.PAST_DUE && s.graceEndsAt() != null) {
                b.graceEndsAt(sec(s.graceEndsAt())).amount(owed);
            }
            out.add(new Banner("ACCESS_RESTRICTED", "CRITICAL", false, b.build()));
        }
        if (s.access() == AccessState.GRACE) {
            out.add(new Banner("PAYMENT_FAILED_GRACE", "WARNING", false, BannerParams.builder().graceEndsAt(sec(s.graceEndsAt()))
                    .nextRetryAt(grace == null ? null : grace.nextRetryAt()).amount(owed).build()));
        }
        if (s.payment() == PaymentStatus.PENDING) {
            long amount = inFlight == null ? owed : payments.findById(inFlight).map(p -> p.amountPesewas()).orElse(owed);
            out.add(new Banner("PAYMENT_PENDING", "INFO", false, BannerParams.builder().amount(amount).build()));
        }
        if (inFlight != null && payments.findById(inFlight).map(p -> p.flagged()).orElse(false)) {
            // a flagged payment is under review (billing.md 17.3): nothing for the member to do, the platform resolves it
            long amount = payments.findById(inFlight).map(p -> p.amountPesewas()).orElse(owed);
            out.add(new Banner("PAYMENT_UNDER_REVIEW", "INFO", false, BannerParams.builder().amount(amount).build()));
        }
        if (s.lifecycle() == LifecycleStatus.TRIALING && s.mode() == BillingMode.MANUAL && !hasCard && s.trialEndsAt() != null) {
            out.add(new Banner("TRIAL_NO_CARD", "WARNING", false, BannerParams.builder().trialEndsAt(sec(s.trialEndsAt()))
                    .daysLeft(daysLeft(s.trialEndsAt(), now)).cardOnFile(false).build()));
        }
        if (s.lifecycle() == LifecycleStatus.TRIALING && s.mode() == BillingMode.PAYSTACK && !s.cancelAtPeriodEnd() && s.trialEndsAt() != null
                && s.trialEndsAt().isAfter(now) && withinWindow(s.trialEndsAt(), now, cfg.trialReminderDaysBefore()) && next != null) {
            out.add(new Banner("TRIAL_ENDING", "INFO", true, BannerParams.builder().trialEndsAt(sec(s.trialEndsAt()))
                    .daysLeft(daysLeft(s.trialEndsAt(), now)).cardOnFile(hasCard).amount(next.amountPesewas()).build()));
        }
        if (card != null && card.expiringSoon()) {
            out.add(new Banner("CARD_EXPIRING", "WARNING", true, BannerParams.builder().card(card.expMonth(), card.expYear(), card.last4()).build()));
        }
        if (notice.isPresent()) {
            PriceChangeNotices.Notice n = notice.get();
            out.add(new Banner("PRICE_CHANGE_NOTICE", "INFO", true, BannerParams.builder().prices(n.oldPricePesewas(), n.newPricePesewas())
                    .effectiveAt(sec(expectedApplies(s, n))).build()));
        }
        if (s.cancelAtPeriodEnd() && s.lifecycle().live()) {
            out.add(new Banner("CANCELLATION_SCHEDULED", "INFO", true, BannerParams.builder().effectiveAt(sec(cancelEffectiveAt(s))).build()));
        }
        if (s.complimentary() && s.complimentaryUntil() != null && s.complimentaryUntil().isAfter(now)
                && withinWindow(s.complimentaryUntil(), now, cfg.renewalReminderDaysBefore())) {
            out.add(new Banner("COMPLIMENTARY_ENDING", "INFO", true, BannerParams.builder().endsAt(sec(s.complimentaryUntil())).build()));
        }
        jdbc.query("SELECT id, type FROM master.billing_documents WHERE tenant_id = ? AND issued_at > ? ORDER BY issued_at DESC, id DESC LIMIT 1",
                rs -> {
                    out.add(new Banner("INVOICE_AVAILABLE", "INFO", true, BannerParams.builder().document(rs.getLong(1), rs.getString(2)).build()));
                }, tenantId, java.sql.Timestamp.from(now.minus(INVOICE_BANNER_WINDOW)));
        return out.size() > 10 ? out.subList(0, 10) : out;
    }

    /** The first renewal on or after the notice's earliest effective instant (6.4): the "expected" application date shown to the member. */
    static Instant expectedApplies(SubState s, PriceChangeNotices.Notice n) {
        if (s.periodEnd() == null) {
            return n.earliestEffectiveAt();
        }
        Instant r = s.periodEnd();
        int guard = 0;
        long k = 1;
        while (r.isBefore(n.earliestEffectiveAt()) && guard++ < 1200) {
            k++;
            Instant anchor = s.periodStart() == null ? s.periodEnd() : s.periodStart();
            r = ChangeMath.periodEnd(anchor, s.interval(), (int) k);
        }
        return r;
    }

    static int daysLeft(Instant end, Instant now) {
        long seconds = Duration.between(now, end).getSeconds();
        return (int) Math.max(0, Math.floorDiv(seconds, 86400));
    }

    private static boolean withinWindow(Instant end, Instant now, List<Integer> daysBefore) {
        if (daysBefore == null || daysBefore.isEmpty()) {
            return false;
        }
        int max = Collections.max(daysBefore);
        return Duration.between(now, end).compareTo(Duration.ofDays(max)) <= 0;
    }
}
