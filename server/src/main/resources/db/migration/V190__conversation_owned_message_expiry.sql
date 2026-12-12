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
--    changes their setting. Leaving or unmatching never changes it. The backfill below counts people who
--    already left too, so no thread loses a timer it had in effect before the leave.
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

-- Backfill: the strictest timer anyone in the conversation holds, including people who have left
-- (whose timer the old rule dropped), and stamp the existing user messages with it.
UPDATE conversations c
SET message_expiry_seconds = t.seconds
FROM (
    SELECT conversation_id, MIN(message_expiry_seconds) AS seconds
    FROM conversation_participants
    WHERE message_expiry_seconds IS NOT NULL
    GROUP BY conversation_id
) t
WHERE c.id = t.conversation_id;

UPDATE messages m
SET expires_at = m.created_at + make_interval(secs => c.message_expiry_seconds)
FROM conversations c
WHERE c.id = m.conversation_id
  AND c.message_expiry_seconds IS NOT NULL
  AND m.message_type = 'user'
  AND m.expires_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_messages_expires_at
ON messages (expires_at)
WHERE expires_at IS NOT NULL AND message_type = 'user';
