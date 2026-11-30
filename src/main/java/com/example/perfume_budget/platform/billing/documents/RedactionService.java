package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.exception.ResourceNotFoundException;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * The personal-data redaction OVERLAY (billing.md 10.6). It records ONE irreversible row per tenant in
 * {@code billing_redactions}; documents and ledger rows are never touched (their triggers would refuse). Readers apply the overlay when
 * a document is read or rendered ({@link DocumentViews}). The owner's e-mail, name and shop name are also removed from the master outbox
 * rows of the tenant. Audited as {@code PERSONAL_DATA_REDACTED} with the reason, in the same transaction.
 */
@Service
@NotPlanGated(reason = "platform-scope billing admin action on master tables")
public class RedactionService {

    public record Result(String tenantSlug, int documentsRedacted, int adjustmentsRedacted, Instant redactedAt) {
    }

    private final JdbcTemplate jdbc;
    private final BillingAuditService audit;
    private final BillingClock clock;

    public RedactionService(JdbcTemplate jdbc, BillingAuditService audit, BillingClock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * Idempotent: the same key and reason answers the stored result; another key on a tenant that is already redacted answers the
     * stored result too (irreversible, nothing more to do, no second audit row); a key used for a different tenant or reason is 409.
     */
    @Transactional
    public Result redact(String slug, String reason, String key, BillingActor actor) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM master.tenants WHERE slug = ?", Long.class, slug);
        if (ids.isEmpty()) {
            throw new ResourceNotFoundException("Tenant not found.");
        }
        long tenantId = ids.get(0);
        // serialise concurrent redactions of one tenant (the row does not exist yet, so a row lock cannot)
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, 0x5245444143L ^ tenantId);
        List<Object[]> used = jdbc.query("SELECT tenant_id, reason FROM master.billing_redactions WHERE idempotency_key = ?",
                (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)}, key);
        if (!used.isEmpty() && ((long) used.get(0)[0] != tenantId || !reason.equals(used.get(0)[1]))) {
            throw new ApiCodeException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "This Idempotency-Key was used for a different request.");
        }
        List<Result> existing = jdbc.query("SELECT tenant_slug, documents_redacted, adjustments_redacted, redacted_at FROM master.billing_redactions WHERE tenant_id = ?",
                (rs, i) -> new Result(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getTimestamp(4).toInstant().truncatedTo(ChronoUnit.SECONDS)), tenantId);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        int documents = jdbc.queryForObject("SELECT count(*) FROM master.billing_documents WHERE tenant_id = ?", Integer.class, tenantId);
        int adjustments = jdbc.queryForObject("SELECT count(*) FROM master.billing_adjustments WHERE tenant_id = ?", Integer.class, tenantId);
        Instant now = clock.now().truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("INSERT INTO master.billing_redactions (tenant_id, tenant_slug, reason, idempotency_key, redacted_by_id, redacted_by_email, "
                + "documents_redacted, adjustments_redacted, redacted_at) VALUES (?,?,?,?,?,?,?,?,?)", tenantId, slug, reason, key, actor.id(),
                actor.email(), documents, adjustments, Timestamp.from(now));
        // the outbox rows (never an append-only table): member-controlled variables out
        jdbc.update("UPDATE master.billing_outbox SET payload = payload - 'ownerEmail' - 'ownerName' - 'shopName' - 'email' WHERE tenant_id = ?", tenantId);
        audit.write(actor, tenantId, slug, "PERSONAL_DATA_REDACTED", null, reason, null,
                Map.of("documentsRedacted", documents, "adjustmentsRedacted", adjustments));
        return new Result(slug, documents, adjustments, now);
    }
}
