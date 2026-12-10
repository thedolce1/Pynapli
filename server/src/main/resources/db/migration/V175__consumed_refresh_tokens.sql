-- SEC-1 refresh-token reuse detection. Every refresh token a rotation consumed, by hash only, with the
-- end of its replay grace. A consumed token presented again after its grace means two parties hold the
-- session (a copy of a token was used), so the whole session is revoked. Rows go with their session
-- (the retention job deletes dead sessions).
CREATE TABLE IF NOT EXISTS consumed_refresh_tokens (
    token_hash TEXT PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES user_sessions(id) ON DELETE CASCADE,
    grace_ends_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_consumed_refresh_tokens_session ON consumed_refresh_tokens (session_id);
