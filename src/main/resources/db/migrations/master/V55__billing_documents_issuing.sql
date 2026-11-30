-- BILL-05: invoices, receipts, credit notes (docs/api/billing.md section 10). V53 created billing_documents and the counters;
-- this migration adds what issuing needs (plan interval, tax label, tenant slug snapshot, the credit note's link to its invoice),
-- the arithmetic CHECKs, the lookup indexes, a guard that keeps the number counters gapless, and the personal-data redaction
-- overlay table (10.6). Every new money / evidence table gets its triggers here (billing.md 21 item 34).

ALTER TABLE billing_documents
    ADD COLUMN plan_interval        VARCHAR(7),
    ADD COLUMN tax_label            VARCHAR(40),
    ADD COLUMN tenant_slug          VARCHAR(40),
    ADD COLUMN related_document_id  BIGINT;

ALTER TABLE billing_documents
    ADD CONSTRAINT fk_bdoc_related FOREIGN KEY (related_document_id) REFERENCES billing_documents (id),
    ADD CONSTRAINT ck_bdoc_interval CHECK (plan_interval IS NULL OR plan_interval IN ('MONTHLY', 'ANNUAL')),
    -- net + tax = total on every document; a document without a tax rate carries no tax
    ADD CONSTRAINT ck_bdoc_sum CHECK (net_pesewas + tax_pesewas = total_pesewas),
    ADD CONSTRAINT ck_bdoc_no_rate_no_tax CHECK (tax_rate_bps IS NOT NULL OR tax_pesewas = 0),
    ADD CONSTRAINT ck_bdoc_rate CHECK (tax_rate_bps IS NULL OR (tax_rate_bps BETWEEN 1 AND 10000)),
    -- a sale document is positive, a credit note negative; a credit note links to its invoice only (never a sale document does)
    ADD CONSTRAINT ck_bdoc_sign CHECK ((type = 'CREDIT_NOTE' AND total_pesewas < 0)
        OR (type <> 'CREDIT_NOTE' AND total_pesewas > 0 AND related_document_id IS NULL)),
    ADD CONSTRAINT ck_bdoc_number CHECK (length(number) BETWEEN 1 AND 80);

CREATE INDEX idx_bdoc_tenant ON billing_documents (tenant_id, id DESC);
CREATE INDEX idx_bdoc_payment ON billing_documents (payment_id) WHERE payment_id IS NOT NULL;
CREATE INDEX idx_bdoc_number_prefix ON billing_documents (number text_pattern_ops);
CREATE INDEX idx_bdoc_issued ON billing_documents (issued_at DESC, id DESC);
CREATE INDEX idx_bdoc_slug ON billing_documents (tenant_slug, id DESC);

-- ------------------------------------------------------------------------------------------------ gapless counters
-- A counter only ever moves from n to n + 1 (the allocation upsert), is created holding 2 (number 1 was just taken), and is never
-- deleted or truncated: a skipped or reused number would break the "unique and gapless" rule of 10.2.
CREATE FUNCTION billing_counters_guard() RETURNS trigger AS
$$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.next_value <> 2 THEN
            RAISE EXCEPTION 'billing_document_counters: a counter is created by taking its first number (next_value 2)';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF NEW.type <> OLD.type OR NEW.year <> OLD.year OR NEW.next_value <> OLD.next_value + 1 THEN
            RAISE EXCEPTION 'billing_document_counters: a counter only moves forward by one';
        END IF;
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'billing_document_counters rows are never deleted';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_billing_document_counters_guard
    BEFORE INSERT OR UPDATE OR DELETE ON billing_document_counters
    FOR EACH ROW EXECUTE FUNCTION billing_counters_guard();
CREATE TRIGGER trg_billing_document_counters_no_truncate
    BEFORE TRUNCATE ON billing_document_counters
    FOR EACH STATEMENT EXECUTE FUNCTION billing_append_only();

-- ------------------------------------------------------------------------------------------------ redaction overlay (10.6)
-- One row per tenant, insert-only, irreversible. It never changes a document: readers apply it when a document is read or rendered.
CREATE TABLE billing_redactions
(
    tenant_id             BIGINT                   NOT NULL,
    tenant_slug           VARCHAR(40)              NOT NULL,
    reason                VARCHAR(500)             NOT NULL,
    idempotency_key       VARCHAR(64)              NOT NULL,
    redacted_by_id        BIGINT,
    redacted_by_email     VARCHAR(255),
    documents_redacted    INTEGER                  NOT NULL,
    adjustments_redacted  INTEGER                  NOT NULL,
    redacted_at           TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT pk_billing_redactions PRIMARY KEY (tenant_id),
    CONSTRAINT uq_billing_redactions_key UNIQUE (idempotency_key),
    CONSTRAINT ck_bred_counts CHECK (documents_redacted >= 0 AND adjustments_redacted >= 0)
);

CREATE TRIGGER trg_billing_redactions_append_only
    BEFORE UPDATE OR DELETE ON billing_redactions
    FOR EACH ROW EXECUTE FUNCTION billing_append_only();
CREATE TRIGGER trg_billing_redactions_no_truncate
    BEFORE TRUNCATE ON billing_redactions
    FOR EACH STATEMENT EXECUTE FUNCTION billing_append_only();
