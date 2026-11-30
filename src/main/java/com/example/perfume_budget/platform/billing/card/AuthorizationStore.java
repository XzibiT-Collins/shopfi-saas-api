package com.example.perfume_budget.platform.billing.card;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.credentials.BillingSecretCipher;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Authorization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * {@code master.billing_authorizations} (billing.md 9.5, 9.5.1). The {@code authorization_code} is AES-GCM ciphertext bound
 * (AAD) to its environment and reference; only a keyed HMAC of the card signature is kept; a DEACTIVATED row holds neither
 * (CHECK constraint). The decrypted code lives only inside {@link ChargeToken} for the duration of one Paystack call.
 */
@Repository
public class AuthorizationStore {

    /** Display data of the default card (never the code, never the fingerprint). */
    public record CardView(long id, String brand, String last4, int expMonth, int expYear, String bank) {
    }

    /** The decrypted charge token; its toString prints nothing of it. */
    public record ChargeToken(long id, String chargeCode) {
        @Override
        public String toString() {
            return "ChargeToken[id=" + id + "]";
        }
    }

    private final JdbcTemplate jdbc;
    private final BillingSecretCipher cipher;
    private final CardHasher hasher;

    public AuthorizationStore(JdbcTemplate jdbc, BillingSecretCipher cipher, CardHasher hasher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.hasher = hasher;
    }

    public static String aad(BillingEnvironment env, String reference) {
        return BillingSecretCipher.aad("billing_authorizations", env.name() + ":" + reference, "authorization_code");
    }

    /**
     * Stores the authorization as the tenant's default; a previous default becomes REPLACED (its code is erased by the
     * cleanup after Paystack deactivated it). Idempotent per (environment, reference).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public long storeDefault(long tenantId, BillingEnvironment env, String reference, Authorization a) {
        List<Long> existing = jdbc.queryForList("SELECT id FROM master.billing_authorizations WHERE environment = ? AND reference = ?",
                Long.class, env.name(), reference);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        jdbc.update("UPDATE master.billing_authorizations SET status = 'REPLACED', is_default = FALSE, updated_at = now(), "
                + "deactivation_next_at = now() WHERE tenant_id = ? AND environment = ? AND status = 'ACTIVE'", tenantId, env.name());
        String signatureHmac = a.signature() == null || a.signature().isBlank() ? null : hasher.card(env, a.signature());
        Long id = jdbc.queryForObject("INSERT INTO master.billing_authorizations (tenant_id, environment, authorization_code_encrypted, "
                        + "reusable, channel, card_brand, last4, exp_month, exp_year, bank, signature_hmac, is_default, status, reference) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?, TRUE, 'ACTIVE', ?) RETURNING id", Long.class, tenantId, env.name(),
                cipher.encrypt(a.code(), aad(env, reference)), a.reusable(), a.channel(), clip(a.brand(), 30), clip(a.last4(), 4),
                clip(a.expMonth(), 2), clip(a.expYear(), 4), clip(a.bank(), 80), signatureHmac, reference);
        return id == null ? -1 : id;
    }

    private static String clip(String s, int max) {
        return s == null ? null : (s.length() > max ? s.substring(0, max) : s);
    }

    public Optional<CardView> defaultCard(long tenantId, BillingEnvironment env) {
        return jdbc.query("SELECT id, card_brand, last4, exp_month, exp_year, bank FROM master.billing_authorizations "
                        + "WHERE tenant_id = ? AND environment = ? AND is_default AND status = 'ACTIVE'",
                (rs, i) -> new CardView(rs.getLong(1), rs.getString(2), rs.getString(3), toInt(rs.getString(4)), toInt(rs.getString(5)),
                        rs.getString(6)), tenantId, env.name()).stream().findFirst();
    }

    public Optional<CardView> byId(long id) {
        return jdbc.query("SELECT id, card_brand, last4, exp_month, exp_year, bank FROM master.billing_authorizations WHERE id = ?",
                (rs, i) -> new CardView(rs.getLong(1), rs.getString(2), rs.getString(3), toInt(rs.getString(4)), toInt(rs.getString(5)),
                        rs.getString(6)), id).stream().findFirst();
    }

    private static int toInt(String s) {
        try {
            return s == null ? 0 : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The decrypted code of the tenant's default ACTIVE authorization; empty when there is none (never a deactivated one). */
    public Optional<ChargeToken> chargeToken(long tenantId, BillingEnvironment env) {
        return jdbc.query("SELECT id, reference, authorization_code_encrypted FROM master.billing_authorizations WHERE tenant_id = ? "
                        + "AND environment = ? AND is_default AND status = 'ACTIVE' AND reusable AND authorization_code_encrypted IS NOT NULL",
                (rs, i) -> new ChargeToken(rs.getLong(1), cipher.decrypt(rs.getString(3), aad(env, rs.getString(2)))),
                tenantId, env.name()).stream().findFirst();
    }

    public boolean hasActiveCard(long tenantId, BillingEnvironment env) {
        return defaultCard(tenantId, env).isPresent();
    }

    public Optional<String> signatureHmac(long id) {
        return jdbc.queryForList("SELECT signature_hmac FROM master.billing_authorizations WHERE id = ?", String.class, id).stream()
                .filter(java.util.Objects::nonNull).findFirst();
    }
}
