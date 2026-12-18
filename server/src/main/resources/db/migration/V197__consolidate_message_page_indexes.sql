-- MC-8 (P7): one index for a thread's pages. V5's idx_messages_conversation_created (conversation_id, created_at DESC)
-- and V7's partial idx_messages_conversation_created_id (... WHERE deleted_at IS NULL) overlapped, and V7's could not
-- serve the page query, which reads tombstones too. This one is not partial and carries id, so the page query
-- (ORDER BY created_at DESC, id DESC, cursor (created_at, id) < (?, ?)), the inbox's last message (a LATERAL per
-- conversation), the Grid's "Haven't chatted" lookup and the match-rail "posted since" checks all walk it.
-- V6's idx_messages_unread_lookup (visible, not deleted) stays for unread counts. Created under a new name first,
-- so the drops below never leave a gap; plain CREATE INDEX like every other migration (Flyway runs each in a
-- transaction, where CONCURRENTLY is not allowed).
CREATE INDEX IF NOT EXISTS idx_messages_conversation_page
    ON messages (conversation_id, created_at DESC, id DESC);

DROP INDEX IF EXISTS idx_messages_conversation_created;
DROP INDEX IF EXISTS idx_messages_conversation_created_id;
