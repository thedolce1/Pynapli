-- AC-7 (plan AC-10, A27): the Activity album_request LATERAL (JdbcActivityFeedSql, JdbcActivitySummarySql) reads the
-- latest request of (owner, requester) at ANY status; V8's two indexes are partial on status = 'pending', so it had
-- none. Note on V174 (idx_activity_recipient_type_recent): it serves REVEAL_WINDOW_QUERY and the tab watermark;
-- the feed's multi-type tabs are not served in occurred_at order by it (EXPLAIN, AC-7).
CREATE INDEX IF NOT EXISTS idx_media_album_access_requests_owner_requester
ON media_album_access_requests(owner_user_id, requester_user_id, requested_at DESC, id DESC);
