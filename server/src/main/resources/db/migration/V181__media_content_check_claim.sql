-- SEC-3 review: the content check claims its row before reading the staged upload, so two concurrent
-- upload-complete / chat-send calls can't both re-encode and write the served copy (the second one
-- could otherwise replace an already-moderated clean copy with bytes re-PUT after the first deleted the
-- staged original). A claim older than five minutes is treated as abandoned (a crashed check) and can be
-- taken over; the clean-copy write is also create-only, so even a stale holder can't overwrite it.
--
--   content_check_started_at  when the current check claimed the row; NULL when no check is running.
--                             Cleared when a check fails for a retryable reason.

ALTER TABLE media_assets
    ADD COLUMN IF NOT EXISTS content_check_started_at TIMESTAMPTZ;
