package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.documents.DocumentIssuer;
import com.example.perfume_budget.platform.billing.events.PaymentRefunded;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Applies a refund event after the refund was FETCHED from Paystack (billing.md 12.5, Security M3): the local request is found
 * by OUR refund key (read back from the fetched {@code merchant_note}), and the transaction reference, amount, currency,
 * environment and the PENDING state must all match; any mismatch changes nothing except flagging the request and an audit row.
 */
@Service
public class RefundApplyService {

    public enum Outcome { COMPLETED, FAILED, ALREADY_APPLIED, MISMATCH, ORPHAN, PAYMENT_NOT_SETTLED, STILL_PENDING }

    private record RefundRow(long id, long tenantId, long paymentId, String environment, String refundKey, long amount, String status, boolean flagged,
                             String reason, Long requestedById, String requestedByEmail) {
    }

    private final JdbcTemplate jdbc;
    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final BillingAuditService audit;
    private final BillingClock clock;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meters;
    private final DocumentIssuer documents;
    private final com.example.perfume_budget.platform.billing.outbox.BillingOutboxService outbox;
    private final com.example.perfume_budget.platform.billing.outbox.NoticeVariables notices;

    public RefundApplyService(JdbcTemplate jdbc, BillingPaymentRepository payments, SubscriptionRepository subscriptions,
                              BillingAuditService audit, BillingClock clock, ApplicationEventPublisher events, MeterRegistry meters, DocumentIssuer documents,
                              com.example.perfume_budget.platform.billing.outbox.BillingOutboxService outbox,
                              com.example.perfume_budget.platform.billing.outbox.NoticeVariables notices) {
        this.outbox = outbox;
        this.notices = notices;
        this.documents = documents;
        this.jdbc = jdbc;
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.audit = audit;
        this.clock = clock;
        this.events = events;
        this.meters = meters;
    }

    /** {@code eventType}: {@code refund.processed} or {@code refund.failed}. */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Outcome apply(BillingEnvironment env, String eventType, RefundResult fetched, BillingActor actor) {
        String key = fetched.merchantNote();
        List<RefundRow> found = key == null ? List.of() : jdbc.query("SELECT id, tenant_id, payment_id, environment, refund_key, amount_pesewas, "
                        + "status, flagged, reason, requested_by_id, requested_by_email FROM master.billing_refunds WHERE refund_key = ? FOR UPDATE",
                (rs, i) -> new RefundRow(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getString(5), rs.getLong(6),
                        rs.getString(7), rs.getBoolean(8), rs.getString(9), (Long) rs.getObject(10), rs.getString(11)), key);
        if (found.isEmpty()) {
            return Outcome.ORPHAN; // a refund made elsewhere (dashboard): never applied, the reconciliation finding reports it
        }
        RefundRow r = found.get(0);
        subscriptions.lock(r.tenantId());
        Payment p = payments.findById(r.paymentId()).orElseThrow();
        boolean match = fetched.transactionReference() != null && fetched.transactionReference().equals(p.reference())
                && fetched.amountPesewas() == r.amount() && "GHS".equals(fetched.currency())
                && r.environment().equals(env.name()) && p.environment() == env;
        if (!match) {
            if (!r.flagged()) {
                jdbc.update("UPDATE master.billing_refunds SET flagged = TRUE WHERE id = ?", r.id());
                audit.write(actor, r.tenantId(), p.tenantSlug(), "REFUND_MISMATCH", p.reference(), "VERIFY_MISMATCH", null,
                        Map.of("refundId", r.id()));
            }
            meters.counter("shopfi.billing.refund.mismatch").increment();
            return Outcome.MISMATCH;
        }
        if (r.status().equals("COMPLETED") || r.status().equals("FAILED")) {
            return Outcome.ALREADY_APPLIED;
        }
        String remote = fetched.status() == null ? "" : fetched.status();
        if (eventType.equals("refund.processed")) {
            if (!remote.equals("processed")) {
                return Outcome.STILL_PENDING;
            }
            if (!p.status().equals("SUCCESS") && !(p.flagged() && r.requestedByEmail() != null)) {
                return Outcome.PAYMENT_NOT_SETTLED; // refund before its payment is settled locally: retried by the worker
            }
            // BILL-06b: a console refund of a FLAGGED payment that is not SUCCESS locally exists only after the console's fresh verify showed
            // Paystack holds it as a success (PlatformRefundService); Paystack just confirmed the refund, so it completes like any other
            jdbc.update("UPDATE master.billing_refunds SET status = 'COMPLETED', paystack_refund_id = ?, completed_at = ? WHERE id = ?",
                    fetched.id(), Timestamp.from(clock.now()), r.id());
            // a console refund keeps its reason and the admin who asked (billing.md 11.2); a system refund (card hold) keeps the actor of the apply
            boolean byAdmin = r.requestedByEmail() != null;
            Long adj = jdbc.queryForObject("INSERT INTO master.billing_adjustments (tenant_id, payment_id, refund_id, type, amount_pesewas, "
                            + "reason, actor_type, actor_id, actor_email) VALUES (?,?,?, 'REFUND', ?, ?, ?, ?, ?) RETURNING id",
                    Long.class, r.tenantId(), p.id(), r.id(), -r.amount(), byAdmin && r.reason() != null ? r.reason() : "refund completed at Paystack",
                    byAdmin ? "PLATFORM_ADMIN" : actor.type(), byAdmin ? r.requestedById() : null, byAdmin ? r.requestedByEmail() : null);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("refundId", r.id());
            after.put("amountPesewas", r.amount());
            audit.write(actor, r.tenantId(), p.tenantSlug(), "REFUND_COMPLETED", p.reference(), null, null, after);
            events.publishEvent(new PaymentRefunded(r.id(), adj == null ? -1 : adj, p.id(), r.tenantId(), r.refundKey(), r.amount()));
            if (adj != null) {
                documents.issueCreditNote(adj); // BILL-05: the credit note in THIS transaction (billing.md 10.1)
            }
            if (byAdmin) { // REFUND_ISSUED (16.2): the member is told; a card-hold refund is silent (no invoice, no credit note)
                Map<String, String> vars = new LinkedHashMap<>(notices.shop(r.tenantId()));
                vars.put("amount", com.example.perfume_budget.platform.billing.outbox.NoticeVariables.amount(r.amount()));
                jdbc.query("SELECT number FROM master.billing_documents WHERE payment_id = ? AND type = 'INVOICE' ORDER BY id LIMIT 1",
                        rs -> { vars.put("invoiceNumber", rs.getString(1)); }, p.id());
                outbox.enqueue(com.example.perfume_budget.platform.billing.NotificationKind.REFUND_ISSUED, "refund-issued:" + r.id(), r.tenantId(), vars);
            }
            return Outcome.COMPLETED;
        }
        if (!remote.equals("failed")) {
            return Outcome.STILL_PENDING;
        }
        jdbc.update("UPDATE master.billing_refunds SET status = 'FAILED', paystack_refund_id = ?, completed_at = ? WHERE id = ?",
                fetched.id(), Timestamp.from(clock.now()), r.id());
        audit.write(actor, r.tenantId(), p.tenantSlug(), "REFUND_FAILED", p.reference(), null, null, Map.of("refundId", r.id()));
        return Outcome.FAILED;
    }
}
