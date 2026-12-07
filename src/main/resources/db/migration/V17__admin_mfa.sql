-- Apply only in a test database for this review. Flyway is disabled.
BEGIN;
CREATE TABLE admin_mfa_factors (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    secret BYTEA NOT NULL,
    pending_family_id UUID REFERENCES auth_session_families(id) ON DELETE SET NULL,
    pending_expires_at TIMESTAMPTZ,
    enabled_at TIMESTAMPTZ,
    last_step BIGINT NOT NULL DEFAULT -1
);
CREATE TABLE admin_mfa_recovery_codes (
    user_id UUID NOT NULL REFERENCES admin_mfa_factors(user_id) ON DELETE CASCADE,
    code_hash CHAR(64) NOT NULL,
    PRIMARY KEY (user_id, code_hash)
);
CREATE TABLE admin_mfa_session_grants (
    family_id UUID PRIMARY KEY REFERENCES auth_session_families(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES admin_mfa_factors(user_id) ON DELETE CASCADE,
    verified_at TIMESTAMPTZ NOT NULL
);
ALTER TABLE admin_mfa_factors ENABLE ROW LEVEL SECURITY;
ALTER TABLE admin_mfa_recovery_codes ENABLE ROW LEVEL SECURITY;
ALTER TABLE admin_mfa_session_grants ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON admin_mfa_factors, admin_mfa_recovery_codes, admin_mfa_session_grants FROM anon, authenticated;
COMMIT;
