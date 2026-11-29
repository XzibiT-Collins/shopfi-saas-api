package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.platform.billing.documents.DocumentModels.DocumentRef;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.PaymentView;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.Row;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Reads of the billing documents and of the member billing history. Every member read filters {@code tenant_id} IN SQL (billing.md
 * 21 item 25), never after loading; the tenant id is always a parameter the caller took from the TenantContext.
 */
@Repository
public class DocumentStore {

    static final String SELECT = "SELECT d.id, d.type, d.number, d.tenant_id, d.tenant_slug, COALESCE(d.payment_id, a.payment_id), "
            + "d.adjustment_id, d.related_document_id, d.issued_at, d.period_start, d.period_end, d.plan_code, d.plan_name, d.plan_interval, "
            + "d.line_items::text, d.net_pesewas, d.tax_pesewas, d.total_pesewas, d.tax_rate_bps, d.tax_inclusive, d.tax_label, "
            + "d.business_snapshot::text, d.member_snapshot::text, p.reference, "
            + "EXISTS (SELECT 1 FROM master.billing_redactions r WHERE r.tenant_id = d.tenant_id) "
            + "FROM master.billing_documents d LEFT JOIN master.billing_adjustments a ON a.id = d.adjustment_id "
            + "LEFT JOIN master.billing_payments p ON p.id = COALESCE(d.payment_id, a.payment_id)";

    private final JdbcTemplate jdbc;

    public DocumentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5), (Long) rs.getObject(6),
                (Long) rs.getObject(7), (Long) rs.getObject(8), instant(rs, 9), instant(rs, 10), instant(rs, 11), rs.getString(12),
                rs.getString(13), rs.getString(14), rs.getString(15), rs.getLong(16), rs.getLong(17), rs.getLong(18),
                (Integer) rs.getObject(19), rs.getBoolean(20), rs.getString(21), rs.getString(22), rs.getString(23), rs.getString(24),
                rs.getBoolean(25));
    }

    static Instant instant(ResultSet rs, int i) throws SQLException {
        Timestamp t = rs.getTimestamp(i);
        return t == null ? null : t.toInstant();
    }

    /** One document of the tenant; empty for a missing id AND for another tenant's id (identical 404). */
    @Transactional(readOnly = true)
    public Optional<Row> findOfTenant(long tenantId, long id) {
        return jdbc.query(SELECT + " WHERE d.id = ? AND d.tenant_id = ?", (rs, i) -> row(rs), id, tenantId).stream().findFirst();
    }

    /** Platform lookup: any tenant. */
    @Transactional(readOnly = true)
    public Optional<Row> find(long id) {
        return jdbc.query(SELECT + " WHERE d.id = ?", (rs, i) -> row(rs), id).stream().findFirst();
    }

    @Transactional(readOnly = true)
    public Optional<Row> findByNumber(String number) {
        return jdbc.query(SELECT + " WHERE d.number = ?", (rs, i) -> row(rs), number).stream().findFirst();
    }

    public record Filter(Long tenantId, String tenantSlug, String type, String numberPrefix, Instant from, Instant to) {
    }

    @Transactional(readOnly = true)
    public DocumentModels.Page<Row> list(Filter f, int page, int size) {
        StringBuilder w = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (f.tenantId() != null) {
            w.append(" AND d.tenant_id = ?");
            args.add(f.tenantId());
        }
        if (f.tenantSlug() != null) {
            w.append(" AND d.tenant_slug = ?");
            args.add(f.tenantSlug());
        }
        if (f.type() != null) {
            w.append(" AND d.type = ?");
            args.add(f.type());
        }
        if (f.numberPrefix() != null) {
            // exact number or a prefix; the wildcard characters of the input are escaped (never an operator-chosen pattern)
            w.append(" AND d.number LIKE ? ESCAPE '\\'");
            args.add(f.numberPrefix().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (f.from() != null) {
            w.append(" AND d.issued_at >= ?");
            args.add(Timestamp.from(f.from()));
        }
        if (f.to() != null) {
            w.append(" AND d.issued_at < ?");
            args.add(Timestamp.from(f.to()));
        }
        Long total = jdbc.queryForObject("SELECT count(*) FROM master.billing_documents d" + w, Long.class, args.toArray());
        List<Object> a = new ArrayList<>(args);
        a.add(size);
        a.add((long) page * size);
        List<Row> items = jdbc.query(SELECT + w + " ORDER BY d.id DESC LIMIT ? OFFSET ?", (rs, i) -> row(rs), a.toArray());
        long t = total == null ? 0 : total;
        return new DocumentModels.Page<>(items, page, size, t, (int) Math.ceil(t / (double) size));
    }

    // ------------------------------------------------------------------------------------------ billing history (9.7)

    private static final String PAYMENT_SELECT = "SELECT p.id, p.reference, p.purpose, p.status, p.amount_pesewas, p.currency, p.attempt_no, "
            + "COALESCE(doc.plan_code, cur.code), COALESCE(doc.plan_name, cur.name), COALESCE(doc.plan_interval, cur.billing_interval), "
            + "p.period_start, p.period_end, p.created_at, p.paid_at, p.failure_code, "
            + "COALESCE((SELECT -sum(a.amount_pesewas) FROM master.billing_adjustments a WHERE a.payment_id = p.id AND a.type = 'REFUND'), 0) "
            + "FROM master.billing_payments p "
            + "LEFT JOIN LATERAL (SELECT d.plan_code, d.plan_name, d.plan_interval FROM master.billing_documents d "
            + "WHERE d.payment_id = p.id AND d.type = 'INVOICE') doc ON TRUE "
            + "LEFT JOIN LATERAL (SELECT pl.code, pl.name, ts.billing_interval FROM master.tenant_subscriptions ts "
            + "JOIN master.plans pl ON pl.id = ts.plan_id WHERE ts.tenant_id = p.tenant_id) cur ON TRUE";

    /** The charge attempts of ONE tenant, newest first; verification holds are not a sale and are never listed. */
    @Transactional(readOnly = true)
    public DocumentModels.Page<PaymentView> payments(long tenantId, int page, int size) {
        Long total = jdbc.queryForObject("SELECT count(*) FROM master.billing_payments p WHERE p.tenant_id = ? AND p.purpose <> 'CARD_VERIFY'",
                Long.class, tenantId);
        List<PaymentView> items = jdbc.query(PAYMENT_SELECT + " WHERE p.tenant_id = ? AND p.purpose <> 'CARD_VERIFY' ORDER BY p.id DESC LIMIT ? OFFSET ?",
                (rs, i) -> payment(rs), tenantId, size, (long) page * size);
        long t = total == null ? 0 : total;
        return new DocumentModels.Page<>(attachDocuments(items), page, size, t, (int) Math.ceil(t / (double) size));
    }

    @Transactional(readOnly = true)
    public Optional<PaymentView> payment(long tenantId, long id) {
        List<PaymentView> one = jdbc.query(PAYMENT_SELECT + " WHERE p.id = ? AND p.tenant_id = ? AND p.purpose <> 'CARD_VERIFY'",
                (rs, i) -> payment(rs), id, tenantId);
        return attachDocuments(one).stream().findFirst();
    }

    private static PaymentView payment(ResultSet rs) throws SQLException {
        return new PaymentView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getString(6), rs.getInt(7),
                rs.getString(8), rs.getString(9), rs.getString(10), sec(instant(rs, 11)), sec(instant(rs, 12)), sec(instant(rs, 13)),
                sec(instant(rs, 14)), rs.getString(15), rs.getLong(16), List.of());
    }

    static Instant sec(Instant i) {
        return i == null ? null : i.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    }

    /** Invoice and receipt references of each payment (a credit note belongs to its adjustment and is listed with the documents). */
    private List<PaymentView> attachDocuments(List<PaymentView> items) {
        if (items.isEmpty()) {
            return items;
        }
        Object[] ids = items.stream().map(PaymentView::id).toArray();
        java.util.Map<Long, List<DocumentRef>> byPayment = new java.util.HashMap<>();
        jdbc.query("SELECT payment_id, id, type, number FROM master.billing_documents WHERE payment_id IN (" + String.join(",", java.util.Collections.nCopies(ids.length, "?")) + ") ORDER BY id",
                rs -> {
                    byPayment.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new DocumentRef(rs.getLong(2), rs.getString(3), rs.getString(4)));
                }, ids);
        List<PaymentView> out = new ArrayList<>();
        for (PaymentView p : items) {
            out.add(new PaymentView(p.id(), p.reference(), p.purpose(), p.status(), p.amountPesewas(), p.currency(), p.attemptNo(), p.planCode(),
                    p.planName(), p.interval(), p.periodStart(), p.periodEnd(), p.createdAt(), p.paidAt(), p.failureCode(), p.refundedPesewas(),
                    byPayment.getOrDefault(p.id(), List.of())));
        }
        return out;
    }
}
