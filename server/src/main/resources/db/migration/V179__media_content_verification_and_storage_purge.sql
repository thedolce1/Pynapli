-- SEC-3 (media hardening). Additive only.
--
-- Content verification (findings 26/28/29): album and chat images are uploaded to a private staging
-- key (uploads/{assetId}), never to the key that is served (media/{assetId}). On upload-complete or
-- chat send the server sniffs the bytes, decodes them (24 MP bomb guard), re-encodes a metadata-free
-- JPEG to the served key and deletes the staged original.
--
--   upload_object_key       the staging key the client PUT to; NULL once the staged object is deleted
--                           (or for uploads that went straight to the served key: selfies, videos,
--                           rows from before this migration).
--   content_check_required  true for staged uploads: such a row can't become ready/approved until
--                           content_verified_at is set (markMediaAssetReadyApproved checks it).
--                           Rows from before this migration stay false (legacy, served as they were).
--   content_verified_at     when the clean copy was written and the row's type/size/dimensions were
--                           replaced with the clean copy's.
--
-- Storage purge (finding 50): the cleanup sweep deletes the storage objects before the row, and
-- records it here so the delete is retried until it succeeds and never repeated after.
--
--   storage_purged_at           every object of the row is gone (row kept only while a message still
--                               references it; message rows have no ON DELETE action, V76).
--   storage_purge_attempted_at  last attempt, so a row whose delete keeps failing goes to the back
--                               of the next sweep instead of blocking it.

ALTER TABLE media_assets
    ADD COLUMN IF NOT EXISTS upload_object_key TEXT,
    ADD COLUMN IF NOT EXISTS content_check_required BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS content_verified_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS storage_purged_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS storage_purge_attempted_at TIMESTAMPTZ;

-- Staged originals whose delete failed after the clean copy was written: retried by the cleanup sweep.
CREATE INDEX IF NOT EXISTS idx_media_assets_staged_leftover
ON media_assets(id)
WHERE upload_object_key IS NOT NULL
  AND content_verified_at IS NOT NULL;
