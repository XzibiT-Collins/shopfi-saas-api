-- SIGNUP-RESUME-01: the signup token returned by a fresh POST /signup (201) lets that client abandon the signup
-- ("Start over") before the code is verified. Stored ONLY as the SHA-256 hex of the token; cleared when the code is verified.
ALTER TABLE tenant_signups ADD COLUMN signup_token_hash VARCHAR(64);
