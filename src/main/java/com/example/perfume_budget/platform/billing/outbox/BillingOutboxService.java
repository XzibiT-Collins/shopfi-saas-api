package com.example.perfume_budget.platform.billing.outbox;

import com.example.perfume_budget.platform.billing.NotificationKind;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * Writer of the master notification outbox ({@code master.billing_outbox}, billing.md 16.1). BILL-02..05 call
 * {@link #enqueue} in the SAME transaction as the change that causes the mail, so a mail is never lost or sent for a
 * rolled-back change. Rows are unique by {@code (kind, dedupe_key)}: enqueueing twice is one mail. The payload is an
 * allow-list of plain variables; it never holds a card, an authorization or a secret.
 */
@Service
public class BillingOutboxService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;

    public BillingOutboxService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true when a row was created, false when the (kind, dedupeKey) already existed. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean enqueue(NotificationKind kind, String dedupeKey, long tenantId, Map<String, String> variables) {
        try {
            return jdbc.update("INSERT INTO master.billing_outbox (kind, dedupe_key, tenant_id, payload) VALUES (?,?,?,?::jsonb) "
                    + "ON CONFLICT (kind, dedupe_key) DO NOTHING", kind.name(), dedupeKey, tenantId, JSON.writeValueAsString(variables)) == 1;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("outbox payload is not serialisable");
        }
    }

    /**
     * An extended trial moves its reminders: the trial notices of the OLD trial end that are queued and not yet sent are dropped (the
     * reminder job schedules the new ones from the new end; their dedupe keys carry the end instant, so nothing is suppressed).
     * @return how many rows were dropped
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int cancelUnsentTrialNotices(long tenantId, java.time.Instant oldTrialEnd) {
        if (oldTrialEnd == null) {
            return 0;
        }
        long epoch = oldTrialEnd.getEpochSecond();
        return jdbc.update("DELETE FROM master.billing_outbox WHERE tenant_id = ? AND status = 'PENDING' AND ((kind = 'TRIAL_REMINDER' AND dedupe_key LIKE ?) "
                + "OR (kind = 'TRIAL_ENDS_TODAY' AND dedupe_key = ?))", tenantId, "trial-reminder:" + tenantId + ":" + epoch + ":%",
                "trial-ends-today:" + tenantId + ":" + epoch);
    }
}
