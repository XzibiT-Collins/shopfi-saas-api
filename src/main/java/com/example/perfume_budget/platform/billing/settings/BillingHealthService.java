package com.example.perfume_budget.platform.billing.settings;

import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.credentials.BillingCredential;
import com.example.perfume_budget.platform.billing.credentials.BillingCredentialRepository;
import com.example.perfume_budget.platform.billing.credentials.CredentialStatus;
import com.example.perfume_budget.platform.billing.settings.BillingViews.HealthView;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Platform-fault visibility (billing.md 4.4, 20.3 item 9, 20.6 / OWNER DECISION 2026-11-28 Option A): billing is PAUSED while
 * OUR Paystack keys of the active environment are rejected ({@code KEY_REJECTED}), or while billing is switched off but
 * billing-managed subscriptions exist ({@code BILLING_DISABLED}). Paused means shops keep FULL access with no ceiling, billing
 * jobs skip, nobody is charged a failure; what changes is VISIBILITY: the {@code health} block of the settings view (reason,
 * since, affected subscriptions), a persistent SUPER_ADMIN banner, an ERROR alert and an audit row on entering
 * ({@code BILLING_PAUSED}) and on leaving ({@code BILLING_RESUMED}).
 */
@Service
public class BillingHealthService {

    private static final Logger log = LoggerFactory.getLogger(BillingHealthService.class);

    private final BillingSettingsRepository settingsRepository;
    private final BillingCredentialRepository credentials;
    private final SubscriptionRepository subscriptions;
    private final BillingAuditService audit;
    private final JdbcTemplate jdbc;
    private final AtomicInteger pausedGauge = new AtomicInteger();

    public BillingHealthService(BillingSettingsRepository settingsRepository, BillingCredentialRepository credentials,
                                SubscriptionRepository subscriptions, BillingAuditService audit, JdbcTemplate jdbc, MeterRegistry meters) {
        this.settingsRepository = settingsRepository;
        this.credentials = credentials;
        this.subscriptions = subscriptions;
        this.audit = audit;
        this.jdbc = jdbc;
        Gauge.builder("shopfi.billing.paused", pausedGauge, AtomicInteger::get).register(meters);
    }

    /** The current health from the stored settings and credentials; {@code since} is when the state was entered. */
    @Transactional(readOnly = true)
    public HealthView current() {
        return compute(settingsRepository.row(), credentials.all(), storedSince());
    }

    HealthView compute(BillingSettings row, List<BillingCredential> creds, Instant storedSince) {
        for (BillingCredential c : creds) {
            if (c.getEnvironment() == row.getActiveEnvironment() && c.getStatus() == CredentialStatus.FAILED) {
                return new HealthView(true, "KEY_REJECTED", c.getStatusChangedAt(), subscriptions.countBillingManagedLive());
            }
        }
        int affected = subscriptions.countBillingManagedLive();
        if (!row.isBillingEnabled() && affected > 0) {
            return new HealthView(true, "BILLING_DISABLED", storedSince, affected);
        }
        return new HealthView(false, null, null, 0);
    }

    /**
     * Recomputes the health in the caller's transaction and, when the paused / resumed state or the reason changed since the
     * last time, writes the {@code BILLING_PAUSED} / {@code BILLING_RESUMED} audit row and raises the alert.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public HealthView refresh(BillingActor actor) {
        Map<String, Object> stored = jdbc.queryForMap("SELECT paused, reason, since FROM master.billing_health_state WHERE id = 1 FOR UPDATE");
        boolean wasPaused = Boolean.TRUE.equals(stored.get("paused"));
        String wasReason = (String) stored.get("reason");
        Instant since = stored.get("since") == null ? null : ((Timestamp) stored.get("since")).toInstant();
        HealthView now = compute(settingsRepository.row(), credentials.all(), since);
        if (now.paused() && (!wasPaused || !java.util.Objects.equals(wasReason, now.reason()))) {
            Instant at = now.since() != null ? now.since() : Instant.now();
            jdbc.update("UPDATE master.billing_health_state SET paused = TRUE, reason = ?, since = ? WHERE id = 1", now.reason(), Timestamp.from(at));
            audit.write(actor, null, null, "BILLING_PAUSED", null, now.reason(), null,
                    Map.of("reason", now.reason(), "affectedSubscriptions", now.affectedSubscriptions()));
            log.error("ALERT: billing is PAUSED ({}); {} subscription(s) keep full access until it resumes", now.reason(), now.affectedSubscriptions());
        } else if (!now.paused() && wasPaused) {
            jdbc.update("UPDATE master.billing_health_state SET paused = FALSE, reason = NULL, since = NULL WHERE id = 1");
            audit.write(actor, null, null, "BILLING_RESUMED", null, wasReason, null, Map.of("reason", wasReason == null ? "" : wasReason));
            log.warn("Billing RESUMED");
        }
        pausedGauge.set(now.paused() ? 1 : 0);
        return now;
    }

    private Instant storedSince() {
        List<Timestamp> s = jdbc.queryForList("SELECT since FROM master.billing_health_state WHERE id = 1", Timestamp.class);
        return s.isEmpty() || s.get(0) == null ? null : s.get(0).toInstant();
    }
}
