package com.app.platform.billing.outbox;

import com.app.entitlement.NotPlanGated;
import com.app.platform.billing.settings.BillingSettingsService;
import com.app.tenancy.TenantLinkBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Drains {@code master.billing_outbox} (billing.md 16.1): claim a bounded batch with a lease ({@code SKIP LOCKED}, status
 * SENDING), send to {@code tenants.owner_email}, mark DONE. A row whose send failed returns to PENDING with a backoff; after
 * {@value #MAX_ATTEMPTS} attempts it is FAILED and kept. A crash after the commit and before the send leaves a PENDING row (or an
 * expired SENDING lease) that the next drain sends. DONE rows are purged after 14 days. {@code emailEnabled[kind] = false}
 * completes the row without sending. The address and the body are never logged.
 */
@Service
@NotPlanGated(reason = "platform-scope billing outbox drain: master tables and MailTransport only, never a gated service")
public class BillingOutboxDrainer {

    private static final Logger log = LoggerFactory.getLogger(BillingOutboxDrainer.class);
    static final int MAX_ATTEMPTS = 8;
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Row(long id, String kind, long tenantId, String payload, int attempts) {
    }

    private final JdbcTemplate jdbc;
    private final BillingMailService mail;
    private final BillingSettingsService settings;

    private final MailAttachmentProvider attachments;
    /** EMAIL-01: builds the store's own origin, so the billing button opens {@code https://<store>/admin/settings/billing}. */
    private final TenantLinkBuilder links;

    public BillingOutboxDrainer(JdbcTemplate jdbc, BillingMailService mail, BillingSettingsService settings) {
        this(jdbc, mail, settings, (MailAttachmentProvider) null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BillingOutboxDrainer(JdbcTemplate jdbc, BillingMailService mail, BillingSettingsService settings,
                                org.springframework.beans.factory.ObjectProvider<MailAttachmentProvider> attachments,
                                org.springframework.beans.factory.ObjectProvider<TenantLinkBuilder> links) {
        this(jdbc, mail, settings, attachments == null ? null : attachments.getIfAvailable(), links == null ? null : links.getIfAvailable());
    }

    public BillingOutboxDrainer(JdbcTemplate jdbc, BillingMailService mail, BillingSettingsService settings, MailAttachmentProvider attachments) {
        this(jdbc, mail, settings, attachments, null);
    }

    public BillingOutboxDrainer(JdbcTemplate jdbc, BillingMailService mail, BillingSettingsService settings, MailAttachmentProvider attachments,
                                TenantLinkBuilder links) {
        this.jdbc = jdbc;
        this.mail = mail;
        this.settings = settings;
        this.attachments = attachments;
        this.links = links;
    }

    /** One drain round; returns the number of rows sent. */
    public int drain(int limit) {
        List<Row> rows = jdbc.query("WITH c AS (SELECT id FROM master.billing_outbox WHERE status IN ('PENDING','SENDING') "
                        + "AND next_attempt_at <= now() ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED) "
                        + "UPDATE master.billing_outbox o SET status = 'SENDING', attempts = o.attempts + 1, "
                        + "next_attempt_at = now() + interval '5 minutes' FROM c WHERE o.id = c.id "
                        + "RETURNING o.id, o.kind, o.tenant_id, o.payload::text, o.attempts",
                (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getInt(5)), limit);
        int sent = 0;
        Map<String, Boolean> enabled = settings.current().emailEnabled();
        for (Row r : rows) {
            try {
                if (Boolean.FALSE.equals(enabled.get(r.kind()))) {
                    done(r.id());
                    continue;
                }
                List<String[]> to = jdbc.query("SELECT owner_email, slug FROM master.tenants WHERE id = ?",
                        (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, r.tenantId());
                if (to.isEmpty()) {
                    done(r.id()); // the tenant is gone: nobody to notify
                    continue;
                }
                Map<String, String> vars = variables(r.payload());
                billingLink(vars, to.get(0)[1]);
                mail.send(r.kind(), to.get(0)[0], vars, attachments == null ? List.of() : attachments.attachmentsFor(r.kind(), r.tenantId(), vars));
                done(r.id());
                sent++;
            } catch (RuntimeException | java.io.IOException e) {
                log.warn("Billing outbox row {} was not sent ({}); attempt {}", r.id(), e.getClass().getSimpleName(), r.attempts());
                if (r.attempts() >= MAX_ATTEMPTS) {
                    jdbc.update("UPDATE master.billing_outbox SET status = 'FAILED' WHERE id = ?", r.id());
                } else {
                    jdbc.update("UPDATE master.billing_outbox SET status = 'PENDING', next_attempt_at = now() + make_interval(secs => ?) WHERE id = ?",
                            Math.min(3600L, 30L << Math.min(r.attempts(), 7)), r.id());
                }
            }
        }
        jdbc.update("DELETE FROM master.billing_outbox WHERE status = 'DONE' AND sent_at < now() - interval '14 days'");
        return sent;
    }

    /**
     * EMAIL-01: every billing mail links to the store's billing page on the store's own origin (the payload holds a bare
     * path, or nothing). Without a resolvable origin the payload is left as it is (the mail then names the page in words).
     */
    private void billingLink(Map<String, String> vars, String slug) {
        if (links == null || slug == null) {
            return;
        }
        String current = vars.get("billingUrl");
        if (current != null && (current.startsWith("https://") || current.startsWith("http://"))) {
            return;
        }
        try {
            links.origin(slug).ifPresent(o -> vars.put("billingUrl", o + BILLING_PATH));
        } catch (RuntimeException e) {
            log.warn("Billing link of a tenant not resolvable ({}); the mail names the page in words", e.getClass().getSimpleName());
        }
    }

    static final String BILLING_PATH = "/admin/settings/billing";

    public int depth() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM master.billing_outbox WHERE status IN ('PENDING','SENDING')", Integer.class);
        return n == null ? 0 : n;
    }

    private void done(long id) {
        jdbc.update("UPDATE master.billing_outbox SET status = 'DONE', sent_at = now() WHERE id = ?", id);
    }

    private static Map<String, String> variables(String payload) throws java.io.IOException {
        JsonNode n = JSON.readTree(payload);
        Map<String, String> m = new LinkedHashMap<>();
        n.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().isNull() ? null : e.getValue().asText()));
        return m;
    }
}
