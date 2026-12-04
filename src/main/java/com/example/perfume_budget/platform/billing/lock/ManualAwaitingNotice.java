package com.example.perfume_budget.platform.billing.lock;

import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.card.Money;
import com.example.perfume_budget.platform.billing.member.MemberBillingGate;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.entitlement.NotPlanGated;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * PLAN-08g (billing.md 7.13.1, 7.13.5, 16.2; orchestrator default 2026-12-04, confirmed): a store provisioned WITHOUT the card step on a
 * plan without a trial is created AWAITING_PAYMENT / LOCKED as a MANUAL row (E21, PLAN-08c). When it is payable NOW (lockReason
 * PAYMENT_REQUIRED: billing on, the active environment's keys VERIFIED), its owner is sent FIRST_PAYMENT_REQUIRED once, in the same
 * transaction as the row (the console's Approve of a signup whose card step expired is the live case). Nothing is sent while billing is
 * off or the keys are not verified, and nothing is sent for stores locked before this release (only a row created here triggers it).
 */
@Component
@NotPlanGated(reason = "billing notice inside provisioning: master tables only")
public class ManualAwaitingNotice {

    static final String REASON = "NO_TRIAL_ON_PLAN";

    private final BillingSettingsService settings;
    private final MemberBillingGate gate;
    private final BillingOutboxService outbox;
    private final AuthorizationStore authorizations;
    private final JdbcTemplate jdbc;

    public ManualAwaitingNotice(BillingSettingsService settings, MemberBillingGate gate, BillingOutboxService outbox,
                                AuthorizationStore authorizations, JdbcTemplate jdbc) {
        this.settings = settings;
        this.gate = gate;
        this.outbox = outbox;
        this.authorizations = authorizations;
        this.jdbc = jdbc;
    }

    /** Called with the row E21 just created (caller's transaction). @return true when the e-mail was queued */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean created(long tenantId, SubState row) {
        if (row == null || row.mode() != BillingMode.MANUAL) {
            return false;
        }
        BillingSettingsData cfg = settings.current();
        if (StoreLock.reason(row, cfg.billingEnabled(), gate.usable(cfg)) != LockReason.PAYMENT_REQUIRED) {
            return false;
        }
        Map<String, Object> t = jdbc.queryForMap("SELECT t.display_name, p.name FROM master.tenants t JOIN master.plans p ON p.id = ? "
                + "WHERE t.id = ?", row.planId(), tenantId);
        long price = row.lockedPricePesewas() == null ? 0 : row.lockedPricePesewas();
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("shopName", String.valueOf(t.get("display_name")));
        vars.put("planName", String.valueOf(t.get("name")));
        vars.put("amount", Money.decimal(price));
        authorizations.defaultCard(tenantId, cfg.activeEnvironment()).ifPresent(c -> vars.put("cardLast4", c.last4()));
        vars.put("reason", REASON);
        vars.put("billingUrl", "/admin/settings/billing");
        return outbox.enqueue(NotificationKind.FIRST_PAYMENT_REQUIRED, "first-payment-required:" + tenantId, tenantId, vars);
    }
}
