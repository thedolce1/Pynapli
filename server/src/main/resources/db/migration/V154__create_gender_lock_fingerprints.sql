-- S2-4c review (founder decision 2026-12-03): the gender lock must not be reset by deleting the
-- account and registering again. On account deletion, before the identifiers are anonymised, the
-- server keeps for 12 months a minimal record per sign-in identifier of the deleted account:
--
--   kind         'email' | 'google' | 'apple'
--   fingerprint  a keyed one-way code: HMAC-SHA256 with the server's contact block target key (K2)
--                over a domain-separated input ("gender-lock:email:" + users.email_hash, or
--                "gender-lock:google:" / "gender-lock:apple:" + the provider subject). Never the
--                address or the subject; without K2 it cannot be matched to anything.
--   gender       the deleted account's gender (one of the five), only written when it had one.
--   expires_at   12 months after the deletion; expired rows are never read and are purged by the
--                data retention job (DataRetentionService).
--
-- Deliberately NO user id: the row must not link back to the deleted account. A later deletion of an
-- account with the same identifier overwrites the row (ON CONFLICT (kind, fingerprint) DO UPDATE).
-- Never returned by any API and never logged.
CREATE TABLE IF NOT EXISTS gender_lock_fingerprints (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    fingerprint TEXT NOT NULL,
    kind TEXT NOT NULL,
    gender TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT gender_lock_fingerprints_kind_check CHECK (kind IN ('email', 'google', 'apple')),
    CONSTRAINT gender_lock_fingerprints_gender_check CHECK (gender IN ('man', 'woman', 'trans_man', 'trans_woman', 'non_binary')),
    CONSTRAINT gender_lock_fingerprints_kind_fingerprint_key UNIQUE (kind, fingerprint)
);

-- The retention purge.
CREATE INDEX IF NOT EXISTS idx_gender_lock_fingerprints_expires ON gender_lock_fingerprints (expires_at);
