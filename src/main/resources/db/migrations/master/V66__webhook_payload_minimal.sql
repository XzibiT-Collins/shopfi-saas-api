-- LAUNCH-01 (PAY-02 AC3): marks a billing webhook event whose stored payload is known to be the minimal record (event name and
-- subject identifiers, BillingWebhookReceiver.subject). The receiver sets it on insert; the daily retention job re-reduces the
-- payload of every older row that is not marked yet and then marks it, so it reads each row at most once. Existing rows start
-- unmarked (constant default: metadata-only change, no table rewrite). No JSON is rewritten here.
ALTER TABLE billing_webhook_events ADD COLUMN payload_minimal BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX idx_bwe_payload_unreduced ON billing_webhook_events (id) WHERE NOT payload_minimal;
