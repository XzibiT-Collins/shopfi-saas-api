package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** JDBC access to the immutable payment ledger ({@code master.billing_payments}); the database triggers are the second line. */
@Repository
public class BillingPaymentRepository {

    private static final String COLS = "id, tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, "
            + "status, attempt_no, customer_email, flagged, created_at, period_start, period_end";

    private static final RowMapper<Payment> MAPPER = (rs, i) -> new Payment(rs.getLong("id"), rs.getLong("tenant_id"),
            rs.getString("tenant_slug"), rs.getString("tenant_owner_email"), BillingEnvironment.valueOf(rs.getString("environment")),
            rs.getString("reference"), rs.getString("purpose"), rs.getLong("amount_pesewas"), rs.getString("status"),
            rs.getInt("attempt_no"), rs.getString("customer_email"), rs.getBoolean("flagged"),
            rs.getTimestamp("created_at").toInstant(), instant(rs.getTimestamp("period_start")), instant(rs.getTimestamp("period_end")));

    private final JdbcTemplate jdbc;

    public BillingPaymentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    public Optional<Payment> find(BillingEnvironment env, String reference) {
        return jdbc.query("SELECT " + COLS + " FROM master.billing_payments WHERE environment = ? AND reference = ?", MAPPER,
                env.name(), reference).stream().findFirst();
    }

    public Optional<Payment> lock(BillingEnvironment env, String reference) {
        return jdbc.query("SELECT " + COLS + " FROM master.billing_payments WHERE environment = ? AND reference = ? FOR UPDATE", MAPPER,
                env.name(), reference).stream().findFirst();
    }

    public Optional<Payment> findById(long id) {
        return jdbc.query("SELECT " + COLS + " FROM master.billing_payments WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    /** Inserts the payment row BEFORE the Paystack call (S4). The unique indexes are the arbiter of a duplicate. */
    public long insertInitiated(long tenantId, String tenantSlug, String ownerEmail, BillingEnvironment env, String reference,
                                String purpose, long amountPesewas, int attemptNo, String customerEmail, Instant periodStart,
                                Instant periodEnd) {
        return insertInitiated(tenantId, tenantSlug, ownerEmail, env, reference, purpose, amountPesewas, attemptNo, customerEmail,
                periodStart, periodEnd, null);
    }

    /** As above with the plan snapshot of the payment (BILL-03; null for a card verification hold). */
    public long insertInitiated(long tenantId, String tenantSlug, String ownerEmail, BillingEnvironment env, String reference,
                                String purpose, long amountPesewas, int attemptNo, String customerEmail, Instant periodStart,
                                Instant periodEnd, PlanSnapshot plan) {
        Long id = jdbc.queryForObject("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, "
                        + "reference, purpose, amount_pesewas, attempt_no, customer_email, period_start, period_end, plan_id, plan_code, "
                        + "plan_name, plan_interval, plan_price_pesewas) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id", Long.class,
                tenantId, tenantSlug, ownerEmail, env.name(), reference, purpose, amountPesewas, attemptNo, customerEmail,
                periodStart == null ? null : Timestamp.from(periodStart), periodEnd == null ? null : Timestamp.from(periodEnd),
                plan == null ? null : plan.planId(), plan == null ? null : plan.code(), plan == null ? null : plan.name(),
                plan == null ? null : plan.interval().name(), plan == null ? null : plan.pricePesewas());
        return id == null ? -1 : id;
    }

    /** The plan snapshot of a payment; empty for a payment without one (a card hold, or a row from before BILL-03 that had no subscription). */
    public Optional<PlanSnapshot> snapshot(long paymentId) {
        return jdbc.query("SELECT plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas FROM master.billing_payments "
                        + "WHERE id = ? AND plan_id IS NOT NULL", (rs, i) -> new PlanSnapshot(rs.getLong(1), rs.getString(2), rs.getString(3),
                        com.example.perfume_budget.platform.billing.state.BillingInterval.valueOf(rs.getString(4)), rs.getLong(5)), paymentId)
                .stream().findFirst();
    }

    /** True when another payment of the tenant (not a card hold) is INITIATED or PENDING: at most one is, by the partial unique index. */
    public boolean otherInFlight(long tenantId, long exceptPaymentId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND id <> ? "
                + "AND status IN ('INITIATED','PENDING') AND purpose <> 'CARD_VERIFY'", Integer.class, tenantId, exceptPaymentId);
        return n != null && n > 0;
    }

    /** How many audit rows of {@code action} exist for the payment reference (the reconciliation counts its unknown-reference answers). */
    public long countAudit(String reference, String action) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM master.billing_audit_log WHERE reference = ? AND action = ?", Long.class, reference, action);
        return n == null ? 0 : n;
    }

    /** The in-flight payment of the tenant, if any (member reads: the id a client polls). */
    public Optional<Long> inFlightId(long tenantId) {
        return jdbc.queryForList("SELECT id FROM master.billing_payments WHERE tenant_id = ? AND status IN ('INITIATED','PENDING') "
                + "AND purpose <> 'CARD_VERIFY'", Long.class, tenantId).stream().findFirst();
    }

    public void markPending(long id) {
        jdbc.update("UPDATE master.billing_payments SET status = 'PENDING' WHERE id = ? AND status = 'INITIATED'", id);
    }

    /** Forward only (the trigger refuses anything else). Called only with VERIFIED provider data. */
    public void markSuccess(long id, long transactionId, Instant paidAt, Instant verifiedAt) {
        jdbc.update("UPDATE master.billing_payments SET status = 'SUCCESS', paystack_transaction_id = ?, paid_at = ?, verified_at = ?, "
                        + "failure_code = NULL WHERE id = ? AND status <> 'SUCCESS'", transactionId,
                paidAt == null ? null : Timestamp.from(paidAt), Timestamp.from(verifiedAt), id);
    }

    /** Never over a SUCCESS (the WHERE clause and the trigger both refuse). */
    public void markFailed(long id, String failureCode, Instant verifiedAt) {
        jdbc.update("UPDATE master.billing_payments SET status = 'FAILED', failure_code = ?, verified_at = ? "
                + "WHERE id = ? AND status IN ('INITIATED','PENDING','ABANDONED')", failureCode, Timestamp.from(verifiedAt), id);
    }

    /** @return 1 when the flag was set now, 0 when the row was already flagged (a flag is set once and never changed) */
    public int flag(long id, String reason) {
        return jdbc.update("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = ? WHERE id = ? AND flagged = FALSE", reason, id);
    }

    /** Payments stuck INITIATED / PENDING for longer than the threshold (reconciliation 13.1a). */
    public List<Payment> stuck(BillingEnvironment env, Instant olderThan, int limit) {
        return jdbc.query("SELECT " + COLS + " FROM master.billing_payments WHERE environment = ? AND status IN ('INITIATED','PENDING') "
                + "AND created_at < ? ORDER BY id LIMIT ?", MAPPER, env.name(), Timestamp.from(olderThan), limit);
    }

    public List<Payment> since(BillingEnvironment env, Instant from) {
        return jdbc.query("SELECT " + COLS + " FROM master.billing_payments WHERE environment = ? AND created_at >= ? ORDER BY id",
                MAPPER, env.name(), Timestamp.from(from));
    }
}
