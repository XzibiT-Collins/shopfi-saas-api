-- PLAN-07a: an optional free trial and the "awaiting first payment" lock (docs/api/billing.md 3, 5.5, 5.7, 7.13; plans.md 7).
-- A signup whose default plan has 0 trial days, or whose trial is withheld by oneTrialPerCard, is provisioned in the explicit
-- lifecycle AWAITING_PAYMENT with access LOCKED (no zero-length TRIALING any more). Nothing in this file changes an existing
-- row: a zero-length trial created before this migration stays an ordinary TRIALING row and is charged by the trial-end job as
-- before (billing.md 7.13 "Rows from before PLAN-07a").

-- ------------------------------------------------------------------------------------------------ tenant_subscriptions
-- 'AWAITING_PAYMENT' is 16 characters: widen the column (a varchar length increase is metadata only, no rewrite, the partial
-- indexes on the column stay valid).
ALTER TABLE tenant_subscriptions ALTER COLUMN lifecycle_status TYPE VARCHAR(20);

ALTER TABLE tenant_subscriptions DROP CONSTRAINT ck_tsub_lifecycle;
ALTER TABLE tenant_subscriptions
    ADD CONSTRAINT ck_tsub_lifecycle CHECK (lifecycle_status IN ('TRIALING', 'ACTIVE', 'PAST_DUE', 'CANCELED', 'EXPIRED', 'AWAITING_PAYMENT'));

ALTER TABLE tenant_subscriptions DROP CONSTRAINT ck_tsub_access;
ALTER TABLE tenant_subscriptions
    ADD CONSTRAINT ck_tsub_access CHECK (access_state IN ('FULL', 'GRACE', 'READ_ONLY', 'LOCKED'));

-- invariant 7 (billing.md 3.1): AWAITING_PAYMENT if and only if LOCKED; the money side is NONE (nothing tried yet), PENDING (the
-- member's charge is in flight) or FAILED (the last one was declined); never complimentary, never a scheduled cancellation, no
-- billing date (no job ever selects it) and no grace.
ALTER TABLE tenant_subscriptions
    ADD CONSTRAINT ck_tsub_inv7_awaiting_locked CHECK ((lifecycle_status = 'AWAITING_PAYMENT') = (access_state = 'LOCKED')),
    ADD CONSTRAINT ck_tsub_inv7_awaiting CHECK (lifecycle_status <> 'AWAITING_PAYMENT'
        OR (payment_status IN ('NONE', 'PENDING', 'FAILED') AND NOT complimentary AND NOT cancel_at_period_end
            AND next_billing_at IS NULL AND grace_ends_at IS NULL AND billing_mode = 'PAYSTACK'));

-- ------------------------------------------------------------------------------------------------ tenants projection
ALTER TABLE tenants DROP CONSTRAINT ck_tenants_access_state;
ALTER TABLE tenants
    ADD CONSTRAINT ck_tenants_access_state CHECK (access_state IN ('FULL', 'GRACE', 'READ_ONLY', 'LOCKED'));

-- ------------------------------------------------------------------------------------------------ report history
ALTER TABLE billing_subscription_history ALTER COLUMN lifecycle_status TYPE VARCHAR(20);
ALTER TABLE billing_subscription_history ALTER COLUMN prev_lifecycle_status TYPE VARCHAR(20);
ALTER TABLE billing_subscription_history DROP CONSTRAINT ck_bsh_lifecycle;
ALTER TABLE billing_subscription_history
    ADD CONSTRAINT ck_bsh_lifecycle CHECK (lifecycle_status IN ('TRIALING', 'ACTIVE', 'PAST_DUE', 'CANCELED', 'EXPIRED', 'AWAITING_PAYMENT'));

-- ------------------------------------------------------------------------------------------------ notification flag
-- The e-mail kind TRIAL_NOT_GRANTED is replaced by FIRST_PAYMENT_REQUIRED (billing.md 16.2); the flag keeps its value. The
-- settings API requires exactly one flag per kind, so the old key goes.
UPDATE billing_settings
SET email_enabled = (email_enabled - 'TRIAL_NOT_GRANTED')
        || jsonb_build_object('FIRST_PAYMENT_REQUIRED', COALESCE((email_enabled ->> 'TRIAL_NOT_GRANTED')::boolean, TRUE))
WHERE id = 1;

-- ------------------------------------------------------------------------------------------------ plans
-- AC1 (plans.md 7): trialDays 0 is valid on every plan, the default for signup included; the default must still be active.
ALTER TABLE plans DROP CONSTRAINT ck_plans_default_signup;
ALTER TABLE plans ADD CONSTRAINT ck_plans_default_signup CHECK (NOT is_default_for_signup OR active);
