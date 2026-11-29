package com.example.perfume_budget.entitlement;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The real {@link TenantAccessStateSource} (BILL-01b): the billing projection columns of {@code master.tenants}
 * ({@code access_state}, {@code billing_managed}), written only by {@code SubscriptionStateService}. A tenant row that does
 * not exist reads as FULL / not managed (the caller already found the tenant row; this never grants anything extra).
 */
@Component
public class TenantsProjectionAccessStateSource implements TenantAccessStateSource {

    private final JdbcTemplate jdbc;

    public TenantsProjectionAccessStateSource(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Projection load(long tenantId) {
        List<Projection> rows = jdbc.query("SELECT access_state, billing_managed FROM master.tenants WHERE id = ?",
                (rs, i) -> new Projection(AccessState.valueOf(rs.getString(1)), rs.getBoolean(2)), tenantId);
        return rows.isEmpty() ? PRE_BILLING_PROJECTION : rows.get(0);
    }
}
