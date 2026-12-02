-- PLAN-08c (owner decision 2026-12-02, billing.md 7.13): an UNPAID store is always LOCKED, whatever the billing mode. A signup with
-- no free trial while billing is off (or without the card step) is created AWAITING_PAYMENT / LOCKED as a MANUAL row (E21 without
-- an environment): nothing is ever charged, only the platform admin opens it (ACTIVATE or GRANT_COMPLIMENTARY). Invariant 7 keeps
-- every other rule; a MANUAL row awaiting activation has payment NONE (no charge can ever have run). No existing row changes.
ALTER TABLE tenant_subscriptions DROP CONSTRAINT ck_tsub_inv7_awaiting;
ALTER TABLE tenant_subscriptions
    ADD CONSTRAINT ck_tsub_inv7_awaiting CHECK (lifecycle_status <> 'AWAITING_PAYMENT'
        OR (payment_status IN ('NONE', 'PENDING', 'FAILED') AND NOT complimentary AND NOT cancel_at_period_end
            AND next_billing_at IS NULL AND grace_ends_at IS NULL
            AND (billing_mode = 'PAYSTACK' OR payment_status = 'NONE')));
