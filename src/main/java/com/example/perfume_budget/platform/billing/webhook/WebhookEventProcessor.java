package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.FindingService;
import com.example.perfume_budget.platform.billing.ledger.PaymentApplyService;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.RefundApplyService;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

/**
 * Processes stored webhook events (billing.md 12.5, 12.6): claim a bounded batch ({@code FOR UPDATE SKIP LOCKED}), then per
 * event call Paystack OUTSIDE any transaction (verify / fetch refund, BR-03: the payload is never trusted) and apply the
 * VERIFIED result in one transaction through {@link PaymentApplyService} / {@link RefundApplyService}. A failing handler
 * ends the event back in {@code RECEIVED} with a backoff (the work is outbox driven, so a crash between claim and finish is
 * retried after the lease); five attempts end it {@code FAILED / POISON}. One event never blocks another.
 */
@Service
@NotPlanGated(reason = "platform-scope billing worker: touches only master billing tables, never a tenant or a gated service")
public class WebhookEventProcessor {

    private static final Logger log = LoggerFactory.getLogger(WebhookEventProcessor.class);
    static final int MAX_ATTEMPTS = 5;
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Claimed(long id, BillingEnvironment env, String type, String payload, int attempts) {
    }

    private enum Verdict { PROCESSED, IGNORED, RETRY, MISMATCH, UNKNOWN }

    private final JdbcTemplate jdbc;
    private final PaystackPlatformClient paystack;
    private final PaymentApplyService paymentApply;
    private final RefundApplyService refundApply;
    private final BillingPaymentRepository payments;
    private final BillingAuditService audit;
    private final FindingService findings;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;

    public WebhookEventProcessor(JdbcTemplate jdbc, PaystackPlatformClient paystack, PaymentApplyService paymentApply,
                                 RefundApplyService refundApply, BillingPaymentRepository payments, BillingAuditService audit,
                                 FindingService findings, MeterRegistry meters,
                                 org.springframework.transaction.PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.paystack = paystack;
        this.paymentApply = paymentApply;
        this.refundApply = refundApply;
        this.payments = payments;
        this.audit = audit;
        this.findings = findings;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    /** Claims up to {@code limit} due events and processes them; returns how many were claimed. */
    public int processBatch(int limit) {
        List<Claimed> batch = jdbc.query("WITH c AS (SELECT id FROM master.billing_webhook_events WHERE status IN ('RECEIVED','PROCESSING') "
                        + "AND next_attempt_at <= now() ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED) "
                        + "UPDATE master.billing_webhook_events e SET status = 'PROCESSING', attempts = e.attempts + 1, "
                        + "next_attempt_at = now() + interval '2 minutes' FROM c WHERE e.id = c.id "
                        + "RETURNING e.id, e.environment, e.event_type, e.payload, e.attempts",
                (rs, i) -> new Claimed(rs.getLong(1), BillingEnvironment.valueOf(rs.getString(2)), rs.getString(3), rs.getString(4), rs.getInt(5)),
                limit);
        for (Claimed c : batch) {
            handle(c);
        }
        return batch.size();
    }

    private void handle(Claimed c) {
        Verdict verdict;
        String failureClass = null;
        try {
            JsonNode data = JSON.readTree(c.payload()).path("data");
            switch (c.type()) {
                case "charge.success", "charge.failed" -> {
                    String[] holder = new String[1];
                    verdict = charge(c.env(), data, holder);
                    failureClass = holder[0];
                }
                case "refund.processed", "refund.failed" -> {
                    String[] holder = new String[1];
                    verdict = refund(c.env(), c.type(), data, holder);
                    failureClass = holder[0];
                }
                case "charge.dispute.create" -> {
                    dispute(c.env(), data);
                    verdict = Verdict.PROCESSED;
                }
                default -> verdict = Verdict.IGNORED;
            }
        } catch (RuntimeException | java.io.IOException e) {
            log.warn("Webhook event {} failed in the handler ({}); it will be retried", c.id(), e.getClass().getSimpleName());
            verdict = Verdict.RETRY;
            failureClass = "INTERNAL";
        }
        finish(c, verdict, failureClass);
    }

    // ------------------------------------------------------------------------------------------ handlers

    private Verdict charge(BillingEnvironment env, JsonNode data, String[] failureClass) {
        String reference = data.hasNonNull("reference") ? data.get("reference").asText() : null;
        if (reference == null || !BillingReferences.hasBillingPrefix(reference)) {
            return Verdict.IGNORED; // another product on the same Paystack account
        }
        PaystackResult<com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction> verified;
        try {
            verified = paystack.verify(env, reference);
        } catch (IllegalArgumentException e) {
            failureClass[0] = "VERIFY_MISMATCH"; // a reference Paystack could never have accepted
            return Verdict.MISMATCH;
        }
        if (verified instanceof PaystackResult.Rejected<com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction> r
                && r.httpStatus() == 404) {
            failureClass[0] = "UNKNOWN_REFERENCE"; // Paystack has no such transaction: reported, not retried as an outage
            tx.executeWithoutResult(s -> findings.raise(env, "STATUS_MISMATCH", reference, "event-for-absent-remote", null, null, null, null,
                    "absent", null, null));
            return Verdict.UNKNOWN;
        }
        if (!(verified instanceof PaystackResult.Ok<com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction> ok)) {
            failureClass[0] = "PROVIDER_UNAVAILABLE";
            return Verdict.RETRY;
        }
        PaymentApplyService.Outcome outcome = tx.execute(s -> paymentApply.applyVerifiedCharge(env, ok.value(), BillingActor.WEBHOOK));
        if (outcome == null) {
            failureClass[0] = "INTERNAL";
            return Verdict.RETRY;
        }
        switch (outcome) {
            case SUCCEEDED, FAILED, ALREADY_APPLIED -> {
                jdbc.update("UPDATE master.billing_paystack_credentials SET last_webhook_ok_at = now() WHERE environment = ?", env.name());
                return Verdict.PROCESSED;
            }
            case FOREIGN_REFERENCE -> {
                return Verdict.IGNORED;
            }
            case VERIFY_MISMATCH -> {
                failureClass[0] = "VERIFY_MISMATCH";
                return Verdict.MISMATCH;
            }
            case UNKNOWN_REFERENCE -> {
                failureClass[0] = "UNKNOWN_REFERENCE";
                tx.executeWithoutResult(s -> findings.raise(env, "MISSING_LOCAL", reference, "remote:" + ok.value().status(), null, null,
                        null, null, ok.value().status(), ok.value().amountPesewas(), null));
                return Verdict.UNKNOWN;
            }
            default -> {
                failureClass[0] = "PROVIDER_UNAVAILABLE"; // still pending at Paystack
                return Verdict.RETRY;
            }
        }
    }

    private Verdict refund(BillingEnvironment env, String type, JsonNode data, String[] failureClass) {
        String ident = data.hasNonNull("refund_reference") ? data.get("refund_reference").asText()
                : data.hasNonNull("id") ? data.get("id").asText() : null;
        if (ident == null) {
            failureClass[0] = "VERIFY_MISMATCH";
            return Verdict.MISMATCH;
        }
        PaystackResult<com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult> fetched;
        try {
            fetched = paystack.fetchRefund(env, ident);
        } catch (IllegalArgumentException e) {
            failureClass[0] = "VERIFY_MISMATCH";
            return Verdict.MISMATCH;
        }
        if (fetched instanceof PaystackResult.Rejected<com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult> r
                && r.httpStatus() == 404) {
            // Paystack says this refund does not exist: an unmatched refund (never applied), not an outage to retry five times
            failureClass[0] = "UNKNOWN_REFERENCE";
            tx.executeWithoutResult(s -> findings.raise(env, "ORPHAN_REFUND", ident, "absent", null, null, null, null, "absent", null, null));
            return Verdict.UNKNOWN;
        }
        if (!(fetched instanceof PaystackResult.Ok<com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult> ok)) {
            failureClass[0] = "PROVIDER_UNAVAILABLE";
            return Verdict.RETRY;
        }
        RefundApplyService.Outcome outcome = tx.execute(s -> refundApply.apply(env, type, ok.value(), BillingActor.WEBHOOK));
        if (outcome == null) {
            failureClass[0] = "INTERNAL";
            return Verdict.RETRY;
        }
        switch (outcome) {
            case COMPLETED, FAILED -> {
                return Verdict.PROCESSED;
            }
            case ALREADY_APPLIED -> {
                // BILL-07b QA-L2: a late refund.processed for a refund we hold as FAILED is reported like reconciliation does (11.6.1)
                tx.executeWithoutResult(s -> findings.refundProcessedAfterFailed(env, ok.value(), null));
                return Verdict.PROCESSED;
            }
            case MISMATCH -> {
                failureClass[0] = "VERIFY_MISMATCH";
                return Verdict.MISMATCH;
            }
            case ORPHAN -> {
                failureClass[0] = "UNKNOWN_REFERENCE";
                tx.executeWithoutResult(s -> findings.raise(env, "ORPHAN_REFUND", String.valueOf(ok.value().id()), "refund", null, null,
                        null, null, ok.value().status(), ok.value().amountPesewas(), null));
                return Verdict.UNKNOWN;
            }
            default -> {
                failureClass[0] = "PROVIDER_UNAVAILABLE"; // payment not settled locally yet, or the refund is still pending
                return Verdict.RETRY;
            }
        }
    }

    /** O12: a dispute is an alert only (metric, audit row); no state, access or money change. */
    private void dispute(BillingEnvironment env, JsonNode data) {
        String reference = data.path("transaction").hasNonNull("reference") ? data.path("transaction").get("reference").asText() : null;
        var payment = reference == null ? java.util.Optional.<com.example.perfume_budget.platform.billing.ledger.Payment>empty()
                : payments.find(env, reference);
        meters.counter("shopfi.billing.dispute", "env", env.name()).increment();
        log.error("ALERT: a payment dispute was reported for a billing transaction ({})", env);
        tx.executeWithoutResult(s -> audit.write(BillingActor.WEBHOOK, payment.map(p -> p.tenantId()).orElse(null),
                payment.map(p -> p.tenantSlug()).orElse(null), "DISPUTE_RECEIVED", reference, null, null, Map.of("environment", env.name())));
    }

    // ------------------------------------------------------------------------------------------ result

    private void finish(Claimed c, Verdict v, String failureClass) {
        switch (v) {
            case PROCESSED -> jdbc.update("UPDATE master.billing_webhook_events SET status = 'PROCESSED', failure_class = NULL, "
                    + "processed_at = now() WHERE id = ? AND status = 'PROCESSING'", c.id());
            case IGNORED -> jdbc.update("UPDATE master.billing_webhook_events SET status = 'IGNORED', processed_at = now() "
                    + "WHERE id = ? AND status = 'PROCESSING'", c.id());
            case MISMATCH, UNKNOWN -> {
                meters.counter("shopfi.billing.webhook.failed", "class", failureClass).increment();
                jdbc.update("UPDATE master.billing_webhook_events SET status = 'FAILED', failure_class = ?, processed_at = now() "
                        + "WHERE id = ? AND status = 'PROCESSING'", failureClass, c.id());
            }
            case RETRY -> {
                if (c.attempts() >= MAX_ATTEMPTS) {
                    meters.counter("shopfi.billing.webhook.failed", "class", "POISON").increment();
                    jdbc.update("UPDATE master.billing_webhook_events SET status = 'FAILED', failure_class = 'POISON', processed_at = now() "
                            + "WHERE id = ? AND status = 'PROCESSING'", c.id());
                } else {
                    long seconds = Math.min(600, 5L << Math.min(c.attempts(), 7));
                    jdbc.update("UPDATE master.billing_webhook_events SET status = 'RECEIVED', failure_class = ?, "
                            + "next_attempt_at = now() + make_interval(secs => ?) WHERE id = ? AND status = 'PROCESSING'",
                            failureClass, seconds, c.id());
                }
            }
        }
    }
}
