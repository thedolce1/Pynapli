-- S2-5b: a server-made card-size rendition (MediaCardRenditions, v1-card-1080: longest side 1080 px,
-- JPEG q0.82, EXIF stripped) for the full-size public profile-photo surfaces (Swipe card, profile
-- pager). Same rules as the Grid thumbnail (V130, TRUST_AND_SAFETY_SPEC "Photo pre-screening"): only
-- for an approved, live public profile photo, made by the same job from the same read of the
-- original, and retired with it.
--
-- State model: the V130 columns keep their meaning for the thumbnail, and the card gets its own pair.
--
--   thumbnail_variant   unchanged: "the thumbnail object (media/{id}/v1-thumb-480.jpg) MAY exist",
--                       set by the claim before any upload. Value and CHECK unchanged, so thumbnail
--                       keys clients cached stay valid.
--   card_variant        NEW. "The card object (media/{id}/v1-card-1080.jpg) MAY exist": set by the
--                       same claim, before any card write, and cleared ONLY by the reconciler's retire
--                       once both objects were deleted (and by a terminal failure on a row that never
--                       had anything written). A replica from before this migration never touches it,
--                       so during a rolling deploy its sweep (which clears thumbnail_variant and knows
--                       nothing of the card) can't orphan a card object: the marker survives, the new
--                       reconciler walks the row and retires the card, and the purge waits for it.
--   card_ready_at       NEW. Set only after the card object was written AND the asset was still an
--                       approved, live profile photo, in the same statement that sets
--                       thumbnail_ready_at. The readiness flag the card read path trusts (together with
--                       a ready thumbnail and the photo still being eligible).
--   thumbnail_failed_at now "the renditions are terminal": a row whose thumbnail is ready but whose
--                       card can't be made keeps serving its thumbnail, and its originals.
--
-- A card is served only with its thumbnail ready (the read path checks both). Rows with a ready
-- thumbnail and no card (everything made before this migration) are picked up by the backfill in
-- bounded batches. A retire that finds the photo eligible again (re-approved after the sweep read it)
-- keeps both markers and clears only readiness, so the backfill makes both objects again.
--
-- Additive only.

ALTER TABLE media_assets
    ADD COLUMN IF NOT EXISTS card_variant TEXT,
    ADD COLUMN IF NOT EXISTS card_ready_at TIMESTAMPTZ;

ALTER TABLE media_assets
    ADD CONSTRAINT media_assets_card_variant_check
        CHECK (card_variant IS NULL OR card_variant IN ('v1-card-1080'));

-- Card readiness needs the card marker. Safe during a rolling deploy: an older replica touches
-- neither column. (No CHECK ties card_ready_at to thumbnail_ready_at: an older replica clears the
-- thumbnail columns without knowing the card, and such a CHECK would fail its whole sweep. The card
-- read path requires a ready thumbnail instead.)
ALTER TABLE media_assets
    ADD CONSTRAINT media_assets_card_ready_needs_variant_check
        CHECK (card_ready_at IS NULL OR card_variant IS NOT NULL);

-- Backfill scan: approved, live profile images missing a ready card or a ready thumbnail, oldest
-- first. The thumbnail half also catches a row an older replica's sweep un-readied (card_ready_at
-- left set) whose photo was approved again. JdbcMediaThumbnailRepository.listMissing uses exactly
-- this predicate.
CREATE INDEX IF NOT EXISTS idx_media_assets_card_backfill
ON media_assets(created_at, id)
WHERE (card_ready_at IS NULL OR thumbnail_ready_at IS NULL)
  AND thumbnail_failed_at IS NULL
  AND deleted_at IS NULL
  AND media_type = 'image'
  AND processing_status = 'ready'
  AND moderation_status = 'approved'
  AND intended_album_kind = 'profile';

-- Reconciler walk: every asset that has (or may have) either derived object, by id.
-- JdbcMediaThumbnailRepository.listWithVariant uses exactly this predicate.
CREATE INDEX IF NOT EXISTS idx_media_assets_rendition_present
ON media_assets(id)
WHERE thumbnail_variant IS NOT NULL OR card_variant IS NOT NULL;

-- V130's idx_media_assets_thumbnail_backfill and idx_media_assets_thumbnail_present stay: replicas
-- from before this migration scan with them during a rolling deploy. A later migration may drop
-- idx_media_assets_thumbnail_backfill once no such replica can run (nothing here uses it).
