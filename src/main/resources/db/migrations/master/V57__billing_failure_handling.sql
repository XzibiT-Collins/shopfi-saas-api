-- BILL-04 (billing.md 8.2, 6.2): the failed-payment snapshot and the period anchor, stored ON the subscription row.
--   grace_started_at  the instant of the first failure F (E5 / E17 / E20); set only while PAST_DUE
--   retry_schedule    the attempt instants 2..n computed at F from the settings of that moment (comma separated ISO-8601 UTC),
--                     clamped to grace_ends_at; later settings edits change only future failures. NULL = no retry scheduled
--   anchor_at         the anchor instant of the billing periods (6.2): period n ends at anchor + n intervals, so the day of the
--                     month never drifts. Set by E2 (trial end), E13 (payment instant), E17 (end instant) and a re-anchoring change.
-- Written only by SubscriptionStateService (the sole-writer rule); the CHECKs are the second line of defence.
ALTER TABLE tenant_subscriptions
    ADD COLUMN anchor_at         TIMESTAMP WITH TIME ZONE,
    ADD COLUMN grace_started_at  TIMESTAMP WITH TIME ZONE,
    ADD COLUMN retry_schedule    TEXT;

-- rows that exist before this migration: the anchor is the start of the current period (billing is off until the keys are verified)
UPDATE tenant_subscriptions SET anchor_at = COALESCE(period_start, trial_ends_at) WHERE anchor_at IS NULL;
UPDATE tenant_subscriptions SET grace_started_at = COALESCE(grace_ends_at - interval '7 days', updated_at) WHERE lifecycle_status = 'PAST_DUE' AND grace_started_at IS NULL;

ALTER TABLE tenant_subscriptions
    ADD CONSTRAINT ck_tsub_grace_started CHECK (grace_started_at IS NULL OR lifecycle_status = 'PAST_DUE'),
    ADD CONSTRAINT ck_tsub_retry_schedule CHECK (retry_schedule IS NULL OR lifecycle_status = 'PAST_DUE');
