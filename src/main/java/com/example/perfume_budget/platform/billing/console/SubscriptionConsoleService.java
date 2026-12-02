package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.exception.ResourceNotFoundException;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog.CatalogPlan;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.member.ChangeMath;
import com.example.perfume_budget.platform.billing.member.MemberSummaryService;
import com.example.perfume_budget.platform.billing.member.MemberViews;
import com.example.perfume_budget.platform.billing.member.PriceChangeNotices;
import com.example.perfume_budget.platform.billing.ops.BillingOpsService;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The read side of the platform billing console (billing.md 11.1, 11.2, 11.5): the filtered subscription list with its quick-filter
 * facets, the detail with the timeline, payments, documents, adjustments and the legal action set, and the merged history. Read only:
 * every write of the console goes through {@code SubscriptionStateService} or the ledger services. A response never carries an
 * authorization, a secret or a webhook body; the only e-mail is the owner e-mail the tenants console already shows.
 */
@Service
public class SubscriptionConsoleService {

    static final Pattern SLUG_SHAPE = Pattern.compile("^[a-z0-9-]{3,40}$");
    static final Set<String> LIFECYCLES = Set.of("TRIALING", "ACTIVE", "PAST_DUE", "CANCELED", "EXPIRED", "AWAITING_PAYMENT");
    static final Set<String> PAYMENTS = Set.of("NONE", "CURRENT", "PENDING", "RETRYING", "FAILED");
    static final Set<String> ACCESS = Set.of("FULL", "GRACE", "READ_ONLY", "LOCKED");
    /** Hours a non-flagged payment must have been in flight before the console may release it (billing.md 11.10). */
    public static final Duration MIN_RELEASE_AGE = Duration.ofHours(24);

    private static final Map<String, String> SORTS = Map.of("nextBillingAt", "s.next_billing_at", "trialEndsAt", "s.trial_ends_at",
            "currentPeriodEnd", "s.period_end", "slug", "t.slug", "updatedAt", "s.updated_at");

    private final JdbcTemplate jdbc;
    private final BillingSettingsService settings;
    private final BillingClock clock;
    private final BillingPlanCatalog catalog;
    private final AuthorizationStore authorizations;
    private final PriceChangeNotices notices;
    private final MemberSummaryService summaries;
    private final AdminPaymentViews paymentViews;
    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final BillingOpsService ops;

    public SubscriptionConsoleService(JdbcTemplate jdbc, BillingSettingsService settings, BillingClock clock, BillingPlanCatalog catalog,
                                      AuthorizationStore authorizations, PriceChangeNotices notices, MemberSummaryService summaries,
                                      AdminPaymentViews paymentViews, BillingPaymentRepository payments, SubscriptionRepository subscriptions,
                                      BillingOpsService ops) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.clock = clock;
        this.catalog = catalog;
        this.authorizations = authorizations;
        this.notices = notices;
        this.summaries = summaries;
        this.paymentViews = paymentViews;
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.ops = ops;
    }

    // ------------------------------------------------------------------------------------------------------------ list

    /** The validated query of {@code GET /subscriptions}. */
    private record Query(String where, List<Object> args, String sort, String direction, int page, int size, String environment) {
    }

    @Transactional(readOnly = true)
    public ConsoleViews.SubscriptionPage list(Map<String, String> p) {
        Map<String, String> errors = new LinkedHashMap<>();
        Instant now = clock.now();
        StringBuilder w = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        String search = p.get("search");
        if (search != null) {
            String q = search.strip();
            if (q.length() > 64) {
                errors.put("search", "must be at most 64 characters");
            } else if (!q.isEmpty()) {
                String like = "%" + q.toLowerCase(java.util.Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                w.append(" AND (lower(t.slug) LIKE ? ESCAPE '\\' OR lower(t.display_name) LIKE ? ESCAPE '\\' OR lower(t.owner_email) LIKE ? ESCAPE '\\')");
                args.add(like);
                args.add(like);
                args.add(like);
            }
        }
        enumList(p, "status", LIFECYCLES, "s.lifecycle_status", w, args, errors);
        enumList(p, "paymentStatus", PAYMENTS, "s.payment_status", w, args, errors);
        enumList(p, "accessState", ACCESS, "s.access_state", w, args, errors);
        Long planId = longParam(p, "planId", errors);
        if (planId != null) {
            w.append(" AND s.plan_id = ?");
            args.add(planId);
        }
        String interval = single(p, "interval", Set.of("MONTHLY", "ANNUAL"), errors);
        if (interval != null) {
            w.append(" AND s.billing_interval = ?");
            args.add(interval);
        }
        String mode = single(p, "billingMode", Set.of("PAYSTACK", "MANUAL"), errors);
        if (mode != null) {
            w.append(" AND s.billing_mode = ?");
            args.add(mode);
        }
        String env = single(p, "environment", Set.of("TEST", "LIVE"), errors);
        Boolean cancel = boolParam(p, "cancelAtPeriodEnd", errors);
        if (cancel != null) {
            w.append(" AND s.cancel_at_period_end = ?");
            args.add(cancel);
        }
        Boolean comp = boolParam(p, "complimentary", errors);
        if (comp != null) {
            w.append(" AND s.complimentary = ?");
            args.add(comp);
        }
        Boolean trialing = boolParam(p, "trialing", errors);
        if (trialing != null) {
            w.append(trialing ? " AND s.lifecycle_status = 'TRIALING'" : " AND s.lifecycle_status <> 'TRIALING'");
        }
        Integer trialDays = intParam(p, "trialEndsWithinDays", 1, 365, errors);
        if (trialDays != null) {
            w.append(" AND s.lifecycle_status = 'TRIALING' AND s.trial_ends_at <= ?");
            args.add(Timestamp.from(now.plus(Duration.ofDays(trialDays))));
        }
        Integer renewDays = intParam(p, "renewalsDueWithinDays", 1, 365, errors);
        if (renewDays != null) {
            w.append(" AND s.next_billing_at <= ? AND s.lifecycle_status IN ('TRIALING','ACTIVE','PAST_DUE') AND NOT s.complimentary");
            args.add(Timestamp.from(now.plus(Duration.ofDays(renewDays))));
        }
        Boolean failed = boolParam(p, "failedPayments", errors);
        if (failed != null) {
            // PLAN-07a: a store awaiting its first payment owes nothing yet: it has its own status and facet (AWAITING_PAYMENT)
            w.append(failed ? " AND s.payment_status IN ('RETRYING','FAILED') AND s.lifecycle_status <> 'AWAITING_PAYMENT'"
                    : " AND (s.payment_status NOT IN ('RETRYING','FAILED') OR s.lifecycle_status = 'AWAITING_PAYMENT')");
        }
        Boolean ended = boolParam(p, "ended", errors);
        if (ended != null) {
            w.append(ended ? " AND s.lifecycle_status IN ('CANCELED','EXPIRED')" : " AND s.lifecycle_status NOT IN ('CANCELED','EXPIRED')");
        }
        if (env != null) {
            w.append(" AND s.environment = ?");
            args.add(env);
        }
        String sort = p.get("sort") == null ? "nextBillingAt" : p.get("sort");
        if (!SORTS.containsKey(sort)) {
            errors.put("sort", "must be one of nextBillingAt, trialEndsAt, currentPeriodEnd, slug, updatedAt");
        }
        String direction = p.get("direction") == null ? "asc" : p.get("direction");
        if (!direction.equals("asc") && !direction.equals("desc")) {
            errors.put("direction", "must be asc or desc");
        }
        Integer page = intParam(p, "page", 0, 1_000_000, errors);
        Integer size = intParam(p, "size", 1, 100, errors);
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        int pg = page == null ? 0 : page;
        int sz = size == null ? 20 : size;
        String from = " FROM master.tenant_subscriptions s JOIN master.tenants t ON t.id = s.tenant_id JOIN master.plans pl ON pl.id = s.plan_id";
        Long total = jdbc.queryForObject("SELECT count(*)" + from + w, Long.class, args.toArray());
        List<Object> a = new ArrayList<>(args);
        a.add(sz);
        a.add((long) pg * sz);
        BillingSettingsData cfg = settings.current();
        List<ConsoleViews.SubscriptionRow> rows = jdbc.query("SELECT s.tenant_id, t.slug, t.display_name, t.owner_email, pl.id AS plan_id, pl.code, pl.name, "
                + "pl.monthly_price_pesewas, pl.annual_discount_percent, pl.active AS plan_active, pl.is_public, s.billing_interval, s.lifecycle_status, "
                + "s.cancel_at_period_end, s.complimentary, s.payment_status, s.access_state, s.billing_mode, s.environment, s.trial_ends_at, "
                + "s.period_end, s.next_billing_at, s.locked_price_pesewas, s.version, "
                + "EXISTS (SELECT 1 FROM master.billing_authorizations a WHERE a.tenant_id = s.tenant_id AND a.status = 'ACTIVE' AND a.is_default) AS card, "
                + "lp.status AS lp_status, lp.at AS lp_at, lp.amount AS lp_amount" + from
                + " LEFT JOIN LATERAL (SELECT bp.status, coalesce(bp.paid_at, bp.created_at) AS at, bp.amount_pesewas AS amount FROM master.billing_payments bp "
                + "WHERE bp.tenant_id = s.tenant_id AND bp.purpose <> 'CARD_VERIFY' ORDER BY bp.id DESC LIMIT 1) lp ON TRUE" + w
                + " ORDER BY " + SORTS.get(sort) + " " + direction.toUpperCase(java.util.Locale.ROOT) + " NULLS LAST, s.tenant_id ASC LIMIT ? OFFSET ?",
                (rs, i) -> row(rs, cfg), a.toArray());
        long t = total == null ? 0 : total;
        return new ConsoleViews.SubscriptionPage(rows, pg, sz, t, (int) Math.ceil(t / (double) sz), sort, direction, facets(env, now));
    }

    private ConsoleViews.SubscriptionRow row(ResultSet rs, BillingSettingsData cfg) throws SQLException {
        BillingInterval interval = BillingInterval.valueOf(rs.getString("billing_interval"));
        CatalogPlan plan = new CatalogPlan(rs.getLong("plan_id"), rs.getString("code"), rs.getString("name"), rs.getLong("monthly_price_pesewas"),
                rs.getInt("annual_discount_percent"), rs.getBoolean("plan_active"), rs.getBoolean("is_public"));
        String lifecycle = rs.getString("lifecycle_status");
        boolean comp = rs.getBoolean("complimentary");
        boolean cancel = rs.getBoolean("cancel_at_period_end");
        Instant next = inst(rs.getTimestamp("next_billing_at"));
        long locked = rs.getLong("locked_price_pesewas");
        long price = rs.wasNull() ? plan.price(interval) : locked;
        Long amount = rs.getString("billing_mode").equals("PAYSTACK") && !comp && !cancel && next != null
                && Set.of("TRIALING", "ACTIVE", "PAST_DUE").contains(lifecycle) ? ChangeMath.charged(price, cfg) : null;
        String lpStatus = rs.getString("lp_status");
        ConsoleViews.LastPayment last = lpStatus == null ? null
                : new ConsoleViews.LastPayment(lpStatus, inst(rs.getTimestamp("lp_at")), rs.getLong("lp_amount"));
        return new ConsoleViews.SubscriptionRow(new ConsoleViews.TenantRef(rs.getLong("tenant_id"), rs.getString("slug"), rs.getString("display_name"),
                rs.getString("owner_email")), new ConsoleViews.PlanCodeName(plan.code(), plan.name()), interval.name(),
                new MemberViews.State(lifecycle, cancel, comp, rs.getString("payment_status"), rs.getString("access_state")), rs.getString("billing_mode"),
                rs.getString("environment"), inst(rs.getTimestamp("trial_ends_at")), inst(rs.getTimestamp("period_end")), next, amount,
                rs.getBoolean("card"), last, rs.getInt("version"));
    }

    private Map<String, Long> facets(String environment, Instant now) {
        String where = environment == null ? "" : " WHERE s.environment = ?";
        Object[] args = environment == null ? new Object[]{Timestamp.from(now.plus(Duration.ofDays(7)))}
                : new Object[]{Timestamp.from(now.plus(Duration.ofDays(7))), environment};
        return jdbc.query("SELECT count(*) FILTER (WHERE s.lifecycle_status = 'TRIALING'), count(*) FILTER (WHERE s.lifecycle_status = 'ACTIVE'), "
                + "count(*) FILTER (WHERE s.lifecycle_status = 'PAST_DUE'), count(*) FILTER (WHERE s.lifecycle_status = 'CANCELED'), "
                + "count(*) FILTER (WHERE s.lifecycle_status = 'EXPIRED'), count(*) FILTER (WHERE s.complimentary), "
                + "count(*) FILTER (WHERE s.next_billing_at <= ? AND s.lifecycle_status IN ('TRIALING','ACTIVE','PAST_DUE') AND NOT s.complimentary), "
                + "count(*) FILTER (WHERE s.payment_status IN ('RETRYING','FAILED') AND s.lifecycle_status <> 'AWAITING_PAYMENT'), "
                + "count(*) FILTER (WHERE s.lifecycle_status = 'AWAITING_PAYMENT') FROM master.tenant_subscriptions s" + where, rs -> {
            Map<String, Long> m = new LinkedHashMap<>();
            rs.next();
            String[] keys = {"TRIALING", "ACTIVE", "PAST_DUE", "CANCELED", "EXPIRED", "COMPLIMENTARY", "RENEWALS_DUE_7D", "FAILED_PAYMENTS",
                    "AWAITING_PAYMENT"};
            for (int i = 0; i < keys.length; i++) {
                m.put(keys[i], rs.getLong(i + 1));
            }
            return m;
        }, args);
    }

    // ------------------------------------------------------------------------------------------------------------ detail

    /** One tenant of the console: id, slug, name and owner e-mail (a malformed and an unknown slug are the identical 404). */
    public ConsoleViews.TenantRef tenant(String slug) {
        if (slug == null || !SLUG_SHAPE.matcher(slug).matches()) {
            throw new ResourceNotFoundException("Tenant not found");
        }
        List<ConsoleViews.TenantRef> l = jdbc.query("SELECT id, slug, display_name, owner_email FROM master.tenants WHERE slug = ?",
                (rs, i) -> new ConsoleViews.TenantRef(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)), slug);
        if (l.isEmpty()) {
            throw new ResourceNotFoundException("Tenant not found");
        }
        return l.get(0);
    }

    @Transactional(readOnly = true)
    public ConsoleViews.SubscriptionDetail detail(String slug) {
        return detail(tenant(slug));
    }

    @Transactional(readOnly = true)
    public ConsoleViews.SubscriptionDetail detail(ConsoleViews.TenantRef t) {
        Instant now = clock.now();
        BillingSettingsData cfg = settings.current();
        SubState s = subscriptions.find(t.id()).orElseGet(() -> legacyState(t.id()));
        CatalogPlan plan = catalog.find(s.planId()).orElseThrow(() -> new IllegalStateException("the subscription's plan does not exist"));
        BillingEnvironment env = s.environment() != null ? BillingEnvironment.valueOf(s.environment()) : cfg.activeEnvironment();
        Optional<AuthorizationStore.CardView> card = authorizations.defaultCard(t.id(), env);
        long lock = s.lockedPricePesewas() != null ? s.lockedPricePesewas() : plan.price(s.interval());
        ConsoleViews.LockedPrices prices = new ConsoleViews.LockedPrices(
                s.interval() == BillingInterval.MONTHLY ? lock : plan.price(BillingInterval.MONTHLY),
                s.interval() == BillingInterval.ANNUAL ? lock : plan.price(BillingInterval.ANNUAL));
        Optional<PriceChangeNotices.Notice> notice = notices.find(t.id());
        List<ConsoleViews.AdminPayment> pays = paymentViews.ofTenant(t.id(), 50);
        Long releasable = releasable(t.id(), now).map(Payment::id).orElse(null); // BILL-07c AC7: the RELEASE_PAYMENT target
        return new ConsoleViews.SubscriptionDetail(t, new MemberViews.PlanRef(plan.id(), plan.code(), plan.name(), plan.monthlyPricePesewas(),
                plan.annualPricePesewas()), s.interval().name(),
                new MemberViews.State(s.lifecycle().name(), s.cancelAtPeriodEnd(), s.complimentary(), s.payment().name(), s.access().name()),
                s.mode().name(), s.environment(), s.manualRestriction(),
                AdminActions.allowed(s, releasable != null).stream().map(Enum::name).toList(), releasable, sec(s.trialEndsAt()),
                s.periodStart() == null || s.periodEnd() == null ? null : new MemberViews.Period(sec(s.periodStart()), sec(s.periodEnd())),
                sec(s.anchorAt()), sec(s.nextBillingAt()), prices, grace(s, env), s.pendingPlanId() == null ? null : summaries.pendingView(s),
                notice.map(n -> new MemberViews.PriceChange(n.oldPricePesewas(), n.newPricePesewas(), sec(n.notifiedAt()),
                        sec(n.earliestEffectiveAt()), n.interval().name())).orElse(null),
                s.complimentary() ? complimentaryInfo(t.id(), plan, s) : null,
                card.map(c -> MemberSummaryService.card(c, now)).orElse(null), s.version(), timeline(t.id()), pays, documents(t.id()),
                adjustments(t.id()), ops.audit(t.slug(), null, null, null, 0, 20).items());
    }

    /** A tenant without a subscription row: the legacy projection (billing.md 11.2). */
    public SubState legacyState(long tenantId) {
        Map<String, Object> t = jdbc.queryForMap("SELECT plan_id, subscription_status, trial_ends_at FROM master.tenants WHERE id = ?", tenantId);
        String status = String.valueOf(t.get("subscription_status"));
        LifecycleStatus l = switch (status) {
            case "CANCELED" -> LifecycleStatus.CANCELED;
            case "ACTIVE", "PAST_DUE" -> LifecycleStatus.ACTIVE;
            default -> LifecycleStatus.TRIALING;
        };
        Object trial = t.get("trial_ends_at");
        return new SubState(tenantId, ((Number) t.get("plan_id")).longValue(), BillingInterval.MONTHLY, l, false, false, null, PaymentStatus.NONE,
                l == LifecycleStatus.CANCELED ? AccessState.READ_ONLY : AccessState.FULL, BillingMode.MANUAL, false, null, null, null, null,
                trial == null ? null : ((Timestamp) trial).toInstant(), null, null, null, null, 0, null, null, null, null, null, List.of(), 0);
    }

    private ConsoleViews.Grace grace(SubState s, BillingEnvironment env) {
        if (s.lifecycle() != LifecycleStatus.PAST_DUE || s.graceEndsAt() == null) {
            return null;
        }
        Instant started = s.graceStartedAt() != null ? s.graceStartedAt() : s.graceEndsAt();
        Instant billed = s.periodEnd() != null ? s.periodEnd() : s.trialEndsAt();
        int last = billed == null ? 0 : payments.lastAttemptNo(s.tenantId(), env, billed);
        List<ConsoleViews.RetryAttempt> schedule = new ArrayList<>();
        for (int i = 0; i < s.retrySchedule().size() && i < 6; i++) {
            int attempt = i + 2;
            String status = attempt <= last ? "DONE" : s.access() == AccessState.GRACE ? "SCHEDULED" : "SKIPPED";
            schedule.add(new ConsoleViews.RetryAttempt(attempt, sec(s.retrySchedule().get(i)), status));
        }
        return new ConsoleViews.Grace(sec(started), sec(s.graceEndsAt()), "NO_CARD".equals(s.pastDueReason()) ? "NO_CARD" : "PAYMENT_FAILED", schedule);
    }

    private ConsoleViews.ComplimentaryInfo complimentaryInfo(long tenantId, CatalogPlan plan, SubState s) {
        return jdbc.query("SELECT occurred_at, reason, actor_email FROM master.billing_audit_log WHERE tenant_id = ? AND action = 'COMPLIMENTARY_GRANTED' "
                        + "ORDER BY id DESC LIMIT 1", (rs, i) -> new ConsoleViews.ComplimentaryInfo(plan.code(), sec(rs.getTimestamp(1).toInstant()),
                        sec(s.complimentaryUntil()), rs.getString(2), rs.getString(3)), tenantId).stream().findFirst()
                .orElseGet(() -> { // a complimentary row written outside the console (no grant audit row): the row's own time, no grantor
                    Timestamp since = jdbc.queryForObject("SELECT updated_at FROM master.tenant_subscriptions WHERE tenant_id = ?", Timestamp.class, tenantId);
                    return new ConsoleViews.ComplimentaryInfo(plan.code(), sec(since.toInstant()), sec(s.complimentaryUntil()), "complimentary plan", "unknown@shopfi.invalid");
                });
    }

    private List<ConsoleViews.Transition> timeline(long tenantId) {
        return jdbc.query("SELECT at, event, from_state::text, to_state::text, actor_type, reference FROM master.billing_subscription_transitions "
                + "WHERE tenant_id = ? ORDER BY id DESC LIMIT 50", (rs, i) -> new ConsoleViews.Transition(sec(rs.getTimestamp(1).toInstant()), rs.getString(2),
                state(rs.getString(3)), state(rs.getString(4)), rs.getString(5), rs.getString(6)), tenantId);
    }

    private static MemberViews.State state(String json) {
        if (json == null) {
            return null;
        }
        var n = com.example.perfume_budget.platform.billing.audit.BillingAuditService.parse(json);
        return new MemberViews.State(n.get("lifecycleStatus").asText(), n.get("cancelAtPeriodEnd").asBoolean(), n.get("complimentary").asBoolean(),
                n.get("paymentStatus").asText(), n.get("accessState").asText());
    }

    private List<MemberViews.DocRef> documents(long tenantId) {
        return jdbc.query("SELECT id, type, number FROM master.billing_documents WHERE tenant_id = ? ORDER BY issued_at DESC, id DESC LIMIT 100",
                (rs, i) -> new MemberViews.DocRef(rs.getLong(1), rs.getString(2), rs.getString(3)), tenantId);
    }

    private List<ConsoleViews.Adjustment> adjustments(long tenantId) {
        return jdbc.query("SELECT id, type, amount_pesewas, payment_id, reason, actor_email, created_at FROM master.billing_adjustments "
                + "WHERE tenant_id = ? ORDER BY id DESC LIMIT 50", (rs, i) -> {
            long pid = rs.getLong(4);
            return new ConsoleViews.Adjustment(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.wasNull() ? null : pid, rs.getString(5),
                    rs.getString(6), sec(rs.getTimestamp(7).toInstant()));
        }, tenantId);
    }

    /**
     * The in-flight payment of the tenant that the console may release (billing.md 11.10): FLAGGED (a verified mismatch, never touched by any
     * job), or a charge kept in flight for at least {@link #MIN_RELEASE_AGE} (a pending charge Paystack never completes, the
     * {@code grace-expiry-forced} case). A younger unflagged charge is still the jobs' to resolve.
     */
    public Optional<Payment> releasable(long tenantId, Instant now) {
        return payments.inFlightId(tenantId).flatMap(payments::findById).filter(p -> releasable(p, now));
    }

    public static boolean releasable(Payment p, Instant now) {
        return p.inFlight() && !p.purpose().equals("CARD_VERIFY") && (p.flagged() || !now.isBefore(p.createdAt().plus(MIN_RELEASE_AGE)));
    }

    // ------------------------------------------------------------------------------------------------------------ history

    @Transactional(readOnly = true)
    public ConsoleViews.HistoryPage history(String slug, Integer page, Integer size) {
        ConsoleViews.TenantRef t = tenant(slug);
        Map<String, String> errors = new LinkedHashMap<>();
        if (page != null && (page < 0 || page > 1_000_000)) {
            errors.put("page", "must be between 0 and 1000000");
        }
        if (size != null && (size < 1 || size > 100)) {
            errors.put("size", "must be between 1 and 100");
        }
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        int pg = page == null ? 0 : page;
        int sz = size == null ? 20 : size;
        String union = "(SELECT coalesce(p.paid_at, p.created_at) AS at, 'PAYMENT' AS kind, 'PAYMENT_' || p.status AS summary, p.reference AS reference, "
                + "p.amount_pesewas AS amount, p.id AS id, 3 AS ord FROM master.billing_payments p WHERE p.tenant_id = ? AND p.purpose <> 'CARD_VERIFY' "
                + "UNION ALL SELECT a.created_at, 'ADJUSTMENT', CASE a.type WHEN 'REFUND' THEN 'REFUND_COMPLETED' ELSE a.type || '_RECORDED' END, "
                + "p.reference, a.amount_pesewas, a.id, 2 FROM master.billing_adjustments a LEFT JOIN master.billing_payments p ON p.id = a.payment_id WHERE a.tenant_id = ? "
                + "UNION ALL SELECT d.issued_at, 'DOCUMENT', d.type || '_ISSUED', coalesce(p.reference, p2.reference), "
                + "d.total_pesewas, d.id, 1 FROM master.billing_documents d "
                + "LEFT JOIN master.billing_payments p ON p.id = d.payment_id LEFT JOIN master.billing_adjustments a2 ON a2.id = d.adjustment_id "
                + "LEFT JOIN master.billing_payments p2 ON p2.id = a2.payment_id WHERE d.tenant_id = ? "
                + "UNION ALL SELECT x.at, 'TRANSITION', x.event, x.reference, CAST(NULL AS BIGINT), CAST(NULL AS BIGINT), 4 FROM master.billing_subscription_transitions x WHERE x.tenant_id = ? "
                + "UNION ALL SELECT r.created_at, 'REFUND', 'REFUND_' || r.status, p.reference, r.amount_pesewas, r.id, 2 FROM master.billing_refunds r "
                + "JOIN master.billing_payments p ON p.id = r.payment_id WHERE r.tenant_id = ? AND r.status <> 'COMPLETED') h";
        Object[] four = {t.id(), t.id(), t.id(), t.id(), t.id()};
        Long total = jdbc.queryForObject("SELECT count(*) FROM " + union, Long.class, four);
        List<Object> a = new ArrayList<>(List.of(four));
        a.add(sz);
        a.add((long) pg * sz);
        List<ConsoleViews.HistoryItem> items = jdbc.query("SELECT at, kind, summary, reference, amount, id FROM " + union
                + " ORDER BY at DESC, ord, id DESC NULLS LAST LIMIT ? OFFSET ?", (rs, i) -> {
            long amount = rs.getLong(5);
            Long amountBox = rs.wasNull() ? null : amount;
            long id = rs.getLong(6);
            return new ConsoleViews.HistoryItem(sec(rs.getTimestamp(1).toInstant()), rs.getString(2), rs.getString(3), rs.getString(4), amountBox,
                    rs.wasNull() ? null : id);
        }, a.toArray());
        long tot = total == null ? 0 : total;
        return new ConsoleViews.HistoryPage(items, pg, sz, tot, (int) Math.ceil(tot / (double) sz));
    }

    // ------------------------------------------------------------------------------------------------------------ parameters

    private static void enumList(Map<String, String> p, String name, Set<String> allowed, String column, StringBuilder w, List<Object> args,
                                 Map<String, String> errors) {
        String v = p.get(name);
        if (v == null) {
            return;
        }
        List<String> vals = new ArrayList<>();
        for (String x : v.split(",", -1)) {
            String t = x.strip();
            if (!allowed.contains(t)) {
                errors.put(name, "must be a comma separated list of " + String.join(", ", allowed.stream().sorted().toList()));
                return;
            }
            vals.add(t);
        }
        w.append(" AND ").append(column).append(" IN (").append(String.join(",", java.util.Collections.nCopies(vals.size(), "?"))).append(")");
        args.addAll(vals);
    }

    private static String single(Map<String, String> p, String name, Set<String> allowed, Map<String, String> errors) {
        String v = p.get(name);
        if (v == null) {
            return null;
        }
        if (!allowed.contains(v)) {
            errors.put(name, "must be one of " + String.join(", ", allowed.stream().sorted().toList()));
            return null;
        }
        return v;
    }

    private static Boolean boolParam(Map<String, String> p, String name, Map<String, String> errors) {
        String v = p.get(name);
        if (v == null) {
            return null;
        }
        if (v.equals("true")) {
            return true;
        }
        if (v.equals("false")) {
            return false;
        }
        errors.put(name, "must be true or false");
        return null;
    }

    private static Long longParam(Map<String, String> p, String name, Map<String, String> errors) {
        String v = p.get(name);
        if (v == null) {
            return null;
        }
        try {
            long l = Long.parseLong(v);
            if (l < 1) {
                throw new NumberFormatException();
            }
            return l;
        } catch (NumberFormatException e) {
            errors.put(name, "must be a positive whole number");
            return null;
        }
    }

    private static Integer intParam(Map<String, String> p, String name, int min, int max, Map<String, String> errors) {
        String v = p.get(name);
        if (v == null) {
            return null;
        }
        try {
            int i = Integer.parseInt(v);
            if (i < min || i > max) {
                throw new NumberFormatException();
            }
            return i;
        } catch (NumberFormatException e) {
            errors.put(name, "must be a whole number between " + min + " and " + max);
            return null;
        }
    }

    private static Instant inst(Timestamp t) {
        return t == null ? null : t.toInstant().truncatedTo(ChronoUnit.SECONDS);
    }

    private static Instant sec(Instant i) {
        return i == null ? null : i.truncatedTo(ChronoUnit.SECONDS);
    }
}
