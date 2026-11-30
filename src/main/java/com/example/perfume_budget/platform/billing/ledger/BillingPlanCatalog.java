package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.plan.PlanPricing;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Read-only view of the plan catalog for the billing code (master tables only): the FINAL price of a plan per interval
 * (billing.md 6.1, the annual price through the one {@link PlanPricing} function) and the plan snapshot of a payment. Billing
 * charges from the price lock or from these catalog prices at the moment of a change, never from a client value.
 */
@Service
public class BillingPlanCatalog {

    /** One catalog plan as billing needs it. */
    public record CatalogPlan(long id, String code, String name, long monthlyPricePesewas, int annualDiscountPercent, boolean active,
                              boolean isPublic) {
        public long price(BillingInterval interval) {
            return interval == BillingInterval.ANNUAL
                    ? PlanPricing.derive(monthlyPricePesewas, annualDiscountPercent).annualPricePesewas() : monthlyPricePesewas;
        }

        public long annualPricePesewas() {
            return price(BillingInterval.ANNUAL);
        }
    }

    private final JdbcTemplate jdbc;

    public BillingPlanCatalog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<CatalogPlan> find(long planId) {
        return jdbc.query("SELECT id, code, name, monthly_price_pesewas, annual_discount_percent, active, is_public FROM master.plans WHERE id = ?",
                (rs, i) -> new CatalogPlan(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getInt(5), rs.getBoolean(6),
                        rs.getBoolean(7)), planId).stream().findFirst();
    }

    /** The snapshot of {@code planId} for {@code interval} with the given FINAL price (the lock, or the catalog price at a change). */
    public PlanSnapshot snapshot(long planId, BillingInterval interval, long pricePesewas) {
        CatalogPlan p = find(planId).orElseThrow(() -> new IllegalStateException("plan " + planId + " does not exist"));
        return new PlanSnapshot(p.id(), p.code(), p.name(), interval, pricePesewas);
    }
}
