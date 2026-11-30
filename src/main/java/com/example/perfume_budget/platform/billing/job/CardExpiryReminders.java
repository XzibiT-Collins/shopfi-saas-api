package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The {@code CARD_EXPIRING} notice (billing.md 16.2, BILL-03 AC5): when the default card of a live, billed subscription expires this
 * month or next month, ONE e-mail is queued per card (dedupe key {@code card-expiring:{authorizationId}}, unique in the master outbox, so
 * a restart, a second instance or a later round never sends it twice and a REPLACED card is never mentioned). The in-app side is the
 * {@code CARD_EXPIRING} banner of the summary. Never carries the card number (only brand, last four and the expiry).
 */
@Service
@NotPlanGated(reason = "platform-scope billing job: master tables only, never a tenant schema or a gated service")
public class CardExpiryReminders {

    private final JdbcTemplate jdbc;
    private final BillingOutboxService outbox;
    private final TransactionTemplate tx;

    public CardExpiryReminders(JdbcTemplate jdbc, BillingOutboxService outbox, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(txManager);
    }

    private record Row(long authId, long tenantId, String brand, String last4, String month, String year, String shop) {
    }

    /** @return how many reminder rows were created in this round */
    public int schedule(Instant now, BillingEnvironment activeEnvironment, int limit) {
        YearMonth limitMonth = YearMonth.from(now.atZone(ZoneOffset.UTC)).plusMonths(1);
        List<Row> rows = jdbc.query("SELECT a.id, a.tenant_id, a.card_brand, a.last4, a.exp_month, a.exp_year, t.display_name "
                + "FROM master.billing_authorizations a JOIN master.tenant_subscriptions s ON s.tenant_id = a.tenant_id "
                + "JOIN master.tenants t ON t.id = a.tenant_id WHERE a.is_default AND a.status = 'ACTIVE' AND a.environment = ? "
                + "AND s.billing_mode = 'PAYSTACK' AND s.lifecycle_status IN ('TRIALING','ACTIVE','PAST_DUE') AND a.exp_month ~ '^[0-9]{1,2}$' "
                + "AND a.exp_year ~ '^[0-9]{4}$' AND NOT EXISTS (SELECT 1 FROM master.billing_outbox o WHERE o.kind = 'CARD_EXPIRING' "
                + "AND o.dedupe_key = 'card-expiring:' || a.id) ORDER BY a.id LIMIT ?", (rs, i) -> new Row(rs.getLong(1), rs.getLong(2),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)), activeEnvironment.name(), limit * 4);
        int created = 0;
        for (Row r : rows) {
            if (created >= limit) {
                break;
            }
            YearMonth exp;
            try {
                exp = YearMonth.of(Integer.parseInt(r.year()), Integer.parseInt(r.month()));
            } catch (RuntimeException e) {
                continue; // a malformed expiry is not a reminder
            }
            if (exp.isAfter(limitMonth)) {
                continue;
            }
            Boolean queued = tx.execute(st -> {
                Map<String, String> vars = new LinkedHashMap<>();
                vars.put("shopName", r.shop());
                vars.put("cardBrand", String.valueOf(r.brand()));
                vars.put("cardLast4", String.valueOf(r.last4()));
                vars.put("cardExpiry", String.format("%02d/%d", exp.getMonthValue(), exp.getYear()));
                return outbox.enqueue(NotificationKind.CARD_EXPIRING, "card-expiring:" + r.authId(), r.tenantId(), vars);
            });
            if (Boolean.TRUE.equals(queued)) {
                created++;
            }
        }
        return created;
    }
}
