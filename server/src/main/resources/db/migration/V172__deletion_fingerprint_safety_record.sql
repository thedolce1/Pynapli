-- RT-5 D4 (founder decision 2026-12-08): deleting the account and signing up again must not wipe a
-- quarantine or the blocks against the account. The S2-4c deletion fingerprint (V154/V155) is
-- extended, not replaced: the same row per sign-in identifier now also carries a sealed safety record.
--
--   gender       now nullable: a row is also written for an account with no gender when it carries a
--                safety record. The gender CHECK still holds (NULL passes it).
--   safety_seal  AES-256-GCM over the account's risk score (only when 50 or more: friction or worse)
--                and the ids of live members who had blocked it. The key is derived from the
--                identifier itself, HMAC-SHA256(K2, "deletion-seal:" + kind + ":" + value), and is
--                never stored, so the record opens only when that identifier signs up again. Nothing
--                readable links the row to the deleted account (PRIVACY_POLICY_DRAFT "Safety record
--                after deletion"). NULL when there is nothing to carry.
--
-- The 12-month retention sweep (DataRetentionService) deletes whole rows, so it covers the seal.
ALTER TABLE gender_lock_fingerprints ALTER COLUMN gender DROP NOT NULL;
ALTER TABLE gender_lock_fingerprints ADD COLUMN IF NOT EXISTS safety_seal BYTEA;

-- A block carried onto a returning account (D4). Hidden from the blocker's Blocked list and data
-- export, which would otherwise reveal the new account; enforced like any block, either way. An
-- explicit block of the same account turns it into an ordinary one (carried = false).
ALTER TABLE user_blocks ADD COLUMN IF NOT EXISTS carried BOOLEAN NOT NULL DEFAULT false;

-- The ban-alias check (JdbcAuthUserActions canonicalAddressIsBanned) runs on every unauthenticated
-- email and social sign-up: a tiny partial index keeps it an index lookup, never a scan of users.
CREATE INDEX IF NOT EXISTS idx_users_banned_email_canonical
    ON users (email_canonical_hash)
    WHERE status = 'banned' AND deleted_at IS NULL AND email_canonical_hash IS NOT NULL;
