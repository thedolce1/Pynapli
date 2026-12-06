-- P-3 (PSYNC_SPEC "Resolution and notifications (P-3)").
--
-- 1. M4: a Psync completion pushes each target at most once. Both partners' likes (or both halves of a
--    together match) still write their own side-effect rows (Likes You rows, match Activity rows, each
--    partner's conversation), but only one row per target carries the push. Decided when the rows are
--    planned, in the completion transaction, and stored on the row so the drainer's redelivery of a
--    single row honours it. Every existing row, and every Swipe row, keeps its push (default true).
--    During a rolling deploy an old replica ignores the column and may still push twice for a pair.
ALTER TABLE match_side_effect_outbox
ADD COLUMN target_push_owed BOOLEAN NOT NULL DEFAULT true;

-- 2. Psync session pushes to the partners, neutral and without any target's name or photo:
--    'psync_deck_ready' (the deck is dealt; to the partner who tapped Start first),
--    'psync_partner_finished' (to the partner still swiping) and 'psync_results' (to both, at completion).
--    Every kind in NotificationServiceConstants.NOTIFICATION_KINDS, as V156 listed them, plus these three
--    (NotificationOutboxKindsIntegrationTest).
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
        'psync_deck_ready',
        'psync_partner_finished',
        'psync_results',
        'system_safety',
        'safety_check_in_due',
        'safety_overdue_self',
        'safety_partner_shared',
        'safety_partner_overdue',
        'safety_partner_ok'
    )
);
