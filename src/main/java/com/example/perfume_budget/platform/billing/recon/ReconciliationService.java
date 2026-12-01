package com.example.perfume_budget.platform.billing.recon;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.FindingService;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.ledger.PaymentApplyService;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.RefundApplyService;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundPage;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.TransactionPage;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.TransactionQuery;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reconciliation of our records with Paystack (billing.md 13): (a) every local payment / refund request stuck in flight is
 * {@code verify}-ed and healed through the SAME apply path as the webhook; (b) the Paystack transaction list of the lookback
 * window (billing prefix and the environment's letter only) is compared with the ledger and produces findings. The system never
 * creates a money row from an unknown remote transaction and never moves money backwards automatically.
 */
@Service
@NotPlanGated(reason = "platform-scope reconciliation: master billing tables only, never a tenant or a gated service")
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    private static final int PER_PAGE = 100;
    private static final int MAX_PAGES = 50;

    /**
     * BILL-06b L2: a PENDING refund request that Paystack does not list is released as FAILED (its amount freed) only after this age, after
     * at least {@link #REFUND_MIN_ABSENT_ANSWERS} complete refund listings without it, at least one of them after the age (the same shape as
     * the charge rule, billing.md 21 item 23).
     */
    public static final Duration REFUND_MIN_AGE = Duration.ofHours(1);
    public static final int REFUND_MIN_ABSENT_ANSWERS = 2;
    /** A refund still PENDING after this age (whatever the reason) raises a finding; the gauge counts every PENDING refund older than an hour. */
    public static final Duration REFUND_FINDING_AFTER = Duration.ofHours(24);

    public record Run(long id, String kind, String environment, String trigger, Instant startedAt, Instant finishedAt, String status,
                      int checked, int healed, int findings) {
    }

    private final JdbcTemplate jdbc;
    private final PaystackPlatformClient paystack;
    private final BillingPaymentRepository payments;
    private final PaymentApplyService paymentApply;
    private final RefundApplyService refundApply;
    private final FindingService findings;
    private final BillingSettingsService settings;
    private final BillingClock clock;
    private final TransactionTemplate tx;
    private final com.example.perfume_budget.platform.billing.ledger.UnreceivedChargeRelease unreceived;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final com.example.perfume_budget.platform.billing.audit.BillingAuditService audit;
    private final Map<BillingEnvironment, java.util.concurrent.atomic.AtomicLong> stalePendingRefunds = new java.util.EnumMap<>(BillingEnvironment.class);

    public ReconciliationService(JdbcTemplate jdbc, PaystackPlatformClient paystack, BillingPaymentRepository payments,
                                 PaymentApplyService paymentApply, RefundApplyService refundApply, FindingService findings,
                                 BillingSettingsService settings, BillingClock clock, PlatformTransactionManager txManager,
                                 io.micrometer.core.instrument.MeterRegistry meters,
                                 com.example.perfume_budget.platform.billing.ledger.UnreceivedChargeRelease unreceived,
                                 com.example.perfume_budget.platform.billing.audit.BillingAuditService audit) {
        this.audit = audit;
        this.unreceived = unreceived;
        this.meters = meters;
        this.jdbc = jdbc;
        this.paystack = paystack;
        this.payments = payments;
        this.paymentApply = paymentApply;
        this.refundApply = refundApply;
        this.findings = findings;
        this.settings = settings;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
        for (BillingEnvironment e : BillingEnvironment.values()) {
            java.util.concurrent.atomic.AtomicLong g = new java.util.concurrent.atomic.AtomicLong();
            stalePendingRefunds.put(e, g);
            io.micrometer.core.instrument.Gauge.builder("shopfi.billing.refund.pending.stale", g, java.util.concurrent.atomic.AtomicLong::get)
                    .tag("env", e.name()).register(meters);
        }
    }

    /** Thrown by {@link #start} when a run for the environment is already RUNNING (409 RECONCILIATION_IN_PROGRESS). */
    public static class InProgress extends RuntimeException {
        public InProgress() {
            super("reconciliation in progress");
        }
    }

    /** Registers a RUNNING run; the partial unique index allows one per environment (also across instances). */
    public Run start(BillingEnvironment env, boolean full, String trigger) {
        jdbc.update("UPDATE master.billing_reconciliation_runs SET status = 'FAILED', finished_at = now() "
                + "WHERE environment = ? AND status = 'RUNNING' AND started_at < now() - interval '30 minutes'", env.name());
        try {
            Long id = jdbc.queryForObject("INSERT INTO master.billing_reconciliation_runs (kind, environment, trigger) VALUES (?,?,?) RETURNING id",
                    Long.class, full ? "FULL" : "INCREMENTAL", env.name(), trigger);
            return run(id == null ? -1 : id).orElseThrow();
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new InProgress();
        }
    }

    public Optional<Run> run(long id) {
        return jdbc.query("SELECT id, kind, environment, trigger, started_at, finished_at, status, checked, healed, findings "
                        + "FROM master.billing_reconciliation_runs WHERE id = ?", (rs, i) -> new Run(rs.getLong(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant(),
                        rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant(), rs.getString(7), rs.getInt(8), rs.getInt(9),
                        rs.getInt(10)), id).stream().findFirst();
    }

    /** Executes a run registered by {@link #start}; always ends it (OK or FAILED). Never throws. */
    public Run execute(Run run) {
        BillingEnvironment env = BillingEnvironment.valueOf(run.environment());
        int[] counts = new int[3]; // checked, healed, findings
        String status = "OK";
        try {
            BillingSettingsData cfg = settings.current();
            Instant now = clock.now();
            Instant from = run.kind().equals("FULL") ? now.minus(Duration.ofDays(cfg.reconcileFullScanDays()))
                    : now.minus(Duration.ofHours(cfg.reconcileLookbackHours()));
            healStuck(env, cfg, now, counts);
            resolveStuckRefunds(env, cfg, now, run.id(), counts);
            compareTransactionList(env, from, now, run.id(), counts);
            compareRefunds(env, from, now, run.id(), counts);
        } catch (RuntimeException e) {
            log.error("Reconciliation run {} failed ({})", run.id(), e.getClass().getSimpleName());
            status = "FAILED";
            meters.counter("shopfi.billing.job.failures", "job", "reconcile-run").increment();
        }
        jdbc.update("UPDATE master.billing_reconciliation_runs SET status = ?, finished_at = now(), checked = ?, healed = ?, findings = ? "
                + "WHERE id = ?", status, counts[0], counts[1], counts[2], run.id());
        return run(run.id()).orElse(run);
    }

    // ------------------------------------------------------------------------------------------ (a) stuck payments / refunds

    private void healStuck(BillingEnvironment env, BillingSettingsData cfg, Instant now, int[] counts) {
        Instant threshold = now.minus(Duration.ofMinutes(Math.max(1, cfg.reconcileIntervalMinutes())));
        for (Payment p : payments.stuck(env, threshold, 200)) {
            counts[0]++;
            if (verifyAndApply(env, p)) {
                counts[1]++;
            }
        }
    }

    /** verify + the shared apply path; true when the apply changed the payment (SUCCEEDED / FAILED). */
    private boolean verifyAndApply(BillingEnvironment env, String reference) {
        PaystackResult<Transaction> verified = paystack.verify(env, reference);
        if (!(verified instanceof PaystackResult.Ok<Transaction> ok)) {
            return false;
        }
        PaymentApplyService.Outcome o = tx.execute(s -> paymentApply.applyVerifiedCharge(env, ok.value(), BillingActor.SYSTEM));
        return o == PaymentApplyService.Outcome.SUCCEEDED || o == PaymentApplyService.Outcome.FAILED;
    }

    /** As above for a STUCK payment: a "404 unknown reference" answer is counted toward releasing a charge Paystack never received. */
    private boolean verifyAndApply(BillingEnvironment env, Payment p) {
        PaystackResult<Transaction> verified = paystack.verify(env, p.reference());
        if (verified instanceof PaystackResult.Rejected<Transaction> rej && rej.httpStatus() == 404) {
            // Paystack never heard of it: after a safe window and repeated answers the in-flight slot is released (BILL-03 QA-M2)
            return Boolean.TRUE.equals(tx.execute(s -> unreceived.onUnknownReference(env, p)));
        }
        if (!(verified instanceof PaystackResult.Ok<Transaction> ok)) {
            return false;
        }
        PaymentApplyService.Outcome o = tx.execute(s -> paymentApply.applyVerifiedCharge(env, ok.value(), BillingActor.SYSTEM));
        return o == PaymentApplyService.Outcome.SUCCEEDED || o == PaymentApplyService.Outcome.FAILED;
    }

    // ------------------------------------------------------------------------------------------ (b) transaction list

    private void compareTransactionList(BillingEnvironment env, Instant from, Instant to, long runId, int[] counts) {
        Set<String> remoteRefs = new HashSet<>();
        boolean complete = false;
        long read = 0;
        for (int page = 1; page <= MAX_PAGES; page++) {
            PaystackResult<TransactionPage> r = paystack.listTransactions(env, new TransactionQuery(from, null, null, PER_PAGE, page));
            if (!(r instanceof PaystackResult.Ok<TransactionPage> ok)) {
                throw new IllegalStateException("transaction list unavailable");
            }
            for (Transaction t : ok.value().items()) {
                if (!BillingReferences.matchesEnvironment(t.reference(), env)) {
                    continue; // another product, or the other environment's letter
                }
                remoteRefs.add(t.reference());
                counts[0]++;
                compareOne(env, t, runId, counts);
            }
            read += ok.value().items().size();
            if (ok.value().items().size() < PER_PAGE) {
                complete = read >= ok.value().total(); // the last page; with meta, everything Paystack counts was read
                break;
            }
        }
        if (!complete) {
            return; // BILL-06b: a listing not proven complete (meta.total) never reports a local SUCCESS as absent
        }
        // local SUCCESS rows (created inside the window) that Paystack does not list: reported only, never moved backwards
        for (Payment p : payments.since(env, from)) {
            if (p.status().equals("SUCCESS") && !remoteRefs.contains(p.reference())) {
                tx.executeWithoutResult(s -> {
                    if (findings.raise(env, "STATUS_MISMATCH", p.reference(), "local:SUCCESS|remote:absent", p.tenantId(), p.tenantSlug(),
                            p.status(), p.amountPesewas(), "absent", null, runId)) {
                        counts[2]++;
                    }
                });
            }
        }
    }

    private void compareOne(BillingEnvironment env, Transaction t, long runId, int[] counts) {
        Optional<Payment> local = payments.find(env, t.reference());
        if (local.isEmpty()) {
            tx.executeWithoutResult(s -> {
                if (findings.raise(env, "MISSING_LOCAL", t.reference(), "remote:" + t.status(), null, null, null, null, t.status(),
                        t.amountPesewas(), runId)) {
                    counts[2]++;
                }
            });
            return;
        }
        Payment p = local.get();
        if (t.amountPesewas() != p.amountPesewas()) {
            tx.executeWithoutResult(s -> {
                if (payments.flag(p.id(), "AMOUNT_MISMATCH") == 1) {
                    paymentApply.notifyUnderReview(p);
                }
                if (findings.raise(env, "AMOUNT_MISMATCH", t.reference(), "local:" + p.status() + "|remote:" + t.status() + ":" + t.amountPesewas(),
                        p.tenantId(), p.tenantSlug(), p.status(), p.amountPesewas(), t.status(), t.amountPesewas(), runId)) {
                    counts[2]++;
                }
            });
            return; // never an entitlement from a wrong-amount transaction
        }
        String remote = t.status() == null ? "" : t.status();
        if (p.inFlight() && (remote.equals("success") || remote.equals("failed") || remote.equals("reversed"))) {
            if (verifyAndApply(env, t.reference())) {
                counts[1]++;
            }
        } else if (p.status().equals("SUCCESS") && !remote.equals("success")) {
            tx.executeWithoutResult(s -> {
                if (findings.raise(env, "STATUS_MISMATCH", t.reference(), "local:SUCCESS|remote:" + remote, p.tenantId(), p.tenantSlug(),
                        p.status(), p.amountPesewas(), remote, t.amountPesewas(), runId)) {
                    counts[2]++;
                }
            });
        } else if (p.status().equals("FAILED") && remote.equals("success")) {
            // FAILED -> SUCCESS only through verified provider data: the shared apply path verifies
            if (verifyAndApply(env, t.reference())) {
                counts[1]++;
            }
        }
    }

    // ------------------------------------------------------------------------------------------ refunds

    private record StuckRefund(long id, String key, Instant createdAt, long tenantId, String tenantSlug, String reference, long amount) {
        @Override
        public String toString() {
            return "StuckRefund[id=" + id + "]";
        }
    }

    /**
     * BILL-06b L2: every local PENDING refund request older than the threshold is looked up in ONE complete Paystack refund listing that
     * starts before the oldest of them. Listed: healed through the shared apply path (processed / failed). Not listed: the absence is
     * recorded ({@code REFUND_UNCONFIRMED}) and, under the rule of {@link #REFUND_MIN_AGE}, the request becomes FAILED with
     * {@code NOT_RECEIVED} and its amount is free again. An incomplete or unavailable listing proves nothing and counts nothing. A request
     * still PENDING after {@link #REFUND_FINDING_AFTER} raises a {@code STATUS_MISMATCH} finding; the gauge {@code shopfi.billing.refund.pending.stale}
     * reports how many are older than an hour (alert rule).
     */
    private void resolveStuckRefunds(BillingEnvironment env, BillingSettingsData cfg, Instant now, long runId, int[] counts) {
        Instant threshold = now.minus(Duration.ofMinutes(Math.max(1, cfg.reconcileIntervalMinutes())));
        List<StuckRefund> stuck = jdbc.query("SELECT r.id, r.refund_key, r.created_at, r.tenant_id, p.tenant_slug, p.reference, r.amount_pesewas "
                        + "FROM master.billing_refunds r JOIN master.billing_payments p ON p.id = r.payment_id "
                        + "WHERE r.environment = ? AND r.status = 'PENDING' AND r.created_at < ? ORDER BY r.id LIMIT 200",
                (rs, i) -> new StuckRefund(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getLong(4), rs.getString(5),
                        rs.getString(6), rs.getLong(7)), env.name(), java.sql.Timestamp.from(threshold));
        if (!stuck.isEmpty()) {
            Map<String, RefundResult> listed = listRefundsSince(env, stuck.get(0).createdAt().minus(Duration.ofMinutes(10)));
            for (StuckRefund r : stuck) {
                counts[0]++;
                RefundResult remote = listed == null ? null : listed.get(r.key());
                if (remote != null) {
                    String event = "processed".equals(remote.status()) ? "refund.processed" : "failed".equals(remote.status()) ? "refund.failed" : null;
                    if (event != null) {
                        RefundApplyService.Outcome o = tx.execute(s -> refundApply.apply(env, event, remote, BillingActor.SYSTEM));
                        if (o == RefundApplyService.Outcome.COMPLETED || o == RefundApplyService.Outcome.FAILED) {
                            counts[1]++;
                        }
                    }
                } else if (listed != null && Boolean.TRUE.equals(tx.execute(s -> onRefundAbsent(r, now)))) {
                    counts[1]++;
                }
            }
            for (StuckRefund r : stuck) {
                if (r.createdAt().plus(REFUND_FINDING_AFTER).isBefore(now) && stillPending(r.id())) {
                    tx.executeWithoutResult(s -> {
                        if (findings.raise(env, "STATUS_MISMATCH", r.reference(), "refund-unresolved:" + r.key(), r.tenantId(), r.tenantSlug(),
                                "PENDING", r.amount(), "unconfirmed", null, runId)) {
                            counts[2]++;
                        }
                    });
                }
            }
        }
        Long stale = jdbc.queryForObject("SELECT count(*) FROM master.billing_refunds WHERE environment = ? AND status = 'PENDING' AND created_at < ?",
                Long.class, env.name(), java.sql.Timestamp.from(now.minus(REFUND_MIN_AGE)));
        stalePendingRefunds.get(env).set(stale == null ? 0 : stale);
    }

    private boolean stillPending(long refundId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT status = 'PENDING' FROM master.billing_refunds WHERE id = ?", Boolean.class, refundId));
    }

    /**
     * Every refund Paystack lists from {@code from} on, by our key, ONLY when the listing is PROVEN complete (BILL-06b M2): every page is
     * read until the refunds read reach Paystack's {@code meta.total}. Null (an absence proves nothing) when a page is unavailable, the
     * answer carries no {@code meta.total}, a short page comes before the total, or the total needs more than {@link #MAX_PAGES} pages.
     */
    private Map<String, RefundResult> listRefundsSince(BillingEnvironment env, Instant from) {
        Map<String, RefundResult> byKey = new java.util.HashMap<>();
        long read = 0;
        for (int page = 1; page <= MAX_PAGES; page++) {
            PaystackResult<RefundPage> r = paystack.listRefundPage(env, from, null, PER_PAGE, page);
            if (!(r instanceof PaystackResult.Ok<RefundPage> ok) || ok.value().total() < 0) {
                return null;
            }
            for (RefundResult x : ok.value().items()) {
                if (x.merchantNote() != null) {
                    byKey.put(x.merchantNote(), x);
                }
            }
            read += ok.value().items().size();
            if (read >= ok.value().total()) {
                return byKey;
            }
            if (ok.value().items().size() < PER_PAGE) {
                return null; // fewer refunds than Paystack says it holds: not a proof
            }
        }
        return null; // more refunds than we read: an absence would prove nothing
    }

    /** One complete listing without the request: record it; release it as FAILED (NOT_RECEIVED) when the rule is met. @return true when released */
    private boolean onRefundAbsent(StuckRefund r, Instant now) {
        List<String> status = jdbc.queryForList("SELECT status FROM master.billing_refunds WHERE id = ? FOR UPDATE", String.class, r.id());
        if (status.isEmpty() || !status.get(0).equals("PENDING")) {
            return false; // settled by a webhook since the scan
        }
        Map<String, Object> at = new java.util.LinkedHashMap<>();
        at.put("refundId", r.id());
        at.put("at", now.toString());
        audit.write(BillingActor.SYSTEM, r.tenantId(), r.tenantSlug(), "REFUND_UNCONFIRMED", r.reference(), "refund not listed by Paystack", null, at);
        Instant windowEnd = r.createdAt().plus(REFUND_MIN_AGE);
        Long answers = jdbc.queryForObject("SELECT count(*) FROM master.billing_audit_log WHERE action = 'REFUND_UNCONFIRMED' AND reference = ? "
                + "AND (after_state->>'refundId')::bigint = ?", Long.class, r.reference(), r.id());
        Long late = jdbc.queryForObject("SELECT count(*) FROM master.billing_audit_log WHERE action = 'REFUND_UNCONFIRMED' AND reference = ? "
                + "AND (after_state->>'refundId')::bigint = ? AND (after_state->>'at')::timestamptz > ?", Long.class, r.reference(), r.id(),
                java.sql.Timestamp.from(windowEnd));
        // an answer is stamped with now, so "one answer after the window" also means the window is over
        if (answers == null || answers < REFUND_MIN_ABSENT_ANSWERS || late == null || late < 1) {
            return false;
        }
        jdbc.update("UPDATE master.billing_refunds SET status = 'FAILED', completed_at = ? WHERE id = ? AND status = 'PENDING'",
                java.sql.Timestamp.from(now), r.id());
        audit.write(BillingActor.SYSTEM, r.tenantId(), r.tenantSlug(), "REFUND_FAILED", r.reference(), "NOT_RECEIVED", null, Map.of("refundId", r.id()));
        meters.counter("shopfi.billing.refund.released").increment();
        return true;
    }

    private void compareRefunds(BillingEnvironment env, Instant from, Instant to, long runId, int[] counts) {
        PaystackResult<List<RefundResult>> listed = paystack.listRefunds(env, from, null, PER_PAGE, 1);
        if (!(listed instanceof PaystackResult.Ok<List<RefundResult>> ok)) {
            throw new IllegalStateException("refund list unavailable");
        }
        for (RefundResult r : ok.value()) {
            if (r.transactionReference() == null || !BillingReferences.matchesEnvironment(r.transactionReference(), env)) {
                continue;
            }
            counts[0]++;
            String key = r.merchantNote();
            boolean known = key != null && Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM master.billing_refunds WHERE refund_key = ? AND environment = ?)", Boolean.class, key, env.name()));
            if (!known) {
                tx.executeWithoutResult(s -> {
                    if (findings.raise(env, "ORPHAN_REFUND", String.valueOf(r.id()), "refund", null, null, null, null, r.status(),
                            r.amountPesewas(), runId)) {
                        counts[2]++;
                    }
                });
                continue;
            }
            // a local PENDING request that Paystack already settled: heal through the same apply path as the event
            String event = "processed".equals(r.status()) ? "refund.processed" : "failed".equals(r.status()) ? "refund.failed" : null;
            if (event != null) {
                RefundApplyService.Outcome o = tx.execute(s -> refundApply.apply(env, event, r, BillingActor.SYSTEM));
                if (o == RefundApplyService.Outcome.COMPLETED || o == RefundApplyService.Outcome.FAILED) {
                    counts[1]++;
                } else if (o == RefundApplyService.Outcome.ALREADY_APPLIED && "refund.processed".equals(event) && Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM master.billing_refunds WHERE refund_key = ? AND status = 'FAILED')", Boolean.class, key))) {
                    // BILL-06b: Paystack processed a refund we hold as FAILED (for example released as NOT_RECEIVED): never moved back, reported
                    tx.executeWithoutResult(s -> {
                        if (findings.raise(env, "STATUS_MISMATCH", r.transactionReference(), "refund-processed-after-failed:" + key, null, null, "FAILED",
                                null, r.status(), r.amountPesewas(), runId)) {
                            counts[2]++;
                        }
                    });
                } else if (o == RefundApplyService.Outcome.MISMATCH) {
                    tx.executeWithoutResult(s -> {
                        if (findings.raise(env, "ORPHAN_REFUND", String.valueOf(r.id()), "mismatch", null, null, null, null, r.status(),
                                r.amountPesewas(), runId)) {
                            counts[2]++;
                        }
                    });
                }
            }
        }
    }

    /** Resolve a finding (reason 5..500 characters), audited; a resolved finding is 409 FINDING_ALREADY_RESOLVED. */
    public Map<String, Object> resolve(long id, String reason, BillingActor actor, com.example.perfume_budget.platform.billing.audit.BillingAuditService audit) {
        return tx.execute(s -> {
            var rows = jdbc.queryForList("SELECT status, reference, tenant_id, tenant_slug FROM master.billing_reconciliation_findings WHERE id = ? FOR UPDATE", id);
            if (rows.isEmpty()) {
                throw new com.example.perfume_budget.exception.ResourceNotFoundException("Not found");
            }
            if ("RESOLVED".equals(rows.get(0).get("status"))) {
                throw new com.example.perfume_budget.exception.ApiCodeException(org.springframework.http.HttpStatus.CONFLICT,
                        "FINDING_ALREADY_RESOLVED", "This finding is already resolved.");
            }
            jdbc.update("UPDATE master.billing_reconciliation_findings SET status = 'RESOLVED', resolved_at = now(), resolved_by = ?, "
                    + "resolution = ? WHERE id = ?", actor.email(), reason, id);
            audit.write(actor, (Long) rows.get(0).get("tenant_id"), (String) rows.get(0).get("tenant_slug"),
                    "RECONCILIATION_FINDING_RESOLVED", (String) rows.get(0).get("reference"), reason, null, Map.of("findingId", id));
            return Map.of("id", id);
        });
    }
}
