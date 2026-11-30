-- BILL-03 (self-service billing): payment-level plan snapshot, one pending change per subscription (database enforced),
-- server-side preview tokens, the idempotency replay store of the member money endpoints, and the price change notices.
-- Master schema, additive only; no applied migration is edited.

-- ---------------------------------------------------------------------------------------------------------- plan snapshot
-- The plan, interval and FINAL price a payment was made for (billing.md 9.7: history shows plan fields; BILL-05 invoices read
-- them). Written when the payment row is inserted, before the Paystack call, and never changed afterwards. Rows written before
-- this migration are backfilled best-effort from the subscription row. NOTE: the snapshot of such a row is the subscription's CURRENT plan and lock, which can differ from what an old payment bought (history display only; BILL-05 documents of old payments keep their own snapshot).
ALTER TABLE billing_payments
    ADD COLUMN plan_id            BIGINT,
    ADD COLUMN plan_code          VARCHAR(40),
    ADD COLUMN plan_name          VARCHAR(120),
    ADD COLUMN plan_interval      VARCHAR(7),
    ADD COLUMN plan_price_pesewas BIGINT;

UPDATE billing_payments p
SET plan_id = pl.id, plan_code = pl.code, plan_name = pl.name, plan_interval = s.billing_interval,
    plan_price_pesewas = coalesce(s.locked_price_pesewas, pl.monthly_price_pesewas)
FROM tenant_subscriptions s
         JOIN plans pl ON pl.id = s.plan_id
WHERE s.tenant_id = p.tenant_id
  AND p.purpose IN ('TRIAL_CONVERSION', 'RENEWAL', 'RETRY', 'UPGRADE', 'MANUAL');

ALTER TABLE billing_payments
    ADD CONSTRAINT ck_bpay_plan_all_or_none CHECK ((plan_id IS NULL) = (plan_code IS NULL) AND (plan_id IS NULL) = (plan_name IS NULL)
        AND (plan_id IS NULL) = (plan_interval IS NULL) AND (plan_id IS NULL) = (plan_price_pesewas IS NULL)),
    ADD CONSTRAINT ck_bpay_plan_interval CHECK (plan_interval IS NULL OR plan_interval IN ('MONTHLY', 'ANNUAL')),
    ADD CONSTRAINT ck_bpay_plan_price CHECK (plan_price_pesewas IS NULL OR plan_price_pesewas >= 0);

CREATE OR REPLACE FUNCTION billing_payments_guard() RETURNS trigger AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'billing_payments rows are never deleted';
    END IF;
    IF NEW.tenant_id <> OLD.tenant_id OR NEW.reference <> OLD.reference OR NEW.environment <> OLD.environment
        OR NEW.amount_pesewas <> OLD.amount_pesewas OR NEW.currency <> OLD.currency OR NEW.purpose <> OLD.purpose
        OR NEW.customer_email <> OLD.customer_email OR NEW.tenant_slug <> OLD.tenant_slug THEN
        RAISE EXCEPTION 'billing_payments: tenant, reference, environment, amount, currency, purpose and customer never change';
    END IF;
    IF NEW.plan_id IS DISTINCT FROM OLD.plan_id OR NEW.plan_code IS DISTINCT FROM OLD.plan_code
        OR NEW.plan_name IS DISTINCT FROM OLD.plan_name OR NEW.plan_interval IS DISTINCT FROM OLD.plan_interval
        OR NEW.plan_price_pesewas IS DISTINCT FROM OLD.plan_price_pesewas THEN
        RAISE EXCEPTION 'billing_payments: the plan snapshot never changes';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
        (OLD.status = 'INITIATED' AND NEW.status IN ('PENDING', 'SUCCESS', 'FAILED', 'ABANDONED'))
        OR (OLD.status = 'PENDING' AND NEW.status IN ('SUCCESS', 'FAILED', 'ABANDONED'))
        OR (OLD.status IN ('FAILED', 'ABANDONED') AND NEW.status = 'SUCCESS')) THEN
        RAISE EXCEPTION 'billing_payments: status moves only forward (% -> % refused)', OLD.status, NEW.status;
    END IF;
    IF (OLD.period_start IS NOT NULL AND NEW.period_start IS DISTINCT FROM OLD.period_start)
        OR (OLD.period_end IS NOT NULL AND NEW.period_end IS DISTINCT FROM OLD.period_end)
        OR NEW.attempt_no <> OLD.attempt_no THEN
        RAISE EXCEPTION 'billing_payments: the billing period (once set) and the attempt number never change';
    END IF;
    IF OLD.status NOT IN ('INITIATED', 'PENDING')
        AND ((OLD.period_start IS NULL AND NEW.period_start IS NOT NULL) OR (OLD.period_end IS NULL AND NEW.period_end IS NOT NULL)) THEN
        RAISE EXCEPTION 'billing_payments: a period can only be set while the payment is in flight';
    END IF;
    IF OLD.flagged AND (NOT NEW.flagged OR NEW.flag_reason IS DISTINCT FROM OLD.flag_reason) THEN
        RAISE EXCEPTION 'billing_payments: a flag is set once and never cleared or changed';
    END IF;
    IF OLD.status = 'SUCCESS' AND (NEW.paid_at IS DISTINCT FROM OLD.paid_at OR NEW.paystack_transaction_id IS DISTINCT FROM OLD.paystack_transaction_id) THEN
        RAISE EXCEPTION 'billing_payments: a SUCCESS row is terminal';
    END IF;
    NEW.updated_at = now();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- ------------------------------------------------------------------------------------------------- one pending change
-- tenant_subscriptions has exactly one row per tenant (primary key), so at most one pending change exists by construction;
-- the three pending columns move together (an interval-only change keeps the current plan id), never partially.
ALTER TABLE tenant_subscriptions
    ADD CONSTRAINT ck_tsub_pending_all_or_none CHECK ((pending_plan_id IS NULL) = (pending_interval IS NULL)
        AND (pending_plan_id IS NULL) = (pending_effective_at IS NULL)),
    ADD CONSTRAINT ck_tsub_pending_interval CHECK (pending_interval IS NULL OR pending_interval IN ('MONTHLY', 'ANNUAL')),
    ADD CONSTRAINT ck_tsub_change_sequence CHECK (change_sequence >= 0);

-- ------------------------------------------------------------------------------------------------------ preview tokens
-- A preview token is a random 192-bit value (only its SHA-256 is stored) bound server side to tenant, target plan, interval,
-- the exact charge, the change instant and the subscription version; it expires after 10 minutes and is single use.
CREATE TABLE billing_change_previews
(
    token_hash        VARCHAR(64)              NOT NULL,
    tenant_id         BIGINT                   NOT NULL,
    plan_id           BIGINT                   NOT NULL,
    plan_interval     VARCHAR(7)               NOT NULL,
    classification    VARCHAR(16)              NOT NULL,
    charge_now_pesewas BIGINT                  NOT NULL,
    change_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    subscription_version INTEGER               NOT NULL,
    expires_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT pk_billing_change_previews PRIMARY KEY (token_hash),
    CONSTRAINT ck_bprev_hash CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_bprev_interval CHECK (plan_interval IN ('MONTHLY', 'ANNUAL')),
    CONSTRAINT ck_bprev_class CHECK (classification IN ('UPGRADE', 'DOWNGRADE', 'INTERVAL_CHANGE', 'SAME')),
    CONSTRAINT ck_bprev_charge CHECK (charge_now_pesewas >= 0)
);
CREATE INDEX idx_bprev_expiry ON billing_change_previews (expires_at);

-- ------------------------------------------------------------------------------------------------------ idempotency store
-- Replay store of the member money endpoints (billing.md section 1): keyed by (tenant, endpoint, key), 24 h, holds the SHA-256
-- of the request and the first answer (status + body). A body never carries an authorization or a secret.
CREATE TABLE billing_idempotency_keys
(
    tenant_id     BIGINT                   NOT NULL,
    endpoint      VARCHAR(40)              NOT NULL,
    idem_key      VARCHAR(64)              NOT NULL,
    request_hash  VARCHAR(64)              NOT NULL,
    state         VARCHAR(12)              NOT NULL DEFAULT 'IN_PROGRESS',
    response_status INTEGER,
    response_body TEXT,
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT pk_billing_idempotency_keys PRIMARY KEY (tenant_id, endpoint, idem_key),
    CONSTRAINT ck_bidem_state CHECK (state IN ('IN_PROGRESS', 'DONE')),
    CONSTRAINT ck_bidem_done CHECK (state = 'IN_PROGRESS' OR (response_status IS NOT NULL AND response_body IS NOT NULL))
);
CREATE INDEX idx_bidem_created ON billing_idempotency_keys (created_at);

-- -------------------------------------------------------------------------------------------------- price change notices
-- BR-09 / billing.md 6.4: one notice per subscription (a newer save of the plan REPLACES it); the locked price changes only at
-- the first renewal on or after earliest_effective_at.
CREATE TABLE billing_price_change_notices
(
    id                    BIGINT GENERATED BY DEFAULT AS IDENTITY NOT NULL,
    tenant_id             BIGINT                   NOT NULL,
    plan_id               BIGINT                   NOT NULL,
    plan_interval         VARCHAR(7)               NOT NULL,
    old_price_pesewas     BIGINT                   NOT NULL,
    new_price_pesewas     BIGINT                   NOT NULL,
    notified_at           TIMESTAMP WITH TIME ZONE NOT NULL,
    earliest_effective_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at            TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT pk_billing_price_change_notices PRIMARY KEY (id),
    CONSTRAINT uq_bpcn_tenant UNIQUE (tenant_id),
    CONSTRAINT ck_bpcn_interval CHECK (plan_interval IN ('MONTHLY', 'ANNUAL')),
    CONSTRAINT ck_bpcn_prices CHECK (old_price_pesewas >= 0 AND new_price_pesewas >= 0 AND old_price_pesewas <> new_price_pesewas),
    CONSTRAINT ck_bpcn_order CHECK (earliest_effective_at >= notified_at)
);

-- ------------------------------------------------------------------------------------------------ member card checkouts
-- The references a tenant OWNER initialized from the member area (billing.md 9.5): a verify accepts only a reference that this
-- tenant created, in this environment, before it expired, and only once (the authorization it stored is idempotent per reference).
CREATE TABLE billing_card_checkouts
(
    reference   VARCHAR(100)             NOT NULL,
    tenant_id   BIGINT                   NOT NULL,
    environment VARCHAR(4)               NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    expires_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    consumed_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT pk_billing_card_checkouts PRIMARY KEY (reference),
    CONSTRAINT ck_bcc_reference CHECK (reference ~ '^sub-card-[tl]-[a-z0-9]{24}$'),
    CONSTRAINT ck_bcc_env CHECK (environment IN ('TEST', 'LIVE'))
);
CREATE INDEX idx_bcc_tenant ON billing_card_checkouts (tenant_id, created_at DESC);
