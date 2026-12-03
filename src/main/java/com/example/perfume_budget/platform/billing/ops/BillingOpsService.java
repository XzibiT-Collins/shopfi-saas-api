package com.example.perfume_budget.platform.billing.ops;

import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.exception.BadRequestException;
import com.example.perfume_budget.exception.ResourceNotFoundException;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read side and small writes of the platform console for BILL-01b data: the billing audit, the webhook event health and the
 * reconciliation findings (billing.md 11.5, 12.7, 13). Rows never carry a payload body.
 */
@Service
public class BillingOpsService {

    static final int MAX_SIZE = 100;
    static final int MAX_PAGE = 1_000_000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final BillingAuditService audit;

    public BillingOpsService(JdbcTemplate jdbc, BillingAuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public record Paged(List<Map<String, Object>> items, int page, int size, long totalElements, int totalPages) {
    }

    static int[] paging(Integer page, Integer size) {
        int p = page == null ? 0 : page;
        if (p < 0 || p > MAX_PAGE) {
            throw new BadRequestException("page must be between 0 and " + MAX_PAGE);
        }
        if (size != null && size < 1) {
            throw new BadRequestException("size must be >= 1");
        }
        return new int[]{p, size == null ? 20 : Math.min(size, MAX_SIZE)};
    }

    private Paged page(String from, String where, List<Object> args, String orderBy, int[] pg,
                       org.springframework.jdbc.core.RowMapper<Map<String, Object>> mapper, String cols) {
        Long total = jdbc.queryForObject("SELECT count(*) FROM " + from + where, Long.class, args.toArray());
        List<Object> a = new ArrayList<>(args);
        a.add(pg[1]);
        a.add((long) pg[0] * pg[1]);
        List<Map<String, Object>> items = jdbc.query("SELECT " + cols + " FROM " + from + where + " ORDER BY " + orderBy + " LIMIT ? OFFSET ?", mapper, a.toArray());
        long t = total == null ? 0 : total;
        return new Paged(items, pg[0], pg[1], t, (int) Math.ceil(t / (double) pg[1]));
    }

    // ------------------------------------------------------------------------------------------ audit

    @Transactional(readOnly = true)
    public Paged audit(String tenantSlug, String action, Instant from, Instant to, Integer page, Integer size) {
        int[] pg = paging(page, size);
        StringBuilder w = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (tenantSlug != null && !tenantSlug.isBlank()) {
            w.append(" AND tenant_slug = ?");
            args.add(tenantSlug);
        }
        if (action != null && !action.isBlank()) {
            w.append(" AND action = ?");
            args.add(action);
        }
        if (from != null) {
            w.append(" AND occurred_at >= ?");
            args.add(Timestamp.from(from));
        }
        if (to != null) {
            w.append(" AND occurred_at <= ?");
            args.add(Timestamp.from(to));
        }
        return page("master.billing_audit_log", w.toString(), args, "id DESC", pg, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("occurredAt", rs.getTimestamp("occurred_at").toInstant());
            m.put("actorType", rs.getString("actor_type"));
            long actorId = rs.getLong("actor_id");
            m.put("actorId", rs.wasNull() ? null : actorId);
            m.put("actorEmail", rs.getString("actor_email"));
            long tenantId = rs.getLong("tenant_id");
            m.put("tenantId", rs.wasNull() ? null : tenantId);
            m.put("tenantSlug", rs.getString("tenant_slug"));
            m.put("action", rs.getString("action"));
            m.put("reference", rs.getString("reference"));
            m.put("reason", rs.getString("reason"));
            m.put("before", json(rs.getString("before_state")));
            m.put("after", json(rs.getString("after_state")));
            return m;
        }, "id, occurred_at, actor_type, actor_id, actor_email, tenant_id, tenant_slug, action, reference, reason, before_state::text AS before_state, after_state::text AS after_state");
    }

    private static JsonNode json(String s) {
        return BillingAuditService.parse(s);
    }

    // ------------------------------------------------------------------------------------------ webhook events

    @Transactional(readOnly = true)
    public Paged webhookEvents(String environment, String status, String eventType, Integer page, Integer size) {
        int[] pg = paging(page, size);
        StringBuilder w = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (environment != null && !environment.isBlank()) {
            w.append(" AND environment = ?");
            args.add(environment.toUpperCase(java.util.Locale.ROOT));
        }
        if (status != null && !status.isBlank()) {
            w.append(" AND status = ?");
            args.add(status.toUpperCase(java.util.Locale.ROOT));
        }
        if (eventType != null && !eventType.isBlank()) {
            w.append(" AND event_type = ?");
            args.add(eventType);
        }
        return page("master.billing_webhook_events", w.toString(), args, "id DESC", pg, (rs, i) -> event(rs),
                "id, environment, event_type, status, attempts, failure_class, reference, dedupe_key, received_at, processed_at");
    }

    private static Map<String, Object> event(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("environment", rs.getString("environment"));
        m.put("eventType", rs.getString("event_type"));
        m.put("status", rs.getString("status"));
        m.put("attempts", rs.getInt("attempts"));
        m.put("failureClass", rs.getString("failure_class"));
        m.put("reference", rs.getString("reference"));
        m.put("dedupeKey", rs.getString("dedupe_key"));
        m.put("receivedAt", rs.getTimestamp("received_at").toInstant());
        m.put("processedAt", rs.getTimestamp("processed_at") == null ? null : rs.getTimestamp("processed_at").toInstant());
        return m;
    }

    /** Re-queues a FAILED event (audited); any other status is 409 WEBHOOK_EVENT_NOT_RETRYABLE. */
    @Transactional
    public Map<String, Object> retryEvent(long id, BillingActor actor) {
        List<String> st = jdbc.queryForList("SELECT status FROM master.billing_webhook_events WHERE id = ? FOR UPDATE", String.class, id);
        if (st.isEmpty()) {
            throw new ResourceNotFoundException("Not found");
        }
        if (!st.get(0).equals("FAILED")) {
            throw new ApiCodeException(HttpStatus.CONFLICT, "WEBHOOK_EVENT_NOT_RETRYABLE", "Only failed events can be retried.");
        }
        jdbc.update("UPDATE master.billing_webhook_events SET status = 'RECEIVED', attempts = 0, failure_class = NULL, processed_at = NULL, "
                + "next_attempt_at = now() WHERE id = ?", id);
        audit.write(actor, null, null, "WEBHOOK_EVENT_RETRIED", null, null, null, Map.of("eventId", id));
        return jdbc.query("SELECT id, environment, event_type, status, attempts, failure_class, reference, dedupe_key, received_at, processed_at "
                + "FROM master.billing_webhook_events WHERE id = ?", (rs, i) -> event(rs), id).get(0);
    }

    // ------------------------------------------------------------------------------------------ findings and runs

    @Transactional(readOnly = true)
    public Paged findings(String status, String type, String environment, Integer page, Integer size) {
        int[] pg = paging(page, size);
        StringBuilder w = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        for (String[] f : new String[][]{{"status", status}, {"type", type}, {"environment", environment}}) {
            if (f[1] != null && !f[1].isBlank()) {
                w.append(" AND ").append(f[0]).append(" = ?");
                args.add(f[1].toUpperCase(java.util.Locale.ROOT));
            }
        }
        return page("master.billing_reconciliation_findings", w.toString(), args, "id DESC", pg, (rs, i) -> finding(rs),
                "id, type, status, environment, reference, tenant_slug, local_status, local_amount, remote_status, remote_amount, detected_at, run_id, resolved_at, resolved_by, resolution");
    }

    public Map<String, Object> finding(long id) {
        List<Map<String, Object>> l = jdbc.query("SELECT id, type, status, environment, reference, tenant_slug, local_status, local_amount, "
                + "remote_status, remote_amount, detected_at, run_id, resolved_at, resolved_by, resolution "
                + "FROM master.billing_reconciliation_findings WHERE id = ?", (rs, i) -> finding(rs), id);
        if (l.isEmpty()) {
            throw new ResourceNotFoundException("Not found");
        }
        return l.get(0);
    }

    private static Map<String, Object> finding(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("type", rs.getString("type"));
        m.put("status", rs.getString("status"));
        m.put("environment", rs.getString("environment"));
        m.put("reference", rs.getString("reference"));
        m.put("tenantSlug", rs.getString("tenant_slug"));
        m.put("local", side(rs.getString("local_status"), rs, "local_amount"));
        m.put("remote", side(rs.getString("remote_status"), rs, "remote_amount"));
        m.put("detectedAt", rs.getTimestamp("detected_at").toInstant());
        long run = rs.getLong("run_id");
        m.put("runId", rs.wasNull() ? null : run);
        m.put("resolvedAt", rs.getTimestamp("resolved_at") == null ? null : rs.getTimestamp("resolved_at").toInstant());
        m.put("resolvedBy", rs.getString("resolved_by"));
        m.put("resolution", rs.getString("resolution"));
        return m;
    }

    /** The side's status when the provider (or our row) gave an amount but no status (PLAN-08e). */
    static final String UNKNOWN_STATUS = "unknown";

    private static Map<String, Object> side(String status, java.sql.ResultSet rs, String amountCol) throws java.sql.SQLException {
        long amount = rs.getLong(amountCol);
        boolean none = rs.wasNull();
        if (status == null && none) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status == null ? UNKNOWN_STATUS : status); // PLAN-08e: never null (billing.md 13, FindingSide.status is a string)
        m.put("amountPesewas", none ? null : amount);
        return m;
    }

    /** The reason is plain text, 5..500 characters after trimming (billing.md 13). */
    public static String requireReason(String reason) {
        String r = reason == null ? "" : reason.trim();
        if (r.length() < 5 || r.length() > 500 || r.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029)) {
            throw new PlanValidationException("reason", "must be 5 to 500 characters of plain text");
        }
        return r;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> runs() {
        List<Map<String, Object>> runs = jdbc.query("SELECT id, kind, environment, trigger, started_at, finished_at, status, checked, healed, findings "
                + "FROM master.billing_reconciliation_runs ORDER BY id DESC LIMIT 50", (rs, i) -> run(rs));
        Long open = jdbc.queryForObject("SELECT count(*) FROM master.billing_reconciliation_findings WHERE status = 'OPEN'", Long.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runs", runs);
        out.put("openFindings", open == null ? 0 : open);
        return out;
    }

    public static Map<String, Object> run(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("kind", rs.getString("kind"));
        m.put("environment", rs.getString("environment"));
        m.put("trigger", rs.getString("trigger"));
        m.put("startedAt", rs.getTimestamp("started_at").toInstant());
        m.put("finishedAt", rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant());
        m.put("status", rs.getString("status"));
        m.put("checked", rs.getInt("checked"));
        m.put("healed", rs.getInt("healed"));
        m.put("findings", rs.getInt("findings"));
        return m;
    }
}
