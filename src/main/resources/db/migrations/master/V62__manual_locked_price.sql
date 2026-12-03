-- PLAN-08f (review Q-1 / Q-2 of PR #91, coordinator decision 2026-12-03): the locked price of an ACTIVE MANUAL row is authoritative,
-- it is "what the store pays" (billing.md 7.13.7). From now on the free store is created with 0, a materialised ACTIVE legacy row
-- gets its plan's catalog price and every PLAN-01 bridge plan move on an ACTIVE MANUAL row writes the target plan's current catalog
-- price. This backfills the ACTIVE, MANUAL, non-complimentary rows that still have no locked price (legacy rows materialised by the
-- bridge, free stores opened by PLAN-08d) with their current plan's catalog price for their interval (the annual price derived as
-- PlanPricing.derive: round_half_up(monthly * 12 * (100 - discount) / 100)).
-- Not backfilled (review Q-2): MANUAL trials, NO_CARD graces and ended rows. They get no price-change notice, so they keep following
-- the catalog until their first paid period (the NO_CARD-grace charge and a card added during the trial, E19, both charge the
-- catalog price of that moment). Rows with a price, PAYSTACK rows and complimentary grants are untouched; no transition, audit or
-- history row is written (no state changes). Nothing is charged differently: an ACTIVE MANUAL row is never charged by a job.
UPDATE tenant_subscriptions s
SET locked_price_pesewas = CASE
        WHEN s.billing_interval = 'ANNUAL'
            THEN ROUND((p.monthly_price_pesewas * 12 * (100 - p.annual_discount_percent))::numeric / 100)::bigint
        ELSE p.monthly_price_pesewas END
FROM plans p
WHERE p.id = s.plan_id
  AND s.billing_mode = 'MANUAL'
  AND s.lifecycle_status = 'ACTIVE'
  AND NOT s.complimentary
  AND s.locked_price_pesewas IS NULL;
