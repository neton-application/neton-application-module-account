-- A late access observation inherits the displayed revocation of its session.
CREATE INDEX IF NOT EXISTS idx_account_access_sessions_marked
    ON account_access_sessions (user_id, session_id) WHERE revoked = 1;
