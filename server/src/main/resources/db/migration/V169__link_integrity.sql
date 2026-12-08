-- RT-3 link integrity (docs/RED_TEAM_2026_12.md R3, R4, C1-C4; TRUST_AND_SAFETY_SPEC "Partner Links").

-- C2: the two accounts shared a device when this link was activated (a signup device hash in
-- account_device_links, or a session device id in user_sessions). A boolean only: no device value is
-- copied here. Set on both directed rows at activation, for admin link review. Never blocks a link.
ALTER TABLE user_profile_links ADD COLUMN IF NOT EXISTS device_overlap BOOLEAN NOT NULL DEFAULT false;

-- C4: an append-only log of ended links that were actually active (R4: a pending invite that ended is
-- never an unlink). One row per directed link row per unlink, so a pair that links and unlinks twice
-- counts twice, which `user_profile_links` (rows reused on relink) and `profile_link_history` (first
-- invite / first acceptance only) cannot show. Kept by a trigger in the same transaction as every
-- unlink, so no code path can skip it. When an account is deleted its own rows go, and on the other
-- person's rows the partner id is cleared (JdbcAccountDeletionActions): the survivor keeps the time of
-- the unlink, so a throwaway that deletes itself never wipes the other account's cooldown or count.
CREATE TABLE IF NOT EXISTS profile_link_unlinks (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    linked_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    unlinked_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_profile_link_unlinks_user_time ON profile_link_unlinks (user_id, unlinked_at DESC);
CREATE INDEX IF NOT EXISTS idx_profile_link_unlinks_linked ON profile_link_unlinks (linked_user_id);

-- Existing ended links: an unlinked row with an acceptance was a real link (rows from deleted accounts'
-- pending invites have no accepted_at). Only the latest unlink per directed row survives in the source.
INSERT INTO profile_link_unlinks (user_id, linked_user_id, unlinked_at)
SELECT user_id, linked_user_id, unlinked_at
FROM user_profile_links
WHERE status = 'unlinked'
  AND unlinked_at IS NOT NULL
  AND accepted_at IS NOT NULL;

CREATE OR REPLACE FUNCTION pynapli_record_profile_link_unlink() RETURNS trigger AS $$
BEGIN
    IF NEW.status = 'unlinked' AND OLD.status = 'active' THEN
        INSERT INTO profile_link_unlinks (user_id, linked_user_id, unlinked_at)
        VALUES (NEW.user_id, NEW.linked_user_id, COALESCE(NEW.unlinked_at, now()));
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_user_profile_links_unlink_log ON user_profile_links;
CREATE TRIGGER trg_user_profile_links_unlink_log
    AFTER UPDATE OF status ON user_profile_links
    FOR EACH ROW
    EXECUTE FUNCTION pynapli_record_profile_link_unlink();
