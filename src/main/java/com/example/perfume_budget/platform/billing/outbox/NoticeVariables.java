package com.example.perfume_budget.platform.billing.outbox;

import com.example.perfume_budget.platform.billing.card.Money;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Builds the allow-listed template variables of billing mails (billing.md 16.1): {@code shopName}, {@code planName},
 * {@code amount} (a plain decimal from integer pesewas), dates as ISO instants. Never a card, an authorization or a secret.
 */
@Component
public class NoticeVariables {

    private final JdbcTemplate jdbc;

    public NoticeVariables(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A fresh variable map holding the tenant's {@code shopName}. */
    public Map<String, String> shop(long tenantId) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("shopName", jdbc.queryForObject("SELECT display_name FROM master.tenants WHERE id = ?", String.class, tenantId));
        return m;
    }

    public static String amount(long pesewas) {
        return Money.decimal(pesewas);
    }
}
