package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.platform.billing.state.BillingInterval;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * JDBC access to {@code master.billing_price_change_notices} (billing.md 6.4, BR-09): ONE notice per subscription; a newer save of
 * the plan REPLACES it (the notice clock restarts), a price back at the locked value drops it. The notice is not a ledger row:
 * it is plain scheduling data, deleted when it applies, when the subscription ends or when the plan price returns.
 */
@Repository
public class PriceChangeNotices {

    /** One notice: the price before and after for the subscription's interval, and when the new price may first apply. */
    public record Notice(long id, long tenantId, long planId, BillingInterval interval, long oldPricePesewas, long newPricePesewas,
                         Instant notifiedAt, Instant earliestEffectiveAt) {
    }

    private final JdbcTemplate jdbc;

    public PriceChangeNotices(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Notice> find(long tenantId) {
        return jdbc.query("SELECT id, tenant_id, plan_id, plan_interval, old_price_pesewas, new_price_pesewas, notified_at, "
                        + "earliest_effective_at FROM master.billing_price_change_notices WHERE tenant_id = ?",
                (rs, i) -> new Notice(rs.getLong(1), rs.getLong(2), rs.getLong(3), BillingInterval.valueOf(rs.getString(4)), rs.getLong(5),
                        rs.getLong(6), rs.getTimestamp(7).toInstant(), rs.getTimestamp(8).toInstant()), tenantId).stream().findFirst();
    }

    /**
     * Creates the notice of the tenant, REPLACING an earlier one (a newer save of the plan restarts the notice clock and is a new
     * notice with a new id, so its e-mail is not deduplicated against the first). Returns the new notice id.
     */
    public long replace(long tenantId, long planId, BillingInterval interval, long oldPrice, long newPrice, Instant notifiedAt,
                        Instant earliestEffectiveAt) {
        delete(tenantId);
        Long id = jdbc.queryForObject("INSERT INTO master.billing_price_change_notices (tenant_id, plan_id, plan_interval, old_price_pesewas, "
                + "new_price_pesewas, notified_at, earliest_effective_at) VALUES (?,?,?,?,?,?,?) RETURNING id", Long.class, tenantId, planId,
                interval.name(), oldPrice, newPrice, Timestamp.from(notifiedAt), Timestamp.from(earliestEffectiveAt));
        return id == null ? -1 : id;
    }

    public void delete(long tenantId) {
        jdbc.update("DELETE FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId);
    }
}
