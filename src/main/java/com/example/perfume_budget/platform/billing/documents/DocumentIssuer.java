package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.LineItem;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.settings.NextNumberSource.DocumentType;
import com.example.perfume_budget.tenancy.TenantLinkBuilder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Issues the billing documents (billing.md 10.1). The TRIGGER is a direct call from the ledger apply services
 * ({@code PaymentApplyService} after a verified success, {@code RefundApplyService} after a completed refund): it is {@code MANDATORY},
 * so it runs in the SAME transaction as the ledger change (rolled back together), after the payment settled. (A plain
 * {@code @EventListener} is not allowed for application events, EVT-01; an after-commit listener could not share the transaction.)
 * It is called once per state change and is idempotent on top of that: it locks the payment row, looks for the documents that already exist and only then takes
 * numbers, so a replay, a second worker or a retried event issues nothing and burns no number (the unique indexes
 * {@code (payment_id, type)} and {@code adjustment_id} are the last line, never the mechanism: an insert that conflicts would waste a
 * counter value and leave a gap).
 *
 * <p>Never issued: a payment that is not SUCCESS, a {@code CARD_VERIFY} hold, a zero amount. A MANUAL or complimentary subscription has
 * no charge, hence no payment event, hence no document.
 */
@Service
@NotPlanGated(reason = "master-scope billing ledger code: issues documents from payment events; never a gated service")
public class DocumentIssuer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    private record PaymentRow(long id, long tenantId, String tenantSlug, String ownerEmail, String reference, String purpose, long amount,
                              String status, Instant periodStart, Instant periodEnd, Instant paidAt, Instant createdAt) {
    }

    private record PlanSnapshot(String code, String name, String interval, Instant periodStart, Instant periodEnd) {
    }

    private record InvoiceRow(long id, String number, long net, long tax, long total, Integer rateBps, boolean inclusive, String taxLabel,
                              String planCode, String planName, String planInterval, Instant periodStart, Instant periodEnd) {
    }

    private final JdbcTemplate jdbc;
    private final BillingDocumentNumbers numbers;
    private final BillingSettingsService settings;
    private final BillingClock clock;
    private final BillingOutboxService outbox;
    private final TenantLinkBuilder links;
    private final MeterRegistry meters;
    private final BillingAuditService audit;

    public DocumentIssuer(JdbcTemplate jdbc, BillingDocumentNumbers numbers, BillingSettingsService settings, BillingClock clock,
                          BillingOutboxService outbox, TenantLinkBuilder links, MeterRegistry meters, BillingAuditService audit) {
        this.audit = audit;

        this.jdbc = jdbc;
        this.numbers = numbers;
        this.settings = settings;
        this.clock = clock;
        this.outbox = outbox;
        this.links = links;
        this.meters = meters;
    }

    // ------------------------------------------------------------------------------------------ invoice + receipt

    /** Issues the invoice and the receipt of a SUCCESS payment that has none yet; returns the ids issued by THIS call (empty on a replay). */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Long> issueForPayment(long paymentId) {
        List<PaymentRow> rows = jdbc.query("SELECT id, tenant_id, tenant_slug, tenant_owner_email, reference, purpose, amount_pesewas, status, "
                        + "period_start, period_end, paid_at, created_at FROM master.billing_payments WHERE id = ? FOR UPDATE",
                (rs, i) -> new PaymentRow(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                        rs.getLong(7), rs.getString(8), DocumentStore.instant(rs, 9), DocumentStore.instant(rs, 10), DocumentStore.instant(rs, 11),
                        DocumentStore.instant(rs, 12)), paymentId);
        if (rows.isEmpty()) {
            return List.of();
        }
        PaymentRow p = rows.get(0);
        if (!p.status().equals("SUCCESS") || p.purpose().equals("CARD_VERIFY") || p.amount() <= 0) {
            return List.of();
        }
        List<String> existing = jdbc.queryForList("SELECT type FROM master.billing_documents WHERE payment_id = ?", String.class, p.id());
        List<DocumentType> missing = new ArrayList<>();
        for (DocumentType t : List.of(DocumentType.INVOICE, DocumentType.RECEIPT)) {
            if (!existing.contains(t.name())) {
                missing.add(t);
            }
        }
        if (missing.isEmpty()) {
            return List.of();
        }
        BillingSettingsData cfg = settings.current();
        Instant now = clock.now().truncatedTo(ChronoUnit.SECONDS);
        int year = now.atZone(ZoneOffset.UTC).getYear();
        PlanSnapshot plan = paymentPlan(p).orElseGet(() -> plan(p.tenantId()));
        Integer rate = cfg.taxRateBps() != null && cfg.taxRateBps() > 0 ? cfg.taxRateBps() : null;
        DocumentMath.Split split = DocumentMath.split(p.amount(), rate);
        String taxLabel = rate == null ? null : (cfg.taxLabel() == null || cfg.taxLabel().isBlank() ? "Tax" : cfg.taxLabel().strip());
        String oldPlan = p.purpose().equals("UPGRADE") ? previousPlanName(p.tenantId(), plan.name()) : null;
        Instant periodStart = p.periodStart() != null ? p.periodStart() : plan.periodStart();
        Instant periodEnd = p.periodEnd() != null ? p.periodEnd() : plan.periodEnd();
        List<LineItem> items = List.of(new LineItem(description(p, plan, oldPlan, periodStart, periodEnd), 1, split.net(), split.net()));
        String business = businessSnapshot(cfg);
        String member = memberSnapshot(p.tenantId(), p.ownerEmail());
        List<Long> issued = new ArrayList<>();
        for (DocumentType t : missing) {
            String format = t == DocumentType.INVOICE ? cfg.invoiceNumberFormat() : cfg.receiptNumberFormat();
            Numbered n = insertNumbered(t, year, format, p.tenantId(), p.tenantSlug(), p.reference(),
                    number -> insert(t.name(), number, p.tenantId(), p.tenantSlug(), p.id(), null, null, now, periodStart, periodEnd, plan,
                            items, split.net(), split.tax(), split.total(), rate, cfg.taxInclusive(), taxLabel, business, member));
            issued.add(n.id());
            announce(n.id(), t.name(), n.number(), p.tenantId(), p.tenantSlug());
        }
        return issued;
    }

    // ------------------------------------------------------------------------------------------ credit note

    /** Issues the credit note of a refund adjustment (one per adjustment); returns the new id or empty on a replay. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Long> issueCreditNote(long adjustmentId) {
        List<long[]> adj = jdbc.query("SELECT payment_id, tenant_id, amount_pesewas FROM master.billing_adjustments WHERE id = ? AND type = 'REFUND'",
                (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}, adjustmentId);
        if (adj.isEmpty() || adj.get(0)[2] >= 0) {
            return Optional.empty();
        }
        long paymentId = adj.get(0)[0];
        long refund = -adj.get(0)[2];
        // the payment row lock serialises the credit notes of one invoice: the cumulative amounts below cannot race
        List<PaymentRow> rows = jdbc.query("SELECT id, tenant_id, tenant_slug, tenant_owner_email, reference, purpose, amount_pesewas, status, "
                        + "period_start, period_end, paid_at, created_at FROM master.billing_payments WHERE id = ? FOR UPDATE",
                (rs, i) -> new PaymentRow(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                        rs.getLong(7), rs.getString(8), DocumentStore.instant(rs, 9), DocumentStore.instant(rs, 10), DocumentStore.instant(rs, 11),
                        DocumentStore.instant(rs, 12)), paymentId);
        if (rows.isEmpty() || jdbc.queryForObject("SELECT count(*) FROM master.billing_documents WHERE adjustment_id = ?", Long.class, adjustmentId) > 0) {
            return Optional.empty();
        }
        PaymentRow p = rows.get(0);
        BillingSettingsData cfg = settings.current();
        Instant now = clock.now().truncatedTo(ChronoUnit.SECONDS);
        int year = now.atZone(ZoneOffset.UTC).getYear();
        Optional<InvoiceRow> invoice = jdbc.query("SELECT id, number, net_pesewas, tax_pesewas, total_pesewas, tax_rate_bps, tax_inclusive, tax_label, "
                        + "plan_code, plan_name, plan_interval, period_start, period_end FROM master.billing_documents WHERE payment_id = ? AND type = 'INVOICE'",
                (rs, i) -> new InvoiceRow(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), (Integer) rs.getObject(6),
                        rs.getBoolean(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11), DocumentStore.instant(rs, 12),
                        DocumentStore.instant(rs, 13)), paymentId).stream().findFirst();
        DocumentMath.Split credit;
        PlanSnapshot plan;
        Integer rate = null;
        Boolean inclusive = null;
        String taxLabel = null;
        Long related = null;
        String text;
        Instant periodStart;
        Instant periodEnd;
        if (invoice.isPresent()) {
            InvoiceRow inv = invoice.get();
            long[] prev = jdbc.queryForObject("SELECT COALESCE(sum(-net_pesewas), 0), COALESCE(sum(-total_pesewas), 0) FROM master.billing_documents "
                    + "WHERE related_document_id = ?", (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)}, inv.id());
            credit = DocumentMath.credit(refund, inv.net(), inv.total(), prev[0], prev[1]);
            plan = new PlanSnapshot(inv.planCode(), inv.planName(), inv.planInterval(), inv.periodStart(), inv.periodEnd());
            rate = inv.rateBps();
            inclusive = inv.inclusive();
            taxLabel = inv.taxLabel();
            related = inv.id();
            text = prev[1] + refund >= inv.total() ? "Refund of invoice " + inv.number() : "Refund of part of invoice " + inv.number();
            periodStart = inv.periodStart();
            periodEnd = inv.periodEnd();
        } else {
            // a payment that settled before documents existed: the credit note stands alone, no tax can be derived
            credit = new DocumentMath.Split(refund, 0);
            plan = plan(p.tenantId());
            text = "Refund of payment " + p.reference();
            periodStart = p.periodStart();
            periodEnd = p.periodEnd();
        }
        List<LineItem> items = List.of(new LineItem(text, 1, -credit.net(), -credit.net()));
        final Long relatedId = related;
        final Integer taxRate = rate;
        final Boolean taxIncl = inclusive;
        final String label = taxLabel;
        final Instant from = periodStart;
        final Instant to = periodEnd;
        final PlanSnapshot planSnap = plan;
        final String business = businessSnapshot(cfg);
        final String member = memberSnapshot(p.tenantId(), p.ownerEmail());
        Numbered n = insertNumbered(DocumentType.CREDIT_NOTE, year, cfg.creditNoteNumberFormat(), p.tenantId(), p.tenantSlug(), p.reference(),
                number -> insert("CREDIT_NOTE", number, p.tenantId(), p.tenantSlug(), null, adjustmentId, relatedId, now, from, to, planSnap, items,
                        -credit.net(), -credit.tax(), -credit.total(), taxRate, taxIncl == null ? Boolean.TRUE : taxIncl, label, business, member));
        announce(n.id(), "CREDIT_NOTE", n.number(), p.tenantId(), p.tenantSlug());
        return Optional.of(n.id());
    }

    // ------------------------------------------------------------------------------------------ helpers

    private record Numbered(long id, String number) {
    }

    private static final int MAX_NUMBER_ATTEMPTS = 50;

    /** Runs {@code work} on the transaction's own connection under a JDBC savepoint (the JPA dialect offers none); a failure rolls back to it. */
    private <T> T withSavepoint(java.util.function.Supplier<T> work) {
        java.sql.Connection c = DataSourceUtils.getConnection(jdbc.getDataSource());
        java.sql.Savepoint sp = null;
        try {
            sp = c.setSavepoint();
            T result = work.get();
            c.releaseSavepoint(sp);
            return result;
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("savepoint failed", e);
        } catch (RuntimeException e) {
            try {
                if (sp != null) {
                    c.rollback(sp);
                }
            } catch (java.sql.SQLException ex) {
                e.addSuppressed(ex);
            }
            throw e;
        } finally {
            DataSourceUtils.releaseConnection(c, jdbc.getDataSource());
        }
    }

    /**
     * Takes the next number and inserts the document under a SAVEPOINT. A unique-number collision (a format without a year that met the
     * yearly counter reset, or a format that reuses another type's prefix: QA-H1) must NEVER block the payment: the insert rolls back to
     * the savepoint, the colliding number stays consumed, the next number is tried, and the event is audited and metered. Any other
     * failure propagates (the ledger transaction rolls back).
     */
    private Numbered insertNumbered(DocumentType type, int year, String format, long tenantId, String slug, String reference,
                                    java.util.function.Function<String, Long> insertWithNumber) {
        for (int attempt = 1; attempt <= MAX_NUMBER_ATTEMPTS; attempt++) {
            String number = numbers.allocate(type, year, format);
            try {
                Long id = withSavepoint(() -> insertWithNumber.apply(number));
                return new Numbered(id == null ? -1 : id, number);
            } catch (DuplicateKeyException e) {
                if (e.getMessage() == null || !e.getMessage().contains("uq_bdoc_number")) {
                    throw e;
                }
                meters.counter("shopfi.billing.document.number.collision", "type", type.name()).increment();
                audit.write(BillingActor.SYSTEM, tenantId, slug, "DOCUMENT_NUMBER_COLLISION", reference, type.name() + " " + number, null, null);
            }
        }
        throw new IllegalStateException("no free document number after " + MAX_NUMBER_ATTEMPTS + " attempts");
    }

    private long insert(String type, String number, long tenantId, String slug, Long paymentId, Long adjustmentId, Long related, Instant issuedAt,
                        Instant periodStart, Instant periodEnd, PlanSnapshot plan, List<LineItem> items, long net, long tax, long total,
                        Integer rate, boolean inclusive, String taxLabel, String business, String member) {
        String lines;
        try {
            lines = JSON.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("line items are not serialisable");
        }
        Long id = jdbc.queryForObject("INSERT INTO master.billing_documents (type, number, tenant_id, tenant_slug, payment_id, adjustment_id, "
                        + "related_document_id, issued_at, period_start, period_end, plan_code, plan_name, plan_interval, line_items, net_pesewas, "
                        + "tax_pesewas, total_pesewas, tax_rate_bps, tax_inclusive, tax_label, currency, business_snapshot, member_snapshot) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?,?,?,?,?, 'GHS', ?::jsonb, ?::jsonb) RETURNING id", Long.class,
                type, number, tenantId, slug, paymentId, adjustmentId, related, Timestamp.from(issuedAt),
                periodStart == null ? null : Timestamp.from(periodStart), periodEnd == null ? null : Timestamp.from(periodEnd),
                plan.code(), plan.name(), plan.interval(), lines, net, tax, total, rate, inclusive, taxLabel, business, member);
        meters.counter("shopfi.billing.document.issued", "type", type).increment();
        return id == null ? -1 : id;
    }

    /** The "document available" notification (16.2): once per document through the master outbox, in the same transaction. */
    private void announce(long documentId, String type, String number, long tenantId, String slug) {
        Map<String, String> vars = new LinkedHashMap<>();
        jdbc.query("SELECT display_name FROM master.tenants WHERE id = ?", rs -> {
            vars.put("shopName", rs.getString(1));
        }, tenantId);
        vars.put("invoiceNumber", number);
        vars.put("documentType", type);
        links.origin(slug).ifPresent(o -> vars.put("billingUrl", o + "/admin/settings/billing"));
        outbox.enqueue(NotificationKind.INVOICE_AVAILABLE, "invoice-available:" + documentId, tenantId, vars);
    }

    /**
     * BILL-03: the plan the PAYMENT was made for (its immutable snapshot) wins over the subscription's current plan, so the
     * invoice of an upgrade names the target plan and a late or flagged payment never shows a plan it did not buy. The period is the
     * payment's own period (an upgrade is charged inside the current period).
     */
    private Optional<PlanSnapshot> paymentPlan(PaymentRow p) {
        return jdbc.query("SELECT plan_code, plan_name, plan_interval FROM master.billing_payments WHERE id = ? AND plan_id IS NOT NULL",
                (rs, i) -> new PlanSnapshot(rs.getString(1), rs.getString(2), rs.getString(3), p.periodStart(), p.periodEnd()), p.id())
                .stream().findFirst();
    }

    private PlanSnapshot plan(long tenantId) {
        List<PlanSnapshot> s = jdbc.query("SELECT p.code, p.name, ts.billing_interval, ts.period_start, ts.period_end FROM master.tenant_subscriptions ts "
                + "JOIN master.plans p ON p.id = ts.plan_id WHERE ts.tenant_id = ?",
                (rs, i) -> new PlanSnapshot(rs.getString(1), rs.getString(2), rs.getString(3), DocumentStore.instant(rs, 4), DocumentStore.instant(rs, 5)),
                tenantId);
        if (!s.isEmpty()) {
            return s.get(0);
        }
        return jdbc.query("SELECT p.code, p.name FROM master.tenants t JOIN master.plans p ON p.id = t.plan_id WHERE t.id = ?",
                (rs, i) -> new PlanSnapshot(rs.getString(1), rs.getString(2), "MONTHLY", null, null), tenantId).stream().findFirst()
                .orElse(new PlanSnapshot("UNKNOWN", "Subscription", "MONTHLY", null, null));
    }

    private String previousPlanName(long tenantId, String newName) {
        List<String> n = jdbc.queryForList("SELECT plan_name FROM master.billing_documents WHERE tenant_id = ? AND type = 'INVOICE' "
                + "AND plan_name IS NOT NULL ORDER BY id DESC LIMIT 1", String.class, tenantId);
        return n.isEmpty() || n.get(0).equals(newName) ? null : n.get(0);
    }

    static String description(PaymentRow p, PlanSnapshot plan, String oldPlan, Instant start, Instant end) {
        String interval = "ANNUAL".equals(plan.interval()) ? "annual" : "monthly";
        String text;
        if (p.purpose().equals("UPGRADE")) {
            Instant from = p.paidAt() != null ? p.paidAt() : p.createdAt();
            text = (oldPlan == null ? "Upgrade to " + plan.name() : "Upgrade from " + oldPlan + " to " + plan.name())
                    + (end == null ? "" : ", prorated " + DAY.format(from) + " to " + DAY.format(end));
        } else {
            text = plan.name() + " plan, " + interval + (start != null && end != null ? ", " + DAY.format(start) + " to " + DAY.format(end) : "");
        }
        return text.codePointCount(0, text.length()) <= 200 ? text : text.substring(0, text.offsetByCodePoints(0, 200));
    }

    /** The business identity at issue; a blank setting is not stored at all (billing.md 10.3). */
    static String businessSnapshot(BillingSettingsData cfg) {
        ObjectNode n = JSON.createObjectNode();
        put(n, "name", cfg.businessName());
        put(n, "address", cfg.businessAddress());
        put(n, "tin", cfg.businessTin());
        put(n, "email", cfg.businessEmail());
        put(n, "phone", cfg.businessPhone());
        put(n, "footer", cfg.invoiceFooterText());
        return n.toString();
    }

    private String memberSnapshot(long tenantId, String ownerEmail) {
        ObjectNode n = JSON.createObjectNode();
        List<String> t = jdbc.queryForList("SELECT display_name FROM master.tenants WHERE id = ?", String.class, tenantId);
        put(n, "shopName", t.isEmpty() ? null : t.get(0));
        // ownerName: no master source exists (QA-L2: the tenant schema is never read inside the money transaction), so it is absent
        put(n, "ownerEmail", ownerEmail);
        return n.toString();
    }

    private static void put(ObjectNode n, String key, String value) {
        if (value != null && !value.isBlank()) {
            n.put(key, value.strip());
        }
    }
}
