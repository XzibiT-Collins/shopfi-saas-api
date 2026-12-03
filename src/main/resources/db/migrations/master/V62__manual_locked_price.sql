-- PLAN-08f (review Q-1 of PR #91, coordinator decision 2026-12-03): the locked price of a MANUAL row is authoritative, it is
-- "what the store pays" (billing.md 7.13.7). From now on the free store is created with 0 and every PLAN-01 bridge plan move on a
-- MANUAL row writes the target plan's current catalog price. This backfills the MANUAL, non-complimentary rows that still have no
-- locked price (legacy rows materialised by the bridge, free stores opened by PLAN-08d) with their current plan's catalog price for
-- their interval (the annual price derived as PlanPricing.derive: round_half_up(monthly * 12 * (100 - discount) / 100)).
-- Nothing is charged or displayed differently: every reader of a NULL locked price fell back to this same catalog price, or to 0
-- only where the mode is PAYSTACK (MRR, risk, the trial-end charge), which these MANUAL rows are not. Rows with a price, PAYSTACK
-- rows and complimentary grants are untouched; no transition, audit or history row is written (no state changes).
UPDATE tenant_subscriptions s
SET locked_price_pesewas = CASE
        WHEN s.billing_interval = 'ANNUAL'
            THEN ROUND((p.monthly_price_pesewas * 12 * (100 - p.annual_discount_percent))::numeric / 100)::bigint
        ELSE p.monthly_price_pesewas END
FROM plans p
WHERE p.id = s.plan_id
  AND s.billing_mode = 'MANUAL'
  AND NOT s.complimentary
  AND s.locked_price_pesewas IS NULL;
