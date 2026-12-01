-- Tonight T2 (founder 2026-11-30): mutual "looking for", plan later tonight, verified-only visibility.
--
--   looking_for   : the member kinds the owner wants to meet; empty = anyone. Kinds are derived
--                   server-side from profiles.gender and the partner link (TonightKindSql):
--                   couple | single_woman | single_man | single_other.
--   starts_at     : when the session goes live. Up to 12 hours ahead (server-enforced). NULL on rows
--                   written before T2 means "from created_at".
--   verified_only : only photo-verified viewers see the session (feed row, bubble, Grid moon badge).
--                   The owner must be photo-verified to set it.
--
-- New status 'scheduled': a session that is approved (solo at once, together once the partner
-- approves) but whose starts_at is still ahead. The worker flips it to 'active' at starts_at
-- (status = 'scheduled' AND starts_at <= now is the idempotency guard). It is listed in the feed as a
-- "Later" row only: never on the map, never a Grid moon badge.
ALTER TABLE tonight_sessions
    ADD COLUMN IF NOT EXISTS starts_at timestamptz,
    ADD COLUMN IF NOT EXISTS looking_for text[] NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS verified_only boolean NOT NULL DEFAULT false;

ALTER TABLE tonight_sessions DROP CONSTRAINT IF EXISTS tonight_sessions_looking_for_check;
ALTER TABLE tonight_sessions
    ADD CONSTRAINT tonight_sessions_looking_for_check
        CHECK (looking_for <@ ARRAY['couple', 'single_woman', 'single_man', 'single_other']::text[]);

ALTER TABLE tonight_sessions DROP CONSTRAINT IF EXISTS tonight_sessions_status_check;
ALTER TABLE tonight_sessions
    ADD CONSTRAINT tonight_sessions_status_check
        CHECK (status IN ('proposed', 'scheduled', 'active', 'ended', 'expired', 'declined'));

-- The activation sweep looks up due scheduled sessions by start time.
CREATE INDEX IF NOT EXISTS idx_tonight_sessions_scheduled_starts
    ON tonight_sessions (starts_at)
    WHERE status = 'scheduled';
