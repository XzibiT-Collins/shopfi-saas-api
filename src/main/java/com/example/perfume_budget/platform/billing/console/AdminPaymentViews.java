package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.member.MemberViews.DocRef;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * The console view of a charge attempt (billing.md 11.2, {@code AdminPaymentView}): environment, fees, verification, flags and the
 * refund arithmetic. {@code refundableRemaining} is {@code amount - refunded - pendingRefund} for a SUCCESS payment that is not a card
 * hold, inside {@code refundMaxDays} of {@code paidAt}, in the ACTIVE environment; 0 otherwise. Read only.
 */
@Component
public class AdminPaymentViews {

    static final String COLS = "p.id, p.tenant_id, p.reference, p.purpose, p.status, p.amount_pesewas, p.currency, p.attempt_no, p.environment, "
            + "p.plan_code, p.plan_interval, p.period_start, p.period_end, p.created_at, p.paid_at, p.verified_at, p.fees_pesewas, p.failure_code, "
            + "p.flagged, p.flag_reason, "
            + "coalesce((SELECT sum(r.amount_pesewas) FROM master.billing_refunds r WHERE r.payment_id = p.id AND r.status = 'COMPLETED'), 0) AS refunded, "
            + "coalesce((SELECT sum(r.amount_pesewas) FROM master.billing_refunds r WHERE r.payment_id = p.id AND r.status = 'PENDING'), 0) AS pending_refund";

    private final JdbcTemplate jdbc;
    private final BillingSettingsService settings;
    private final BillingClock clock;

    public AdminPaymentViews(JdbcTemplate jdbc, BillingSettingsService settings, BillingClock clock) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.clock = clock;
    }

    public Optional<ConsoleViews.AdminPayment> find(long id) {
        return list("WHERE p.id = ?", "p.id", 1, id).stream().findFirst();
    }

    /** The newest payments of a tenant (including card holds: the console shows them and refuses their refund by a coded 409). */
    public List<ConsoleViews.AdminPayment> ofTenant(long tenantId, int limit) {
        return list("WHERE p.tenant_id = ?", "p.id DESC", limit, tenantId);
    }

    private List<ConsoleViews.AdminPayment> list(String where, String order, int limit, Object arg) {
        BillingSettingsData cfg = settings.current();
        Instant now = clock.now();
        List<ConsoleViews.AdminPayment> rows = jdbc.query("SELECT " + COLS + " FROM master.billing_payments p " + where + " ORDER BY "
                + order + " LIMIT ?", (rs, i) -> map(rs, cfg, now), arg, limit);
        if (rows.isEmpty()) {
            return rows;
        }
        List<ConsoleViews.AdminPayment> out = new java.util.ArrayList<>();
        for (ConsoleViews.AdminPayment p : rows) {
            List<DocRef> docs = jdbc.query("SELECT id, type, number FROM master.billing_documents WHERE payment_id = ? ORDER BY id",
                    (rs, i) -> new DocRef(rs.getLong(1), rs.getString(2), rs.getString(3)), p.id());
            out.add(new ConsoleViews.AdminPayment(p.id(), p.reference(), p.purpose(), p.status(), p.amountPesewas(), p.currency(), p.attemptNo(),
                    p.environment(), p.planCode(), p.interval(), p.periodStart(), p.periodEnd(), p.createdAt(), p.paidAt(), p.verifiedAt(),
                    p.feesPesewas(), p.failureCode(), p.flagged(), p.flagReason(), p.refundedPesewas(), p.pendingRefundPesewas(),
                    p.refundableRemainingPesewas(), p.refundableUntil(), docs));
        }
        return out;
    }

    private ConsoleViews.AdminPayment map(ResultSet rs, BillingSettingsData cfg, Instant now) throws SQLException {
        String purpose = rs.getString("purpose");
        String status = rs.getString("status");
        String env = rs.getString("environment");
        long amount = rs.getLong("amount_pesewas");
        long refunded = rs.getLong("refunded");
        long pending = rs.getLong("pending_refund");
        Instant paidAt = inst(rs.getTimestamp("paid_at"));
        boolean refundable = status.equals("SUCCESS") && !purpose.equals("CARD_VERIFY") && paidAt != null && env.equals(cfg.activeEnvironment().name());
        Instant until = refundable ? paidAt.plus(Duration.ofDays(cfg.refundMaxDays())) : null;
        long remaining = refundable && !now.isAfter(until) ? Math.max(0, amount - refunded - pending) : 0;
        long fees = rs.getLong("fees_pesewas");
        Long feesBox = rs.wasNull() ? null : fees;
        return new ConsoleViews.AdminPayment(rs.getLong("id"), rs.getString("reference"), purpose, status, amount, rs.getString("currency"),
                rs.getInt("attempt_no"), env, rs.getString("plan_code"), rs.getString("plan_interval"), inst(rs.getTimestamp("period_start")),
                inst(rs.getTimestamp("period_end")), inst(rs.getTimestamp("created_at")), paidAt, inst(rs.getTimestamp("verified_at")), feesBox,
                rs.getString("failure_code"), rs.getBoolean("flagged"), rs.getString("flag_reason"), refunded, pending, remaining, until, List.of());
    }

    private static Instant inst(Timestamp t) {
        return t == null ? null : t.toInstant().truncatedTo(ChronoUnit.SECONDS);
    }
}
