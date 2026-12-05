-- S2-6a: the Free like cap (founder 2026-12-04). Free members get 50 Swipe likes per 12 hours; the
-- window starts at the first counted like and resets 12 hours after it. One row per member, updated
-- by a conditional upsert inside the transaction that records the like (consumeSwipeLike in
-- SwipeLikeCap.kt), so the row lock serializes concurrent likes and a rolled-back like never counts.
-- Social and Select never write a row. Counted: Swipe likes, like-backs from Likes You and a Psync like
-- a partner sent alone. Never counted: passes, Pineapple Likes and likes a Psync couple sent together.

CREATE TABLE swipe_like_windows (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    window_started_at TIMESTAMPTZ NOT NULL,
    used INTEGER NOT NULL CHECK (used >= 0)
);

-- S2-6a like pushes: 'like' (at most one per recipient per 4 hours) and 'pineapple_like' (one per
-- sender and recipient per 6 hours). Every kind in NotificationServiceConstants.NOTIFICATION_KINDS,
-- as V141 listed them, plus the two new ones (NotificationOutboxKindsIntegrationTest).

ALTER TABLE notification_outbox
DROP CONSTRAINT IF EXISTS notification_outbox_kind_check;

ALTER TABLE notification_outbox
ADD CONSTRAINT notification_outbox_kind_check CHECK (
    kind IN (
        'message',
        'match',
        'like',
        'pineapple_like',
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
        'tonight_check_in_proposed',
        'tonight_check_in_declined',
        'psync_invite',
        'system_safety',
        'safety_check_in_due',
        'safety_overdue_self',
        'safety_partner_shared',
        'safety_partner_overdue',
        'safety_partner_ok'
    )
);
