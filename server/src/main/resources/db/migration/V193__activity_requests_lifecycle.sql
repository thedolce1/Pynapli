-- AC-6 (plan AC-9; Activity comb A17/A28, founder Q2): a partner's Playing Tonight proposal is one Requests row
-- (tonight_invite); psync_started/psync_expired and the never-written playing_tonight are retired.
--
-- Requests rows are served only while what they ask about is still open (ActivityRequestStateSql, read by the
-- feed and the badge summary alike), so nothing here rewrites old rows: retired types are simply deleted.
DELETE FROM activity_events WHERE event_type IN ('psync_started', 'psync_expired', 'playing_tonight');

ALTER TABLE activity_events DROP CONSTRAINT activity_events_type_check;

-- psync_started/psync_expired stay allowed only so an instance still running the old code mid-deploy can't fail a
-- Psync start or expiry on the insert; such rows are never served and go with the 90-day Requests retention.
ALTER TABLE activity_events ADD CONSTRAINT activity_events_type_check CHECK (
    event_type IN (
        'profile_view',
        'flirt',
        'swipe_like',
        'pineapple_like',
        'intro_note',
        'match',
        'album_request',
        'album_granted',
        'partner_chat_invite',
        'psync_invite',
        'psync_started',
        'psync_recap',
        'psync_expired',
        'tonight_invite'
    )
);

-- One tonight_invite per recipient per session (JdbcActivitySignalSql.UPSERT_TONIGHT_INVITE_QUERY: keep in step).
CREATE UNIQUE INDEX IF NOT EXISTS idx_activity_tonight_invite_unique
ON activity_events (recipient_user_id, ((metadata->>'sessionId')))
WHERE event_type = 'tonight_invite' AND deleted_at IS NULL;

-- Requests rows are deleted 90 days after they last happened (DataRetentionService.DELETE_OLD_REQUEST_ACTIVITY:
-- keep this type list in step with it).
CREATE INDEX IF NOT EXISTS idx_activity_events_request_age
ON activity_events (occurred_at)
WHERE event_type IN ('album_request', 'album_granted', 'partner_chat_invite', 'psync_invite',
                     'psync_started', 'psync_recap', 'psync_expired', 'tonight_invite');
