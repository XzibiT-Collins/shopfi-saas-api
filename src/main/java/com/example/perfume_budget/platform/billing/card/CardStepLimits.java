package com.example.perfume_budget.platform.billing.card;

import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.exception.RateLimitExceededException;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/**
 * The card-step abuse limits of billing.md 5.8, counted in the DATABASE so several instances share them:
 * (a) a per-owner-e-mail daily cap on checkout initializations (UTC day), (b) a platform-wide decline-velocity alert and
 * (c) a platform-wide stop. (b) and (c) count ONLY Paystack declines and not-reusable authorizations (Security BILL-00 low:
 * initializations and abandoned checkouts do NOT count, so throwaway e-mails cannot trip the stop). The stop latches until a
 * SUPER_ADMIN resumes it (audited); declines before the resume do not count again.
 */
@Service
public class CardStepLimits {

    private static final Logger log = LoggerFactory.getLogger(CardStepLimits.class);
    public static final String CODE_PAUSED = "CARD_SETUP_PAUSED";

    private final JdbcTemplate jdbc;
    private final BillingClock clock;
    private final BillingAuditService audit;
    private final MeterRegistry meters;

    public CardStepLimits(JdbcTemplate jdbc, BillingClock clock, BillingAuditService audit, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.audit = audit;
        this.meters = meters;
    }

    public boolean paused() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT paused FROM master.billing_card_step_state WHERE id = 1", Boolean.class));
    }

    /** 503 CARD_SETUP_PAUSED while the platform stop is latched. */
    public void requireNotPaused() {
        if (paused()) {
            meters.counter("shopfi.billing.card.refused", "reason", "paused").increment();
            throw new ApiCodeException(HttpStatus.SERVICE_UNAVAILABLE, CODE_PAUSED, "Card setup is temporarily unavailable. Try again later.");
        }
    }

    /** Records one initialization and refuses (429 + Retry-After) above the per-e-mail daily cap. Runs in its own transaction. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordAttempt(String emailDigest, BillingSettingsData cfg) {
        Instant now = clock.now();
        Instant dayStart = now.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
        // one e-mail's attempts are serialised so the cap is exact under concurrency
        jdbc.query("SELECT pg_advisory_xact_lock(" + com.example.perfume_budget.service.AdvisoryLocks.BILLING + ", hashtext(?))", rs -> null, "card-attempt:" + emailDigest);
        Integer used = jdbc.queryForObject("SELECT count(*) FROM master.billing_card_step_events WHERE kind = 'ATTEMPT' AND email_hmac = ? "
                + "AND created_at >= ?", Integer.class, emailDigest, Timestamp.from(dayStart));
        if (used != null && used >= cfg.cardAttemptsPerEmailPerDay()) {
            long retry = Math.max(1, Duration.between(now, dayStart.plus(1, ChronoUnit.DAYS)).getSeconds());
            meters.counter("shopfi.billing.card.refused", "reason", "email-cap").increment();
            throw new RateLimitExceededException("Too many card attempts today. Try again tomorrow.", retry);
        }
        jdbc.update("INSERT INTO master.billing_card_step_events (kind, email_hmac, created_at) VALUES ('ATTEMPT', ?, ?)",
                emailDigest, Timestamp.from(now));
    }

    /**
     * A Paystack decline or a not-reusable authorization (reasons DECLINED, NOT_REUSABLE, NOT_CARD): counted for the alert and
     * the stop. Own transaction so the count survives a rolled-back caller.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordDecline(String emailDigest, BillingSettingsData cfg) {
        Instant now = clock.now();
        jdbc.update("INSERT INTO master.billing_card_step_events (kind, email_hmac, created_at) VALUES ('DECLINE', ?, ?)",
                emailDigest, Timestamp.from(now));
        meters.counter("shopfi.billing.card.declines").increment();
        Instant hourAgo = now.minus(1, ChronoUnit.HOURS);
        Timestamp since = jdbc.queryForObject("SELECT greatest(?::timestamptz, coalesce(resumed_at, '-infinity'::timestamptz)) "
                + "FROM master.billing_card_step_state WHERE id = 1", Timestamp.class, Timestamp.from(hourAgo));
        Integer declines = jdbc.queryForObject("SELECT count(*) FROM master.billing_card_step_events WHERE kind = 'DECLINE' AND created_at >= ?",
                Integer.class, since);
        int n = declines == null ? 0 : declines;
        if (n > cfg.cardDeclineAlertThresholdPerHour()) {
            meters.counter("shopfi.billing.card.decline.alert").increment();
            log.warn("Card declines in the last hour ({}) exceed the alert threshold", n);
        }
        if (n > cfg.cardSetupStopThresholdPerHour()) {
            lockStop(now, n);
        }
    }

    private void lockStop(Instant now, int declines) {
        int changed = jdbc.update("UPDATE master.billing_card_step_state SET paused = TRUE, since = ? WHERE id = 1 AND NOT paused", Timestamp.from(now));
        if (changed == 1) {
            meters.counter("shopfi.billing.card.setup.paused").increment();
            log.error("Card setup STOPPED: {} declines in the last hour; a SUPER_ADMIN must resume it", declines);
            audit.write(BillingActor.SYSTEM, null, null, "CARD_SETUP_PAUSED", null, "DECLINE_VELOCITY", null, Map.of("declinesLastHour", declines));
        }
    }

    /** SUPER_ADMIN resume (audited). Declines recorded so far no longer count. @return whether it was paused */
    @Transactional(propagation = Propagation.REQUIRED)
    public boolean resume(BillingActor actor, String reason) {
        boolean was = Boolean.TRUE.equals(jdbc.queryForObject("SELECT paused FROM master.billing_card_step_state WHERE id = 1 FOR UPDATE", Boolean.class));
        jdbc.update("UPDATE master.billing_card_step_state SET paused = FALSE, since = NULL, resumed_at = ? WHERE id = 1", Timestamp.from(clock.now()));
        audit.write(actor, null, null, "CARD_SETUP_RESUMED", null, reason, Map.of("wasPaused", was), Map.of("paused", false));
        return was;
    }

    public Map<String, Object> state() {
        return jdbc.queryForMap("SELECT paused, since, resumed_at FROM master.billing_card_step_state WHERE id = 1");
    }

    /** Housekeeping of the round: events older than two days are of no use to any window. */
    public int purgeOldEvents() {
        return jdbc.update("DELETE FROM master.billing_card_step_events WHERE created_at < now() - interval '2 days'");
    }
}
