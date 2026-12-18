-- Media delivery slice 3: private album photos and chat photos get two server-made private renditions
-- (media/{assetId}/v1-private-thumb-480.jpg and media/{assetId}/v1-private-1080.jpg, MediaPrivateRenditions),
-- so viewers stop downloading the full-size original, which stays owner-only once they exist.
--
-- Separate from the public-variant columns on purpose (V130/V148): thumbnail_variant / thumbnail_ready_at are
-- constrained to the public variants, and the public sweep (MediaThumbnailService) retires anything that holds
-- them on a non-profile photo.
--
--   private_renditions_ready_at   set only after BOTH objects were written for a verified, live asset. The only
--                                 column a read path trusts: URLs for the copies are issued only when it is set.
--   private_renditions_attempts   the backfill stops at 3. Only a terminal failure counts, and it goes straight
--                                 to the cap (unrenderable, stored copy missing or too large); a transient storage
--                                 error never counts, so an outage can't retire a row for good.
--   private_renditions_attempted_at  last failed backfill attempt (any kind): the backfill skips a row for 15
--                                 minutes after it, so failing rows can't starve a batch.
--
-- Deletion needs no marker: the purge (JdbcMediaCleanupRepository) deletes both keys for every private/message
-- asset, whether or not the copies were ever marked ready. Additive only.

ALTER TABLE media_assets
    ADD COLUMN IF NOT EXISTS private_renditions_ready_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS private_renditions_attempts SMALLINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS private_renditions_attempted_at TIMESTAMPTZ;

-- Backfill scan (MediaPrivateRenditionWorker): verified, live, approved private/chat images without copies
-- yet; the same static predicate as JdbcMediaPrivateRenditionRepository.listMissing (its 15-minute retry
-- spacing on private_renditions_attempted_at is applied on top). The worker polls forever, so the index keeps
-- each tick cheap once the backlog is drained.
CREATE INDEX IF NOT EXISTS idx_media_assets_private_renditions_backfill
ON media_assets(id)
WHERE private_renditions_ready_at IS NULL
  AND private_renditions_attempts < 3
  AND content_verified_at IS NOT NULL
  AND deleted_at IS NULL
  AND storage_purged_at IS NULL
  AND media_type = 'image'
  AND intended_album_kind IN ('private', 'message')
  AND processing_status = 'ready'
  AND moderation_status = 'approved';
