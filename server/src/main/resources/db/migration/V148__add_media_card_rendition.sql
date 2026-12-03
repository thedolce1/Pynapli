-- S2-5b: a server-made card-size rendition (MediaCardRenditions, v1-card-1080: longest side 1080 px,
-- JPEG q0.82, EXIF stripped) for the full-size public profile-photo surfaces (Swipe card, profile
-- pager). Same rules as the Grid thumbnail (V130, TRUST_AND_SAFETY_SPEC "Photo pre-screening"): only
-- for an approved, live public profile photo, made by the same job from the same read of the
-- original, and retired with it.
--
-- State model: the V130 columns keep their meaning for the whole job, and one column is added.
--
--   thumbnail_variant   still the "derived objects MAY exist" marker, set by the claim before any
--                       upload. It now covers BOTH objects (media/{id}/v1-thumb-480.jpg and
--                       media/{id}/v1-card-1080.jpg): the reconciler's retire deletes both before it
--                       clears the row, and the purge guards (thumbnail_variant IS NULL) still hold.
--                       Its value and CHECK are unchanged, so thumbnail keys clients cached stay valid.
--   card_ready_at       NEW. Set only after the card object was written AND the asset was still an
--                       approved, live profile photo, in the same statement that sets
--                       thumbnail_ready_at. The only column the card read path trusts.
--   thumbnail_failed_at now "the renditions are terminal": a row whose thumbnail is ready but whose
--                       card can't be made keeps serving its thumbnail, and its originals.
--
-- A card is never ready without its thumbnail (CHECK below). Rows with a ready thumbnail and no card
-- (everything made before this migration) are picked up by the backfill in bounded batches.
--
-- Additive only.

ALTER TABLE media_assets
    ADD COLUMN IF NOT EXISTS card_ready_at TIMESTAMPTZ;

ALTER TABLE media_assets
    ADD CONSTRAINT media_assets_card_ready_needs_thumbnail_check
        CHECK (card_ready_at IS NULL OR thumbnail_ready_at IS NOT NULL);

-- Backfill scan: approved, live profile images still missing a ready card (which includes every row
-- still missing a thumbnail, by the CHECK above), oldest first. Replaces the V130 backfill index,
-- whose thumbnail_ready_at predicate no query uses any more.
CREATE INDEX IF NOT EXISTS idx_media_assets_card_backfill
ON media_assets(created_at, id)
WHERE card_ready_at IS NULL
  AND thumbnail_failed_at IS NULL
  AND deleted_at IS NULL
  AND media_type = 'image'
  AND processing_status = 'ready'
  AND moderation_status = 'approved'
  AND intended_album_kind = 'profile';

DROP INDEX IF EXISTS idx_media_assets_thumbnail_backfill;
