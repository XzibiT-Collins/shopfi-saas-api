package com.app.task;

import com.app.entitlement.NotPlanGated;
import com.app.platform.billing.webhook.BillingWebhookReceiver;
import com.app.service.GatewayResponseRedactor;
import com.app.utils.SafeStackTrace;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * PAY-02 AC3 retention: reduces stored payment provider bodies that are older than
 * {@code payment.gateway-response.retention-days} (default 30) to their whitelisted form.
 * <ul>
 *   <li><b>Every tenant schema</b> registered in {@code master.tenants}, whatever the tenant's status (a suspended or failed
 *       tenant's rows hold personal data too): {@code payments.gateway_response} rows created before the cutoff that do not
 *       carry the {@link GatewayResponseRedactor#MARKER} yet are rewritten with {@link GatewayResponseRedactor#redact}.</li>
 *   <li><b>Master</b>: {@code billing_webhook_events.payload} rows received before the cutoff and not yet marked
 *       {@code payload_minimal} are rewritten with {@link BillingWebhookReceiver#subject} (the identifiers the worker needs)
 *       and marked.</li>
 * </ul>
 * New rows are already reduced when they are written, so in steady state this job only marks; its first run is the one-time
 * clean-up of rows written before the reduction existed. <b>Idempotent and restartable</b>: a row is selected only while it is
 * unmarked and every UPDATE re-checks that (a concurrent run or a concurrent settlement never double-processes or clobbers),
 * so running it on several days, on several instances, or after a crash halfway is safe. Keyset batches of
 * {@code batch-size} rows, at most {@code max-rows-per-run} rows per run (the rest follows the next day). Logs counts only,
 * never a body, a reference or a value.
 */
@Slf4j
@Component
public class GatewayResponseRetentionJob {

    /** Same rule as TenantSchemaMigrator: the only names ever interpolated into SQL here. */
    private static final Pattern TENANT_SCHEMA = Pattern.compile("^tenant_[a-z0-9_]{3,40}$");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final boolean enabled;
    private final int retentionDays;
    private final int batchSize;
    private final int maxRowsPerRun;

    public GatewayResponseRetentionJob(JdbcTemplate jdbc, Clock systemClock,
                                       @Value("${payment.gateway-response.retention-enabled:true}") boolean enabled,
                                       @Value("${payment.gateway-response.retention-days:30}") int retentionDays,
                                       @Value("${payment.gateway-response.retention-batch-size:500}") int batchSize,
                                       @Value("${payment.gateway-response.retention-max-rows-per-run:100000}") int maxRowsPerRun) {
        this.jdbc = jdbc;
        this.clock = systemClock;
        this.enabled = enabled;
        this.retentionDays = Math.max(0, retentionDays);
        this.batchSize = Math.max(1, batchSize);
        this.maxRowsPerRun = Math.max(1, maxRowsPerRun);
    }

    /** Counts of one run. */
    public record Result(int paymentRows, int schemas, int failedSchemas, int webhookRows) {
    }

    @NotPlanGated(reason = "data-protection retention over stored provider bodies (all tenants and master); never plan-gated")
    @Scheduled(cron = "${payment.gateway-response.retention-cron:0 40 3 * * *}")
    public void scheduled() {
        if (!enabled) {
            return;
        }
        try {
            run();
        } catch (RuntimeException e) {
            log.error("Gateway response retention run failed; the next run retries: {}", SafeStackTrace.of(e));
        }
    }

    /** One run with the configured period (tests call it directly). */
    public Result run() {
        Duration age = Duration.ofDays(retentionDays);
        int[] budget = {maxRowsPerRun};
        LocalDateTime tenantCutoff = LocalDateTime.now(clock).minus(age); // payments.created_at is a local timestamp
        int rows = 0;
        int schemas = 0;
        int failed = 0;
        for (String schema : tenantSchemas()) {
            if (budget[0] <= 0) {
                break;
            }
            try {
                rows += reduceTenant(schema, tenantCutoff, budget);
                schemas++;
            } catch (RuntimeException e) {
                failed++;
                log.error("Gateway response retention failed for schema {}: {}", schema, SafeStackTrace.of(e));
            }
        }
        int webhook = 0;
        if (budget[0] > 0) {
            webhook = reduceMaster(Timestamp.from(clock.instant().minus(age)), budget);
        }
        log.info("Gateway response retention: {} payment row(s) reduced in {} schema(s) ({} failed), {} webhook event(s) reduced",
                rows, schemas, failed, webhook);
        return new Result(rows, schemas, failed, webhook);
    }

    private List<String> tenantSchemas() {
        List<String> names = jdbc.queryForList("SELECT t.schema_name FROM master.tenants t WHERE EXISTS (SELECT 1 FROM "
                + "information_schema.columns c WHERE c.table_schema = t.schema_name AND c.table_name = 'payments' "
                + "AND c.column_name = 'gateway_response') ORDER BY t.id", String.class);
        List<String> out = new ArrayList<>();
        for (String n : names) {
            if (n != null && TENANT_SCHEMA.matcher(n).matches()) {
                out.add(n);
            }
        }
        return out;
    }

    private record Row(long id, String body) {
    }

    private int reduceTenant(String schema, LocalDateTime cutoff, int[] budget) {
        String table = "\"" + schema + "\".payments";
        long after = 0;
        int done = 0;
        while (budget[0] > 0) {
            List<Row> batch = jdbc.query("SELECT id, gateway_response::text FROM " + table + " WHERE id > ? AND created_at < ? "
                            + "AND gateway_response IS NOT NULL AND gateway_response->>'" + GatewayResponseRedactor.MARKER
                            + "' IS NULL ORDER BY id LIMIT ?",
                    (rs, i) -> new Row(rs.getLong(1), rs.getString(2)), after, cutoff, Math.min(batchSize, budget[0]));
            if (batch.isEmpty()) {
                break;
            }
            List<Object[]> args = new ArrayList<>(batch.size());
            for (Row r : batch) {
                args.add(new Object[]{GatewayResponseRedactor.redact(r.body()), r.id()});
                after = r.id();
            }
            done += sum(jdbc.batchUpdate("UPDATE " + table + " SET gateway_response = CAST(? AS jsonb) WHERE id = ? "
                    + "AND gateway_response->>'" + GatewayResponseRedactor.MARKER + "' IS NULL", args));
            budget[0] -= batch.size();
            if (batch.size() < batchSize) {
                break;
            }
        }
        return done;
    }

    private record Event(long id, String type, String reference, String payload) {
    }

    private int reduceMaster(Timestamp cutoff, int[] budget) {
        long after = 0;
        int done = 0;
        while (budget[0] > 0) {
            List<Event> batch = jdbc.query("SELECT id, event_type, reference, payload FROM master.billing_webhook_events "
                            + "WHERE NOT payload_minimal AND id > ? AND received_at < ? ORDER BY id LIMIT ?",
                    (rs, i) -> new Event(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                    after, cutoff, Math.min(batchSize, budget[0]));
            if (batch.isEmpty()) {
                break;
            }
            List<Object[]> args = new ArrayList<>(batch.size());
            for (Event e : batch) {
                args.add(new Object[]{minimal(e), e.id()});
                after = e.id();
            }
            done += sum(jdbc.batchUpdate("UPDATE master.billing_webhook_events SET payload = ?, payload_minimal = TRUE "
                    + "WHERE id = ? AND NOT payload_minimal", args));
            budget[0] -= batch.size();
            if (batch.size() < batchSize) {
                break;
            }
        }
        return done;
    }

    /** The receiver's own minimal record for the stored event; from the row's columns when the payload is unreadable. */
    static String minimal(Event e) {
        JsonNode data = null;
        try {
            JsonNode root = e.payload() == null ? null : JSON.readTree(e.payload());
            if (root != null && root.isObject() && root.get("data") != null && root.get("data").isObject()) {
                data = root.get("data");
            }
        } catch (Exception ignored) {
            data = null;
        }
        if (data == null) {
            ObjectNode d = JSON.createObjectNode();
            if (e.reference() != null) {
                d.put("reference", e.reference());
            }
            data = d;
        }
        return BillingWebhookReceiver.subject(e.type(), data);
    }

    private static int sum(int[] counts) {
        int n = 0;
        for (int c : counts) {
            n += c > 0 ? c : 0;
        }
        return n;
    }
}
