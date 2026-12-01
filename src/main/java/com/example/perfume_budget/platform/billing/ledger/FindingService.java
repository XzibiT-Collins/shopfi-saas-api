package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Raises reconciliation findings (billing.md 13). A finding is unique per (environment, type, reference, fingerprint): a
 * resolved finding is not raised again for the same reference and state, an open one is not duplicated.
 */
@Service
public class FindingService {

    private final JdbcTemplate jdbc;
    private final BillingAuditService audit;
    private final MeterRegistry meters;

    public FindingService(JdbcTemplate jdbc, BillingAuditService audit, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.meters = meters;
    }

    /** @return true when a NEW finding row was created. */
    @Transactional(propagation = Propagation.REQUIRED)
    public boolean raise(BillingEnvironment env, String type, String reference, String fingerprint, Long tenantId, String tenantSlug,
                         String localStatus, Long localAmount, String remoteStatus, Long remoteAmount, Long runId) {
        List<Long> created = jdbc.query("INSERT INTO master.billing_reconciliation_findings (type, environment, reference, finding_key, "
                        + "tenant_id, tenant_slug, local_status, local_amount, remote_status, remote_amount, run_id) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (environment, type, reference, finding_key) DO NOTHING RETURNING id",
                (rs, i) -> rs.getLong(1), type, env.name(), reference, fingerprint, tenantId, tenantSlug, localStatus, localAmount,
                remoteStatus, remoteAmount, runId);
        if (created.isEmpty()) {
            return false;
        }
        meters.counter("shopfi.billing.reconcile.findings", "type", type, "env", env.name()).increment();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("type", type);
        after.put("environment", env.name());
        audit.write(BillingActor.SYSTEM, tenantId, tenantSlug, "RECONCILIATION_FINDING_RAISED", reference, null, null, after);
        return true;
    }

    /**
     * BILL-06b / BILL-07b QA-L2 (billing.md 11.6.1): Paystack processed a refund that we hold as FAILED (for example released as
     * NOT_RECEIVED). Nothing moves back; ONE {@code STATUS_MISMATCH} finding ({@code refund-processed-after-failed:<key>}, reference = the
     * transaction) reports it, whether reconciliation or the webhook sees it first. Call it when the apply answered ALREADY_APPLIED.
     * @return true when a NEW finding row was created
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public boolean refundProcessedAfterFailed(BillingEnvironment env, com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult r,
                                              Long runId) {
        String key = r.merchantNote();
        if (key == null || !"processed".equals(r.status()) || !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM master.billing_refunds WHERE refund_key = ? AND environment = ? AND status = 'FAILED')", Boolean.class,
                key, env.name()))) {
            return false;
        }
        return raise(env, "STATUS_MISMATCH", r.transactionReference(), "refund-processed-after-failed:" + key, null, null, "FAILED", null, r.status(),
                r.amountPesewas(), runId);
    }
}
