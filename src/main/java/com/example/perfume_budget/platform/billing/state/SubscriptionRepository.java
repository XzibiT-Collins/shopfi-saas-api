package com.example.perfume_budget.platform.billing.state;

import com.example.perfume_budget.entitlement.AccessState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * JDBC access to {@code master.tenant_subscriptions}. PACKAGE-PRIVATE writes: only {@link SubscriptionStateService}
 * (same package) may call {@link #insert} / {@link #update} (the sole-writer scan test enforces it for the whole code base).
 */
@Repository
public class SubscriptionRepository {

    private static final String COLS = "tenant_id, plan_id, billing_interval, lifecycle_status, cancel_at_period_end, complimentary, "
            + "complimentary_until, payment_status, access_state, billing_mode, manual_restriction, past_due_reason, environment, "
            + "period_start, period_end, trial_ends_at, locked_price_pesewas, pending_plan_id, pending_interval, pending_effective_at, "
            + "change_sequence, grace_ends_at, next_billing_at, authorization_reference, anchor_at, grace_started_at, retry_schedule, version";

    private static final RowMapper<SubState> MAPPER = SubscriptionRepository::map;

    private final JdbcTemplate jdbc;

    public SubscriptionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<SubState> find(long tenantId) {
        return jdbc.query("SELECT " + COLS + " FROM master.tenant_subscriptions WHERE tenant_id = ?", MAPPER, tenantId).stream().findFirst();
    }

    /** {@code SELECT ... FOR UPDATE}: the per-subscription mutual exclusion of every billing operation (AC4). */
    public Optional<SubState> lock(long tenantId) {
        return jdbc.query("SELECT " + COLS + " FROM master.tenant_subscriptions WHERE tenant_id = ? FOR UPDATE", MAPPER, tenantId)
                .stream().findFirst();
    }

    /** Jobs: lock without waiting; absent when another worker holds the row. */
    public Optional<SubState> lockSkipLocked(long tenantId) {
        return jdbc.query("SELECT " + COLS + " FROM master.tenant_subscriptions WHERE tenant_id = ? FOR UPDATE SKIP LOCKED", MAPPER, tenantId)
                .stream().findFirst();
    }

    void insert(SubState s) {
        jdbc.update("INSERT INTO master.tenant_subscriptions (" + COLS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                args(s, 0));
    }

    /** Returns the new version. */
    int update(SubState s) {
        int next = s.version() + 1;
        jdbc.update("UPDATE master.tenant_subscriptions SET plan_id=?, billing_interval=?, lifecycle_status=?, cancel_at_period_end=?, "
                        + "complimentary=?, complimentary_until=?, payment_status=?, access_state=?, billing_mode=?, manual_restriction=?, "
                        + "past_due_reason=?, environment=?, period_start=?, period_end=?, trial_ends_at=?, locked_price_pesewas=?, "
                        + "pending_plan_id=?, pending_interval=?, pending_effective_at=?, change_sequence=?, grace_ends_at=?, "
                        + "next_billing_at=?, authorization_reference=?, anchor_at=?, grace_started_at=?, retry_schedule=?, version=?, updated_at=now() WHERE tenant_id=?",
                s.planId(), s.interval().name(), s.lifecycle().name(), s.cancelAtPeriodEnd(), s.complimentary(), ts(s.complimentaryUntil()),
                s.payment().name(), s.access().name(), s.mode().name(), s.manualRestriction(), s.pastDueReason(), s.environment(),
                ts(s.periodStart()), ts(s.periodEnd()), ts(s.trialEndsAt()), s.lockedPricePesewas(), s.pendingPlanId(),
                s.pendingInterval() == null ? null : s.pendingInterval().name(), ts(s.pendingEffectiveAt()), s.changeSequence(),
                ts(s.graceEndsAt()), ts(s.nextBillingAt()), s.authorizationReference(), ts(s.anchorAt()), ts(s.graceStartedAt()),
                scheduleText(s.retrySchedule()), next, s.tenantId());
        return next;
    }

    /** Count of subscriptions the platform bills (billing mode PAYSTACK, live lifecycle): the "affected" number of the health block. */
    public int countBillingManagedLive() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM master.tenant_subscriptions WHERE billing_mode = 'PAYSTACK' "
                + "AND lifecycle_status IN ('TRIALING','ACTIVE','PAST_DUE')", Integer.class);
        return n == null ? 0 : n;
    }

    public List<Long> idsPaystackManaged() {
        return jdbc.queryForList("SELECT tenant_id FROM master.tenant_subscriptions WHERE billing_mode = 'PAYSTACK'", Long.class);
    }

    private static Object[] args(SubState s, int version) {
        return new Object[]{s.tenantId(), s.planId(), s.interval().name(), s.lifecycle().name(), s.cancelAtPeriodEnd(), s.complimentary(),
                ts(s.complimentaryUntil()), s.payment().name(), s.access().name(), s.mode().name(), s.manualRestriction(),
                s.pastDueReason(), s.environment(), ts(s.periodStart()), ts(s.periodEnd()), ts(s.trialEndsAt()), s.lockedPricePesewas(),
                s.pendingPlanId(), s.pendingInterval() == null ? null : s.pendingInterval().name(), ts(s.pendingEffectiveAt()),
                s.changeSequence(), ts(s.graceEndsAt()), ts(s.nextBillingAt()), s.authorizationReference(), ts(s.anchorAt()),
                ts(s.graceStartedAt()), scheduleText(s.retrySchedule()), version};
    }

    /** The retry schedule is stored as comma separated ISO-8601 UTC instants (attempts 2..n); null when empty. */
    static String scheduleText(List<Instant> schedule) {
        return schedule == null || schedule.isEmpty() ? null : schedule.stream().map(Instant::toString).collect(java.util.stream.Collectors.joining(","));
    }

    static List<Instant> parseSchedule(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(text.split(",")).map(Instant::parse).toList();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant inst(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static SubState map(ResultSet rs, int row) throws SQLException {
        String pi = rs.getString("pending_interval");
        long locked = rs.getLong("locked_price_pesewas");
        Long lockedBox = rs.wasNull() ? null : locked;
        long pending = rs.getLong("pending_plan_id");
        Long pendingBox = rs.wasNull() ? null : pending;
        return new SubState(rs.getLong("tenant_id"), rs.getLong("plan_id"), BillingInterval.valueOf(rs.getString("billing_interval")),
                LifecycleStatus.valueOf(rs.getString("lifecycle_status")), rs.getBoolean("cancel_at_period_end"),
                rs.getBoolean("complimentary"), inst(rs, "complimentary_until"), PaymentStatus.valueOf(rs.getString("payment_status")),
                AccessState.valueOf(rs.getString("access_state")), BillingMode.valueOf(rs.getString("billing_mode")),
                rs.getBoolean("manual_restriction"), rs.getString("past_due_reason"), rs.getString("environment"),
                inst(rs, "period_start"), inst(rs, "period_end"), inst(rs, "trial_ends_at"), lockedBox, pendingBox,
                pi == null ? null : BillingInterval.valueOf(pi), inst(rs, "pending_effective_at"), rs.getInt("change_sequence"),
                inst(rs, "grace_ends_at"), inst(rs, "next_billing_at"), rs.getString("authorization_reference"), inst(rs, "anchor_at"),
                inst(rs, "grace_started_at"), parseSchedule(rs.getString("retry_schedule")), rs.getInt("version"));
    }
}
