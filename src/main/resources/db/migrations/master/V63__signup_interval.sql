-- PLAN-08h (owner request 2026-12-04, reverses O1): the member chooses the plan (tenants.plan_id, already there) and the billing
-- interval at sign-up. The interval is kept on the tenant row from the signup until provisioning creates the subscription, which
-- then carries it (card step amount, trial first charge, first payment, locked price). Every existing tenant signed up monthly.
-- Additive only: no entitlement, plan or subscription row changes.
ALTER TABLE tenants ADD COLUMN signup_interval VARCHAR(10) NOT NULL DEFAULT 'MONTHLY';
ALTER TABLE tenants ADD CONSTRAINT ck_tenants_signup_interval CHECK (signup_interval IN ('MONTHLY', 'ANNUAL'));
