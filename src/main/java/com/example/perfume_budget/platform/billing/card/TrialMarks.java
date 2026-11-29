package com.example.perfume_budget.platform.billing.card;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code master.billing_trial_marks} (billing.md 5.7): insert-only keyed hashes of the owner e-mail and of the card
 * fingerprint, per environment. No method returns a hash and there is no query by tenant: the only question the store can
 * answer is "was this e-mail / card already given a trial in this environment".
 */
@Repository
public class TrialMarks {

    private final JdbcTemplate jdbc;
    private final CardHasher hasher;

    public TrialMarks(JdbcTemplate jdbc, CardHasher hasher) {
        this.jdbc = jdbc;
        this.hasher = hasher;
    }

    public boolean emailMarked(BillingEnvironment env, String email) {
        return exists(env, "EMAIL", hasher.email(env, email));
    }

    /** {@code cardDigest}: the keyed HMAC of the card signature ({@link CardHasher#card}). */
    public boolean cardMarked(BillingEnvironment env, String cardDigest) {
        return cardDigest != null && exists(env, "CARD", cardDigest);
    }

    private boolean exists(BillingEnvironment env, String kind, String digest) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM master.billing_trial_marks WHERE environment = ? "
                + "AND kind = ? AND mark_hmac = ?)", Boolean.class, env.name(), kind, digest));
    }

    /** Written when a trial STARTS (both marks); a repeat is a no-op. */
    public void mark(BillingEnvironment env, String emailDigest, String cardDigest) {
        insert(env, "EMAIL", emailDigest);
        if (cardDigest != null) {
            insert(env, "CARD", cardDigest);
        }
    }

    private void insert(BillingEnvironment env, String kind, String digest) {
        jdbc.update("INSERT INTO master.billing_trial_marks (environment, kind, mark_hmac) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                env.name(), kind, digest);
    }

    @Override
    public String toString() {
        return "TrialMarks";
    }
}
