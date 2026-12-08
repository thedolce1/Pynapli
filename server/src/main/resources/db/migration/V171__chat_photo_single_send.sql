-- RT-4 (red team R5): a chat photo is bound to the one message that sent it. Before this, an approved
-- chat media asset could be attached to any number of messages (one approved image reused as the
-- first message of many threads). The primary key on media_asset_id is the constraint; the send
-- transaction writes the row beside the message (JdbcMessagingMessageWriteActions).
--
-- A ledger table, not a unique index on messages(media_asset_id): rows sent before this migration
-- may already share an asset, and a unique index would fail on them. The backfill binds each asset to
-- its earliest message; later duplicates stay as they are.
--
-- message_id carries no foreign key on purpose: when a message row is purged (expiry, retention) the
-- asset stays spent. The row goes only with the asset itself.
CREATE TABLE IF NOT EXISTS message_media_sends (
    media_asset_id UUID PRIMARY KEY REFERENCES media_assets(id) ON DELETE CASCADE,
    message_id UUID NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

INSERT INTO message_media_sends (media_asset_id, message_id, sent_at)
SELECT DISTINCT ON (m.media_asset_id) m.media_asset_id, m.id, m.created_at
FROM messages m
WHERE m.media_asset_id IS NOT NULL
ORDER BY m.media_asset_id, m.created_at ASC, m.id ASC
ON CONFLICT (media_asset_id) DO NOTHING;
