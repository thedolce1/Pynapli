-- RT-3 review fixes (docs/RED_TEAM_2026_12.md RT-3; TRUST_AND_SAFETY_SPEC "Partner Links"). V169 may
-- already be applied, so everything here is a follow-up.

-- RT-1's 7-day re-invite rule must bind only a decline the target made themselves, never a system
-- decline (an accept refused for an inviter-side cause, account deletion, the auto-decline when either
-- person links elsewhere). Set to the recipient on the recipient's own decline; null otherwise, and
-- cleared when the row is reused for a new invite.
ALTER TABLE user_profile_links ADD COLUMN IF NOT EXISTS declined_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL;

-- Declines still inside RT-1's 7-day window can't be told apart after the fact; treat them as the
-- recipient's own, so a decline made before this migration keeps its re-invite rule. Older declines no
-- longer matter to the rule.
UPDATE user_profile_links
SET declined_by_user_id = linked_user_id
WHERE status = 'declined'
  AND declined_by_user_id IS NULL
  AND updated_at >= now() - interval '7 days';

-- V169's backfill copied unlinks of accounts that were already deleted. Apply the deletion rule
-- (JdbcAccountDeletionActions) to them: a deleted account's own rows go, and on the other person's rows
-- the deleted account's id is cleared (the survivor keeps the unlink time).
DELETE FROM profile_link_unlinks plu
USING users u
WHERE u.id = plu.user_id
  AND u.deleted_at IS NOT NULL;

UPDATE profile_link_unlinks plu
SET linked_user_id = NULL
FROM users u
WHERE u.id = plu.linked_user_id
  AND u.deleted_at IS NOT NULL;
