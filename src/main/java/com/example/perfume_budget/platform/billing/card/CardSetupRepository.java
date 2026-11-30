package com.example.perfume_budget.platform.billing.card;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/** {@code master.billing_card_setups}: one row per signup in the card step. The token is stored only as SHA-256. */
@Repository
public class CardSetupRepository {

    /** {@code tokenDigest} is the SHA-256 of the setup token, never the token. */
    public record Setup(long tenantId, String tokenDigest, Instant tokenExpiresAt, String status, BillingEnvironment environment,
                        boolean trialEligible, Boolean trialGranted, String reference, int failedAttempts, Long authorizationId,
                        Instant successAt, String emailDigest) {
        public boolean awaiting() {
            return status.equals("AWAITING_CARD");
        }

        @Override
        public String toString() {
            return "Setup[tenantId=" + tenantId + ", status=" + status + "]";
        }
    }

    private static final String COLS = "tenant_id, token_hash, token_expires_at, status, environment, trial_eligible, trial_granted, "
            + "reference, failed_attempts, authorization_id, success_at, email_hmac";

    private static final RowMapper<Setup> MAPPER = (rs, i) -> {
        Timestamp exp = rs.getTimestamp("token_expires_at");
        Timestamp ok = rs.getTimestamp("success_at");
        boolean granted = rs.getBoolean("trial_granted");
        Boolean grantedBox = rs.wasNull() ? null : granted;
        long auth = rs.getLong("authorization_id");
        Long authBox = rs.wasNull() ? null : auth;
        return new Setup(rs.getLong("tenant_id"), rs.getString("token_hash"), exp == null ? null : exp.toInstant(), rs.getString("status"),
                BillingEnvironment.valueOf(rs.getString("environment")), rs.getBoolean("trial_eligible"), grantedBox,
                rs.getString("reference"), rs.getInt("failed_attempts"), authBox, ok == null ? null : ok.toInstant(),
                rs.getString("email_hmac"));
    };

    private final JdbcTemplate jdbc;

    public CardSetupRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Setup> byTenant(long tenantId) {
        return jdbc.query("SELECT " + COLS + " FROM master.billing_card_setups WHERE tenant_id = ?", MAPPER, tenantId).stream().findFirst();
    }

    public Optional<Setup> lockByTenant(long tenantId) {
        return jdbc.query("SELECT " + COLS + " FROM master.billing_card_setups WHERE tenant_id = ? FOR UPDATE", MAPPER, tenantId)
                .stream().findFirst();
    }

    public Optional<Setup> byTokenDigest(String digest) {
        return jdbc.query("SELECT " + COLS + " FROM master.billing_card_setups WHERE token_hash = ?", MAPPER, digest).stream().findFirst();
    }

    /** A fresh token (a fresh OTP) replaces the old one; a stored card (CARD_ON_FILE) is kept. */
    public void upsertAwaiting(long tenantId, String tokenDigest, Instant expires, BillingEnvironment env, boolean trialEligible,
                               String emailDigest) {
        jdbc.update("INSERT INTO master.billing_card_setups (tenant_id, token_hash, token_expires_at, environment, trial_eligible, email_hmac) "
                        + "VALUES (?,?,?,?,?,?) ON CONFLICT (tenant_id) DO UPDATE SET token_hash = EXCLUDED.token_hash, "
                        + "token_expires_at = EXCLUDED.token_expires_at, environment = EXCLUDED.environment, "
                        + "trial_eligible = EXCLUDED.trial_eligible, email_hmac = EXCLUDED.email_hmac, failed_attempts = 0, "
                        + "reference = NULL, updated_at = now() WHERE master.billing_card_setups.status = 'AWAITING_CARD'",
                tenantId, tokenDigest, Timestamp.from(expires), env.name(), trialEligible, emailDigest);
    }

    public void invalidateToken(long tenantId) {
        jdbc.update("UPDATE master.billing_card_setups SET token_hash = NULL, token_expires_at = NULL, reference = NULL, updated_at = now() "
                + "WHERE tenant_id = ? AND status = 'AWAITING_CARD'", tenantId);
    }

    public void setReference(long tenantId, String reference) {
        jdbc.update("UPDATE master.billing_card_setups SET reference = ?, updated_at = now() WHERE tenant_id = ?", reference, tenantId);
    }

    public int addFailure(long tenantId) {
        Integer n = jdbc.queryForObject("UPDATE master.billing_card_setups SET failed_attempts = failed_attempts + 1, updated_at = now() "
                + "WHERE tenant_id = ? RETURNING failed_attempts", Integer.class, tenantId);
        return n == null ? 0 : n;
    }

    /** The token dies with the 5th failed attempt (5.4). */
    public void killToken(long tenantId) {
        jdbc.update("UPDATE master.billing_card_setups SET token_hash = NULL, updated_at = now() WHERE tenant_id = ?", tenantId);
    }

    public void markOnFile(long tenantId, long authorizationId, boolean trialGranted, Instant now) {
        jdbc.update("UPDATE master.billing_card_setups SET status = 'CARD_ON_FILE', authorization_id = ?, trial_granted = ?, success_at = ?, "
                + "updated_at = now() WHERE tenant_id = ?", authorizationId, trialGranted, Timestamp.from(now), tenantId);
    }

    /** After the replay window the token no longer authorizes anything (a success is single use). */
    public int expireSuccessTokens(Instant olderThan) {
        return jdbc.update("UPDATE master.billing_card_setups SET token_hash = NULL, token_expires_at = NULL WHERE status = 'CARD_ON_FILE' "
                + "AND token_hash IS NOT NULL AND success_at < ?", Timestamp.from(olderThan));
    }

    /** Setups of purged tenants (an abandoned signup) and of tenants whose provisioning finished a week ago. */
    public int deleteOrphansAndOld(Instant provisionedBefore) {
        return jdbc.update("DELETE FROM master.billing_card_setups s WHERE NOT EXISTS (SELECT 1 FROM master.tenants t WHERE t.id = s.tenant_id) "
                + "OR (s.status = 'CARD_ON_FILE' AND s.success_at < ? AND EXISTS (SELECT 1 FROM master.tenants t WHERE t.id = s.tenant_id "
                + "AND t.status = 'ACTIVE'))", Timestamp.from(provisionedBefore));
    }
}
