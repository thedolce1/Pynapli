-- RT-5 D1 (founder decisions 2026-12-08, TRUST_AND_SAFETY_SPEC "Couple verification"):
--
-- (a) "Couple verified" is an approved joint couple selfie: both faces, one pose, taken while linked.
--     It is no longer derived from two individual verifications.
-- (b) When either person's main photo changes, both badges are cleared: that person's individual
--     "Verified" (profiles.verified_at / face_photo_verified_at) and the couple badge of their link.
--
-- The main photo is never stored: it is the first ready, approved, visible profile image, in the
-- Grid hydration order. pynapli_main_profile_photo() is that rule as a function (a parity IT pins it to
-- the Grid thumbnail). Approval pins the main photo it saw; deferred constraint triggers on the media
-- writes that can change it compare the current main photo with the pins and clear what no longer
-- matches.

-- 1. Attempts know their kind; a couple attempt names the partner it was taken with.
ALTER TABLE photo_verifications
    ADD COLUMN IF NOT EXISTS kind TEXT NOT NULL DEFAULT 'single',
    ADD COLUMN IF NOT EXISTS partner_user_id UUID REFERENCES users(id) ON DELETE SET NULL;

ALTER TABLE photo_verifications
    DROP CONSTRAINT IF EXISTS photo_verifications_kind_check;
ALTER TABLE photo_verifications
    ADD CONSTRAINT photo_verifications_kind_check CHECK (kind IN ('single', 'couple'));

-- At most one open attempt per user and kind (a person can hold a single and a couple attempt).
DROP INDEX IF EXISTS idx_photo_verifications_one_open;
CREATE UNIQUE INDEX IF NOT EXISTS idx_photo_verifications_one_open
ON photo_verifications(user_id, kind)
WHERE status IN ('challenged', 'pending');

CREATE INDEX IF NOT EXISTS idx_photo_verifications_partner_open
ON photo_verifications(partner_user_id)
WHERE partner_user_id IS NOT NULL AND status IN ('challenged', 'pending');

-- 2. The pins.
ALTER TABLE profiles ADD COLUMN IF NOT EXISTS verified_photo_id UUID;
ALTER TABLE user_profile_links
    ADD COLUMN IF NOT EXISTS couple_verified_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS couple_verified_photo_id UUID;

CREATE INDEX IF NOT EXISTS idx_user_profile_links_couple_verified
ON user_profile_links(user_id)
WHERE couple_verified_at IS NOT NULL;

-- 3. The main photo: exactly the WHERE and ORDER BY of the Grid hydration lateral
--    (grid/JdbcGridHydrationSql.kt, profile_photo).
CREATE OR REPLACE FUNCTION pynapli_main_profile_photo(p_user_id UUID) RETURNS UUID AS $$
    SELECT mai.media_asset_id
    FROM media_albums ma
    JOIN media_album_items mai
      ON mai.album_id = ma.id
     AND mai.removed_at IS NULL
    JOIN media_assets m
      ON m.id = mai.media_asset_id
     AND m.owner_user_id = ma.owner_user_id
     AND m.deleted_at IS NULL
    WHERE ma.owner_user_id = p_user_id
      AND ma.kind = 'profile'
      AND ma.visibility_status = 'visible'
      AND ma.deleted_at IS NULL
      AND m.media_type = 'image'
      AND m.processing_status = 'ready'
      AND m.moderation_status = 'approved'
      AND m.intended_album_kind = 'profile'
    ORDER BY mai.sort_order ASC, mai.added_at DESC, m.id ASC
    LIMIT 1
$$ LANGUAGE sql STABLE;

-- Existing individual verifications are pinned to today's main photo, so they survive until it changes.
UPDATE profiles
SET verified_photo_id = pynapli_main_profile_photo(user_id)
WHERE verified_at IS NOT NULL;

-- 4. The recheck: clears what the user's current main photo no longer matches. Returns at once when
--    the user holds neither badge (most media writes).
CREATE OR REPLACE FUNCTION pynapli_recheck_photo_verification(p_user_id UUID) RETURNS void AS $$
DECLARE
    v_main UUID;
    v_partner UUID;
BEGIN
    IF p_user_id IS NULL THEN
        RETURN;
    END IF;
    -- Lock first, the rows an approval writes: the profile, and both directed rows of the active link
    -- (in id order, the order approveCouple locks them, so two rechecks or a recheck and an approval
    -- never deadlock). A concurrent approval is then committed before the guard reads, and under READ
    -- COMMITTED the statements below see its pin, so a reorder racing an approval still clears it.
    PERFORM 1 FROM profiles WHERE user_id = p_user_id FOR UPDATE;
    PERFORM 1
    FROM user_profile_links
    WHERE (user_id = p_user_id OR linked_user_id = p_user_id)
      AND status = 'active'
    ORDER BY id
    FOR UPDATE;
    IF NOT EXISTS (SELECT 1 FROM profiles WHERE user_id = p_user_id AND verified_at IS NOT NULL)
       AND NOT EXISTS (SELECT 1 FROM user_profile_links WHERE user_id = p_user_id AND couple_verified_at IS NOT NULL) THEN
        RETURN;
    END IF;
    v_main := pynapli_main_profile_photo(p_user_id);

    UPDATE profiles
    SET verified_at = NULL,
        face_photo_verified_at = NULL,
        verified_photo_id = NULL,
        updated_at = now()
    WHERE user_id = p_user_id
      AND verified_at IS NOT NULL
      AND verified_photo_id IS DISTINCT FROM v_main;

    FOR v_partner IN
        SELECT linked_user_id
        FROM user_profile_links
        WHERE user_id = p_user_id
          AND couple_verified_at IS NOT NULL
          AND couple_verified_photo_id IS DISTINCT FROM v_main
    LOOP
        UPDATE user_profile_links
        SET couple_verified_at = NULL,
            couple_verified_photo_id = NULL,
            updated_at = now()
        WHERE (user_id = p_user_id AND linked_user_id = v_partner)
           OR (user_id = v_partner AND linked_user_id = p_user_id);
    END LOOP;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION pynapli_recheck_photo_verification_trigger() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        PERFORM pynapli_recheck_photo_verification(OLD.owner_user_id);
        RETURN OLD;
    END IF;
    PERFORM pynapli_recheck_photo_verification(NEW.owner_user_id);
    IF TG_OP = 'UPDATE' AND OLD.owner_user_id IS DISTINCT FROM NEW.owner_user_id THEN
        PERFORM pynapli_recheck_photo_verification(OLD.owner_user_id);
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- 5. Deferred to commit, so a multi-statement write is judged on its final state, never an
--    intermediate order (a clear is one-way and visible). Never on thumbnail columns.
DROP TRIGGER IF EXISTS trg_media_album_items_recheck_verification ON media_album_items;
CREATE CONSTRAINT TRIGGER trg_media_album_items_recheck_verification
    AFTER INSERT OR DELETE OR UPDATE OF sort_order, added_at, removed_at, album_id, media_asset_id
    ON media_album_items
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION pynapli_recheck_photo_verification_trigger();

DROP TRIGGER IF EXISTS trg_media_assets_recheck_verification ON media_assets;
CREATE CONSTRAINT TRIGGER trg_media_assets_recheck_verification
    AFTER UPDATE OF processing_status, moderation_status, deleted_at, media_type, intended_album_kind
    ON media_assets
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN (OLD.intended_album_kind = 'profile' OR NEW.intended_album_kind = 'profile')
    EXECUTE FUNCTION pynapli_recheck_photo_verification_trigger();

-- The profile album's visibility_status / deleted_at have no in-product writer, so media_albums has
-- no trigger (re-check this if one is added).

-- 6. A link that leaves 'active' loses its couple verification on both rows, whichever path ends it
--    (unlink, account deletion). acceptInvitation also resets it, so a relink starts unverified.
CREATE OR REPLACE FUNCTION pynapli_clear_couple_verification_on_status() RETURNS trigger AS $$
BEGIN
    IF NEW.status IS DISTINCT FROM OLD.status AND NEW.status <> 'active' THEN
        NEW.couple_verified_at := NULL;
        NEW.couple_verified_photo_id := NULL;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_user_profile_links_clear_couple_verification ON user_profile_links;
CREATE TRIGGER trg_user_profile_links_clear_couple_verification
    BEFORE UPDATE OF status ON user_profile_links
    FOR EACH ROW
    EXECUTE FUNCTION pynapli_clear_couple_verification_on_status();

-- 7. A link that leaves 'active' also ends the pair's open couple attempts (challenged or waiting for
--    review), so a stale attempt never blocks the next partner's challenge and a relinked pair is never
--    verified from a selfie taken during the previous link. decided_at is set, so the selfie goes at the
--    next retention sweep. (Approval and the status read also ignore attempts older than the link.)
CREATE OR REPLACE FUNCTION pynapli_expire_couple_attempts_on_unlink() RETURNS trigger AS $$
BEGIN
    UPDATE photo_verifications
    SET status = 'expired',
        decided_at = COALESCE(decided_at, now()),
        updated_at = now()
    WHERE kind = 'couple'
      AND status IN ('challenged', 'pending')
      AND ((user_id = NEW.user_id AND partner_user_id = NEW.linked_user_id)
        OR (user_id = NEW.linked_user_id AND partner_user_id = NEW.user_id));
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_user_profile_links_expire_couple_attempts ON user_profile_links;
CREATE TRIGGER trg_user_profile_links_expire_couple_attempts
    AFTER UPDATE OF status ON user_profile_links
    FOR EACH ROW
    WHEN (OLD.status = 'active' AND NEW.status IS DISTINCT FROM 'active')
    EXECUTE FUNCTION pynapli_expire_couple_attempts_on_unlink();
