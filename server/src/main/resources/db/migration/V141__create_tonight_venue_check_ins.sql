-- Tonight T4b: venue check-in (PLAYING_TONIGHT_SPEC "Venue check-in (T4)", founder decisions 2026-11-30).
--
-- A check-in is a short-lived attachment to a LIVE Tonight session saying "we are at this venue right
-- now". It is never a public signal: only photo-verified members checked in at the same venue (and past
-- their own visibility delay) see each other there; everyone else sees at most an anonymous bucketed
-- count. The venue never reaches Grid, profile, Activity, Messages, pushes, analytics, logs, feed rows
-- or the map, and there is NO venue column on tonight_sessions.
--
-- NO HISTORY, EVER. This table says where a member is now. It must never get a history table, an
-- audit trigger, an archive copy or a soft-delete column: a row is HARD-DELETED the moment the check-in
-- ends (check-out, session end/expiry/decline/quick exit/partner-offline end/unlink, account deletion,
-- venue closed or sent back to review, the sweep). The two triggers below make the session and venue
-- end paths delete it in the same transaction as the status change.
--
--   session_id               one check-in per session (the session's own row; cascades with it).
--   owner_user_id            the participant who checked in (for a together session, the proposer).
--   status                   pending_partner (a together session's partner hasn't approved) | live.
--   checked_in_at            when it was made (the 6-hour cap counts from here).
--   visible_from             when others at the venue may first see it (a 10-20 or 25-35 minute jitter).
--   hard_expires_at          checked_in_at + 6 h; extending a session never extends it.
--   share_venue_with_partner the T3 safety view shows "At <venue>" to the linked partner (read live).
--   previous_verified_only   the session's T2 verified_only before checking in forced it on; restored
--                            when the check-in ends while the session lives on.

CREATE TABLE tonight_venue_check_ins (
    session_id UUID PRIMARY KEY REFERENCES tonight_sessions(id) ON DELETE CASCADE,
    venue_id UUID NOT NULL REFERENCES tonight_venues(id) ON DELETE CASCADE,
    owner_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    status TEXT NOT NULL CHECK (status IN ('pending_partner', 'live')),
    partner_approved_at TIMESTAMPTZ NULL,
    checked_in_at TIMESTAMPTZ NOT NULL,
    visible_from TIMESTAMPTZ NOT NULL,
    hard_expires_at TIMESTAMPTZ NOT NULL,
    share_venue_with_partner BOOLEAN NOT NULL DEFAULT false,
    previous_verified_only BOOLEAN NOT NULL,
    CONSTRAINT tonight_venue_check_ins_times CHECK (visible_from >= checked_in_at AND hard_expires_at > checked_in_at)
);

-- The roster and crowd lookups: who is at this venue and past their delay.
CREATE INDEX idx_tonight_venue_check_ins_venue_visible ON tonight_venue_check_ins (venue_id, visible_from);
CREATE INDEX idx_tonight_venue_check_ins_owner ON tonight_venue_check_ins (owner_user_id);

-- A session that stops being active (ended, expired, declined, quick exit, partner-offline end, unlink,
-- account deletion) loses its check-in in the same transaction. Nothing to restore: the session is over.
CREATE OR REPLACE FUNCTION pynapli_tonight_session_drop_check_in()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    DELETE FROM tonight_venue_check_ins WHERE session_id = NEW.id;
    RETURN NULL;
END
$$;

DROP TRIGGER IF EXISTS tonight_sessions_drop_check_in ON tonight_sessions;
CREATE TRIGGER tonight_sessions_drop_check_in
AFTER UPDATE OF status ON tonight_sessions
FOR EACH ROW
WHEN (NEW.status <> 'active')
EXECUTE FUNCTION pynapli_tonight_session_drop_check_in();

-- A venue that stops being listed (closed or rejected by an admin, sent back to review by the OSM
-- loader) loses every check-in at it in the same transaction, and each still-live session gets its
-- own verified-only choice back.
CREATE OR REPLACE FUNCTION pynapli_tonight_venue_drop_check_ins()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    WITH gone AS (
        DELETE FROM tonight_venue_check_ins
        WHERE venue_id = NEW.id
        RETURNING session_id, previous_verified_only
    )
    UPDATE tonight_sessions ts
    SET verified_only = gone.previous_verified_only
    FROM gone
    WHERE ts.id = gone.session_id
      AND ts.status = 'active';
    RETURN NULL;
END
$$;

DROP TRIGGER IF EXISTS tonight_venues_drop_check_ins ON tonight_venues;
CREATE TRIGGER tonight_venues_drop_check_ins
AFTER UPDATE OF status ON tonight_venues
FOR EACH ROW
WHEN (NEW.status <> 'active')
EXECUTE FUNCTION pynapli_tonight_venue_drop_check_ins();

-- New push kinds (NotificationServiceConstants.NOTIFICATION_KINDS; NotificationOutboxKindsIntegrationTest).
-- Partner-only and neutral: their payload never names the venue.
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
