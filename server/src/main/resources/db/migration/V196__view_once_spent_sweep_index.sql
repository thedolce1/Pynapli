-- MC-VO: the retention sweep of spent view-once photos (DataRetentionService) pages live view-once
-- messages by conversation; keep this predicate in step with SPENT_VIEW_ONCE_CANDIDATE_CONVERSATIONS.
CREATE INDEX IF NOT EXISTS idx_messages_view_once_live
    ON messages (conversation_id)
    WHERE view_once AND deleted_at IS NULL;
