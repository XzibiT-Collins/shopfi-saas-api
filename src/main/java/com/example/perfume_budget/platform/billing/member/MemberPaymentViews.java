package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.platform.billing.member.MemberViews.DocRef;
import com.example.perfume_budget.platform.billing.member.MemberViews.PaymentView;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Builds the member {@link PaymentView} of one payment row: the plan snapshot of the payment, the period, the refunded amount and
 * the documents issued for it. Filters by tenant IN SQL (S5): another tenant's id reads as missing. A failed or pending attempt
 * never carries a document (BR-04): documents exist only for a payment BILL-05 issued them for, and none is issued for a failure.
 */
@Component
public class MemberPaymentViews {

    private final JdbcTemplate jdbc;

    public MemberPaymentViews(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The view of payment {@code id} of {@code tenantId}; empty for a missing id and for another tenant's id. */
    public Optional<PaymentView> view(long tenantId, long id) {
        return jdbc.query("SELECT id, reference, purpose, status, amount_pesewas, currency, attempt_no, plan_code, plan_name, plan_interval, "
                + "period_start, period_end, created_at, paid_at, failure_code, "
                + "coalesce((SELECT sum(r.amount_pesewas) FROM master.billing_refunds r WHERE r.payment_id = p.id AND r.status = 'COMPLETED'), 0) "
                + "FROM master.billing_payments p WHERE p.id = ? AND p.tenant_id = ? AND p.purpose <> 'CARD_VERIFY'", (rs, i) -> {
            String status = rs.getString(4);
            return new PaymentView(rs.getLong(1), rs.getString(2), rs.getString(3), status, rs.getLong(5), rs.getString(6), rs.getInt(7),
                    rs.getString(8), rs.getString(9), rs.getString(10), instant(rs.getTimestamp(11)), instant(rs.getTimestamp(12)),
                    instant(rs.getTimestamp(13)), instant(rs.getTimestamp(14)), rs.getString(15), rs.getLong(16),
                    status.equals("SUCCESS") ? documents(tenantId, rs.getLong(1)) : List.of());
        }, id, tenantId).stream().findFirst();
    }

    private List<DocRef> documents(long tenantId, long paymentId) {
        return jdbc.query("SELECT id, type, number FROM master.billing_documents WHERE tenant_id = ? AND payment_id = ? ORDER BY id",
                (rs, i) -> new DocRef(rs.getLong(1), rs.getString(2), rs.getString(3)), tenantId, paymentId);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant().truncatedTo(ChronoUnit.SECONDS);
    }
}
