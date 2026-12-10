-- SEC-1 review: the retention job prunes consumed refresh tokens older than the refresh-token lifetime
-- (a token that old is refused as expired anyway), so it needs to find them by age. Without this the
-- table grew for as long as a session kept rotating.
CREATE INDEX IF NOT EXISTS idx_consumed_refresh_tokens_consumed_at ON consumed_refresh_tokens (consumed_at);
