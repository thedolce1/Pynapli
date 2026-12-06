-- P-3 (PSYNC_SPEC "Resolution and notifications (P-3)").
--
-- Psync session pushes to the partners, neutral and without any target's name or photo:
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
