-- SEC-7 (#11): a disappearing message stays gone.
--
-- The effective timer used to be computed at read time as the strictest timer among participants who
-- were still active. When the person who set it left the thread, unmatched or turned their own timer
-- off, the strictest became someone else's (often none), so every hidden message still inside the
-- 30-day moderation grace came back into the others' thread, chat photos included, and the purge no
-- longer saw a timer for that conversation, so the rows were never deleted.
--
-- Now the timer belongs to the conversation and the expiry to the message:
--  - conversations.message_expiry_seconds is the conversation's timer: the strictest setting among the
--    people in the thread (the MESSAGING_SPEC "stricter timer wins" rule), recomputed only when someone
--    changes their setting. Leaving or unmatching never changes it. The backfill below follows the rule that
--    was in effect: the conversation's timer comes from the people still in the thread, and each existing
--    message gets the strictest timer among the people in the thread when it was sent (a leaver's timer
--    covers what was sent while they were there, never what was sent after they left).
--  - messages.expires_at is stamped when a user message is sent (created_at + the timer then). Reads
--    hide a message once expires_at passes; the purge deletes it expires_at + grace later, for everyone.
--    Turning a timer on or making it stricter also applies to the history, as before (each message
--    keeps the earlier of its expiry and created_at + the new timer). Nothing ever moves an expiry
--    later, so relaxing or turning the timer off never brings a hidden message back.

ALTER TABLE conversations
    ADD COLUMN IF NOT EXISTS message_expiry_seconds INTEGER;

ALTER TABLE conversations
    DROP CONSTRAINT IF EXISTS conversations_message_expiry_seconds_check;

ALTER TABLE conversations
    ADD CONSTRAINT conversations_message_expiry_seconds_check
    CHECK (message_expiry_seconds IS NULL OR message_expiry_seconds IN (3600, 86400, 604800, 2592000));

ALTER TABLE messages
    ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ;

-- Backfill (SEC-7 review): the conversation's timer is the strictest among the people still in it, as the
-- old read-time rule had it. A timer of someone who already left must not become the thread's timer, or
-- every message the others sent after the leave would vanish at migration and be purged 30 days later.
UPDATE conversations c
SET message_expiry_seconds = t.seconds
FROM (
    SELECT conversation_id, MIN(message_expiry_seconds) AS seconds
    FROM conversation_participants
    WHERE message_expiry_seconds IS NOT NULL
      AND left_at IS NULL
      AND invitation_status = 'active'
    GROUP BY conversation_id
) t
WHERE c.id = t.conversation_id;

-- Each existing user message: the strictest timer among the people in the thread when it was sent. Only a seat's
-- active stint counts: an active member who had joined by then, or a member who left from active membership
-- after it was sent (joined_at is set on activation; a re-invite moves invited_at past it without touching
-- joined_at, so a seat that left or was declined while only invited, carrying an old timer, is not one).
-- A declined or invited-only seat counts for nothing. A message sent after everyone with a timer had left
-- keeps no expiry.
UPDATE messages m
SET expires_at = m.created_at + make_interval(secs => t.seconds)
FROM (
    SELECT msg.id, MIN(cp.message_expiry_seconds) AS seconds
    FROM messages msg
    JOIN conversation_participants cp
      ON cp.conversation_id = msg.conversation_id
     AND cp.message_expiry_seconds IS NOT NULL
     AND cp.joined_at <= msg.created_at
     AND (
         (cp.invitation_status = 'active' AND cp.left_at IS NULL)
         OR (
             cp.invitation_status = 'left'
             AND cp.left_at > msg.created_at
             AND cp.joined_at >= COALESCE(cp.invited_at, cp.joined_at)
         )
     )
    WHERE msg.message_type = 'user'
      AND msg.expires_at IS NULL
    GROUP BY msg.id
) t
WHERE m.id = t.id;

CREATE INDEX IF NOT EXISTS idx_messages_expires_at
ON messages (expires_at)
WHERE expires_at IS NOT NULL AND message_type = 'user';
