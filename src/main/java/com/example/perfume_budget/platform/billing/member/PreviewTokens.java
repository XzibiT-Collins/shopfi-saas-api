package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.platform.billing.card.CardHasher;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The preview token of billing.md 9.6: opaque to the client, bound SERVER SIDE to tenant, target plan and interval, the exact charge,
 * the change instant and the subscription version, valid for 10 minutes, single use. It is a random 192-bit value (the schema
 * pattern {@code ^[A-Za-z0-9_-]{32,512}$}); only its SHA-256 is stored, and every lookup filters by tenant IN SQL, so a foreign,
 * tampered, expired or used token is simply "no such token". (Server-side binding is equivalent to an HMAC over the same fields:
 * nothing the client holds can be altered, and a stored token can be revoked.)
 */
@Repository
public class PreviewTokens {

    public static final Duration TTL = Duration.ofMinutes(10);
    private static final Pattern FORMAT = Pattern.compile("^pv_[A-Za-z0-9_-]{32}$");

    /** What a token binds. */
    public record Bound(long tenantId, long planId, BillingInterval interval, ChangeMath.Classification classification, long chargeNowPesewas,
                        Instant changeAt, int subscriptionVersion, Instant expiresAt) {
    }

    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    public PreviewTokens(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Issues a token (and drops this tenant's expired ones). Joins the caller's transaction when there is one. */
    public String issue(Bound b) {
        byte[] raw = new byte[24];
        random.nextBytes(raw);
        String token = "pv_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        jdbc.update("DELETE FROM master.billing_change_previews WHERE tenant_id = ? AND expires_at < now()", b.tenantId());
        jdbc.update("INSERT INTO master.billing_change_previews (token_hash, tenant_id, plan_id, plan_interval, classification, "
                        + "charge_now_pesewas, change_at, subscription_version, expires_at) VALUES (?,?,?,?,?,?,?,?,?)", CardHasher.sha256(token),
                b.tenantId(), b.planId(), b.interval().name(), b.classification().name(), b.chargeNowPesewas(), Timestamp.from(b.changeAt()),
                b.subscriptionVersion(), Timestamp.from(b.expiresAt()));
        return token;
    }

    /** Well-formed, belongs to the tenant, not expired at {@code now}; otherwise empty (the caller answers PREVIEW_TOKEN_INVALID). */
    public Optional<Bound> find(long tenantId, String token, Instant now) {
        if (token == null || !FORMAT.matcher(token).matches()) {
            return Optional.empty();
        }
        return jdbc.query("SELECT tenant_id, plan_id, plan_interval, classification, charge_now_pesewas, change_at, subscription_version, "
                        + "expires_at FROM master.billing_change_previews WHERE token_hash = ? AND tenant_id = ? AND expires_at > ?",
                (rs, i) -> new Bound(rs.getLong(1), rs.getLong(2), BillingInterval.valueOf(rs.getString(3)),
                        ChangeMath.Classification.valueOf(rs.getString(4)), rs.getLong(5), rs.getTimestamp(6).toInstant(), rs.getInt(7),
                        rs.getTimestamp(8).toInstant()), CardHasher.sha256(token), tenantId, Timestamp.from(now)).stream().findFirst();
    }

    /** Single use: removes the token. Call inside the transaction of the change so a rolled-back change keeps the token usable. */
    public void consume(String token) {
        jdbc.update("DELETE FROM master.billing_change_previews WHERE token_hash = ?", CardHasher.sha256(token));
    }
}
