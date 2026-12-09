-- AC-2 review (Activity comb A27): the capped reveal window (JdbcActivityFeedSql.REVEAL_WINDOW_QUERY) reads a
-- recipient's newest interest rows of a few types whatever their deleted_at and visibility_status (a row the
-- recipient dismissed or hid by an unmatch keeps its slot), so the partial timeline indexes (V11, V55:
-- WHERE deleted_at IS NULL AND visibility_status = 'visible') can't serve it. Not partial, on purpose. It also
-- serves a single-tab read (Requests, Flirts, Views) on an account with many rows of other types.
CREATE INDEX IF NOT EXISTS idx_activity_recipient_type_recent
ON activity_events(recipient_user_id, event_type, occurred_at DESC, id DESC);
