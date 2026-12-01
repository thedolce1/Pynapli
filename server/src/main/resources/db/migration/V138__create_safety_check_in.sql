-- Tonight T3: safety check-in ("Share my night", founder decisions 2026-11-30; TRUST_AND_SAFETY_SPEC
-- "Safety check-in"). In-app only: a member shares one night's check-in status with their linked
-- partner and sets an "I'm OK" timer. Missing it by the 10-minute grace flips the status to overdue
-- and pushes the member and the partner. Nothing is ever sent to anyone outside the app.
--
-- A share is NOT a Playing Tonight session: sessions end after 2 hours, on partner-offline and on
-- unlink, and a check-in must outlive all of that (quick exit ends the session, never the share).
-- The partner is resolved from the active link whenever it is needed, never stored here. Location is
-- never stored either: the optional coarse area is read when the partner looks, from the public cell
-- (user_locations.geom) snapped to the 2 km Tonight zone, or only the city at city precision.

CREATE TABLE safety_shares (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    tonight_session_id UUID NULL REFERENCES tonight_sessions(id) ON DELETE SET NULL,
    -- The member's profile display name at the start (what the partner sees without a nickname).
    display_name TEXT NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 80),
    -- Optional per-night nickname for the partner view.
    nickname TEXT NULL CHECK (nickname IS NULL OR char_length(nickname) BETWEEN 1 AND 40),
    -- "Share my area (about 2 km)" with the partner, for this night only.
    share_area BOOLEAN NOT NULL DEFAULT FALSE,
    status TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'ended', 'expired')),
    last_check_in_at TIMESTAMPTZ NOT NULL,
    check_in_due_at TIMESTAMPTZ NOT NULL,
    -- The due instant each latch fired for: a new check-in moves the due time, which re-arms both.
    reminder_sent_for TIMESTAMPTZ NULL,
    overdue_notified_for TIMESTAMPTZ NULL,
    -- The overdue pushes (member + partner) for that due instant have been queued. A claim whose
    -- pushes were lost (crash between claim and queue) is retried until this catches up; the push
    -- outbox's idempotency key makes a retry a no-op.
    overdue_pushed_for TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- The night's hard end: 12 hours after the start, never extended.
    ends_at TIMESTAMPTZ NOT NULL,
    ended_at TIMESTAMPTZ NULL,
    CONSTRAINT safety_shares_ends_after_start CHECK (ends_at > created_at)
);

-- One live night per member.
CREATE UNIQUE INDEX ux_safety_shares_one_active ON safety_shares (user_id) WHERE status = 'active';
-- The worker's due/overdue scans.
CREATE INDEX idx_safety_shares_active_due ON safety_shares (check_in_due_at) WHERE status = 'active';
-- The purge of finished nights.
CREATE INDEX idx_safety_shares_ended ON safety_shares (ends_at) WHERE status <> 'active';

-- New push kinds (NotificationServiceConstants.NOTIFICATION_KINDS; NotificationOutboxKindsIntegrationTest).
ALTER TABLE notification_outbox
DROP CONSTRAINT IF EXISTS notification_outbox_kind_check;

ALTER TABLE notification_outbox
ADD CONSTRAINT notification_outbox_kind_check CHECK (
    kind IN (
        'message',
        'match',
        'flirt',
        'profile_view',
        'album_request',
        'album_granted',
        'profile_link_invite',
        'profile_link_accepted',
        'partner_chat_invite',
        'tonight_invite',
        'tonight_reminder',
        'tonight_accepted',
        'tonight_declined',
        'tonight_ended',
        'psync_invite',
        'system_safety',
        'safety_check_in_due',
        'safety_overdue_self',
        'safety_partner_shared',
        'safety_partner_overdue',
        'safety_partner_ok'
    )
);
