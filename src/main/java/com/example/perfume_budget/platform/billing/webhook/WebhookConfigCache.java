package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.paystack.CredentialAccess;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What the public webhook needs on every call: the DECRYPTED secret of each environment and the IP allow-list. Reading them
 * costs a database round trip and an AES-GCM decrypt, which an unauthenticated caller must not be able to trigger in a loop:
 * the receiver rejects a malformed signature header BEFORE touching this class, and this class holds the values for a bounded
 * lifetime. Every credentials or settings write (and an environment change, key rotation, key rejection) calls
 * {@link #invalidate()}, so a change takes effect on the next webhook of the same instance; another instance sees it within
 * the lifetime. The secret is never logged and never leaves this object except to the signature check.
 */
@Component
@com.example.perfume_budget.entitlement.NotPlanGated(reason = "platform-scope cache of billing configuration: no tenant, no gated service")
public class WebhookConfigCache {

    private record Snapshot(Map<BillingEnvironment, Optional<String>> secrets, boolean allowListEnabled, List<String> allowList, long loadedAtNanos) {
        /** Holds DECRYPTED secrets: never print them. */
        @Override
        public String toString() {
            return "Snapshot[**redacted**]";
        }
    }

    private final CredentialAccess credentials;
    private final BillingSettingsService settings;
    private final long lifetimeNanos;
    private volatile Snapshot snapshot;
    private volatile long generation;

    public WebhookConfigCache(@org.springframework.context.annotation.Lazy CredentialAccess credentials,
                              @org.springframework.context.annotation.Lazy BillingSettingsService settings,
                              @Value("${billing.webhook.config-cache-seconds:30}") long lifetimeSeconds) {
        this.credentials = credentials;
        this.settings = settings;
        this.lifetimeNanos = Duration.ofSeconds(Math.max(1, Math.min(lifetimeSeconds, 300))).toNanos();
    }

    /**
     * Every settings / credentials write calls this inside its transaction. The cache is dropped at once AND again after the
     * commit (a reload that raced the write could otherwise keep the pre-commit values until the lifetime ends).
     */
    public void invalidateNowAndAfterCommit() {
        invalidate();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            invalidate();
                        }
                    });
        }
    }

    /** Drops the cached secrets and allow-list: every write that can change them ends here. */
    public void invalidate() {
        generation++;
        snapshot = null;
    }

    public Optional<String> secret(BillingEnvironment env) {
        return current().secrets().get(env);
    }

    public boolean ipAllowed(String clientIp) {
        Snapshot s = current();
        return !s.allowListEnabled() || s.allowList().contains(clientIp);
    }

    private Snapshot current() {
        Snapshot s = snapshot;
        if (s != null && System.nanoTime() - s.loadedAtNanos() < lifetimeNanos) {
            return s;
        }
        long gen = generation;
        Map<BillingEnvironment, Optional<String>> secrets = new EnumMap<>(BillingEnvironment.class);
        for (BillingEnvironment e : BillingEnvironment.values()) {
            secrets.put(e, credentials.secretKey(e));
        }
        BillingSettingsData cfg = settings.current();
        Snapshot loaded = new Snapshot(secrets, cfg.webhookIpAllowlistEnabled(), List.copyOf(cfg.webhookIpAllowlist()), System.nanoTime());
        if (gen == generation) { // an invalidation during the load wins: the loaded values may already be stale
            snapshot = loaded;
        }
        return loaded;
    }
}
