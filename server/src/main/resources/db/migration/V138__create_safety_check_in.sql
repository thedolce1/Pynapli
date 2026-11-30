-- Tonight T3: safety check-in ("Share my night", founder decision 2026-11-30; TRUST_AND_SAFETY_SPEC
-- "Safety check-in"). A member shares a live check-in status for one night with their linked partner
-- (in-app) and/or up to 3 trusted contacts by email, and sets an "I'm OK" timer. Missing it by the
-- 10-minute grace flips the status to overdue and alerts the partner (push) and contacts (email).
--
-- A share is NOT a Playing Tonight session: sessions end after 2 hours, on partner-offline and on
-- unlink, and a check-in must outlive all of that (quick exit ends the session, never the share).
-- Location is never stored here: the optional coarse area is read at render time from the public
-- cell (user_locations.geom), snapped to the 2 km Tonight zone.

CREATE TABLE safety_shares (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    tonight_session_id UUID NULL REFERENCES tonight_sessions(id) ON DELETE SET NULL,
    -- The member's PROFILE display name at the start (not free text: no impersonation); the only
    -- identity a contact sees.
    display_name TEXT NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 80),
    -- Optional per-night nickname, shown only to the linked partner in the app.
    nickname TEXT NULL CHECK (nickname IS NULL OR char_length(nickname) BETWEEN 1 AND 40),
    -- A preset message, never free text: these go to arbitrary addresses, so no spam payload.
    message_key TEXT NOT NULL CHECK (message_key IN ('check_on_me', 'call_me', 'call_me_then_help')),
    share_with_partner BOOLEAN NOT NULL DEFAULT FALSE,
    share_area BOOLEAN NOT NULL DEFAULT FALSE,
    time_zone TEXT NOT NULL DEFAULT 'UTC' CHECK (char_length(time_zone) BETWEEN 1 AND 64),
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
    -- The night's hard end: at most 12 hours after the start. Links die with it.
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

-- Trusted contacts for one night. Confirmed by the member each time: there is no standing list.
CREATE TABLE safety_share_contacts (
    id UUID PRIMARY KEY,
    share_id UUID NOT NULL REFERENCES safety_shares(id) ON DELETE CASCADE,
    -- Member-facing label only (nickname, else a masked address such as "a•••@example.com").
    label TEXT NOT NULL CHECK (char_length(label) BETWEEN 1 AND 80),
    -- AES-256-GCM under PYNAPLI_SAFETY_CONTACT_KEY, AAD bound to this row (SafetyContactSeal).
    email_sealed BYTEA NOT NULL,
    -- HMAC-SHA256 of the normalised address (same key, own domain label): per-address limits and opt-outs.
    email_hash TEXT NOT NULL,
    -- Which PYNAPLI_SAFETY_CONTACT_KEY version sealed and hashed this row (key rotation).
    key_version SMALLINT NOT NULL DEFAULT 1,
    -- SHA-256 of the status-page token (lookup); the token itself sealed, for the alert email's link.
    token_hash TEXT NOT NULL UNIQUE,
    token_sealed BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at TIMESTAMPTZ NULL,
    unsubscribed_at TIMESTAMPTZ NULL,
    reported_at TIMESTAMPTZ NULL
);

CREATE INDEX idx_safety_share_contacts_share ON safety_share_contacts (share_id);

-- A contact who chose "Stop emails from this person" is never emailed by that member again.
CREATE TABLE safety_contact_opt_outs (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    key_version SMALLINT NOT NULL,
    email_hash TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, key_version, email_hash)
);

-- "Never email me check-ins": no member can add this address again. Keyed hash only, no member
-- reference, so it survives the nightly purge and any account deletion.
CREATE TABLE safety_global_opt_outs (
    key_version SMALLINT NOT NULL,
    email_hash TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (key_version, email_hash)
);

-- Every "I don't know this person / report abuse" from a contact, kept past the purge: counts toward
-- the automatic suspension of a member's email contacts (2 in 30 days). The moderation queue gets a
-- system row in safety_reports at the same time. share_ref is a hash of the share id, never the id.
CREATE TABLE safety_contact_reports (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    share_ref TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_safety_contact_reports_user ON safety_contact_reports (user_id, created_at DESC);

-- Contact emails, drained by SafetyCheckInWorker. Rendered at send time from the live share, so a
-- revoked or unsubscribed contact, or a night that already ended, is skipped instead of sent.
CREATE TABLE safety_email_outbox (
    id UUID PRIMARY KEY,
    contact_id UUID NOT NULL REFERENCES safety_share_contacts(id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('invite', 'overdue', 'resolved')),
    idempotency_key TEXT NOT NULL UNIQUE,
    -- The due instant an overdue/resolved email is about (NULL for invites).
    due_for TIMESTAMPTZ NULL,
    status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'sending', 'sent', 'skipped', 'failed')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    claimed_at TIMESTAMPTZ NULL,
    sent_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_safety_email_outbox_pending ON safety_email_outbox (next_attempt_at) WHERE status IN ('pending', 'sending');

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
