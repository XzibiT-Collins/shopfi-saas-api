-- B1 (owner decision 2026-12-04, "block 100% discount for now"): a paid plan with a 100 % annual discount has an annual
-- price of 0, which the signup / free checks (they read the monthly price only) handle inconsistently. Cap the stored
-- discount at 99, matching the API bound (PlanWriteRequest @Max(99), plans.md section 3.1). Live plans are at 10/10/20/0,
-- none at 100: a plain constraint swap, no data rewrite (a row at 100 would fail this migration loudly, never be changed).
ALTER TABLE plans DROP CONSTRAINT ck_plans_annual_discount;
ALTER TABLE plans ADD CONSTRAINT ck_plans_annual_discount CHECK (annual_discount_percent BETWEEN 0 AND 99);
