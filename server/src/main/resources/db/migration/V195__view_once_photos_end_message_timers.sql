-- MC-VO: view-once chat photos. Opens are recorded per recipient in message_media_reveals
-- (a row on a view_once message = spent). Disappearing-message timers end: nothing new is
-- stamped. Rows already carrying expires_at keep their promise (filter + purge stay until drained).
ALTER TABLE messages ADD COLUMN IF NOT EXISTS view_once BOOLEAN NOT NULL DEFAULT false;

-- View-once is photo-only. Safe on existing rows (all view_once = false); MC-1's delete-for-everyone
-- only stamps deleted_at and never nulls media_asset_id.
ALTER TABLE messages ADD CONSTRAINT messages_view_once_needs_media
    CHECK (NOT view_once OR media_asset_id IS NOT NULL);

-- Timers end. Columns stay readable for the old revision during rollout; dropped in the drain migration.
UPDATE conversations SET message_expiry_seconds = NULL WHERE message_expiry_seconds IS NOT NULL;
UPDATE conversation_participants SET message_expiry_seconds = NULL WHERE message_expiry_seconds IS NOT NULL;
