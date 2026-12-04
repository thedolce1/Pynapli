-- S2-4c review: the gender lock fingerprint (V154) also covers aliases of one mailbox, so deleting an
-- account and re-registering as alex+2@gmail.com or a.lex@googlemail.com does not reset the lock.
--
-- users.email_canonical_hash: the SHA-256 (encoded like email_hash) of the canonical form of the
-- address (server auth/security canonicalEmail: normalised, `+tag` removed on every domain, and for
-- gmail.com / googlemail.com the local part's dots removed and googlemail.com read as gmail.com). Set
-- at every account creation that sets email_hash (email sign-up, social sign-up with an authoritative
-- address). Nullable and NOT unique: it is not an identifier (aliases are distinct addresses that may
-- each hold an account) and a unique violation would read as "address taken" at sign-up. No backfill:
-- raw addresses are never stored. Nulled at account deletion like email_hash; never returned, never
-- logged.
--
-- gender_lock_fingerprints gains the kind 'email_canonical' (HMAC with K2 over
-- "gender-lock:email_canonical:" + users.email_canonical_hash). NOT VALID, then VALIDATE: every
-- existing row passes the wider CHECK.
ALTER TABLE users
ADD COLUMN IF NOT EXISTS email_canonical_hash TEXT;

ALTER TABLE gender_lock_fingerprints
DROP CONSTRAINT IF EXISTS gender_lock_fingerprints_kind_check;

ALTER TABLE gender_lock_fingerprints
ADD CONSTRAINT gender_lock_fingerprints_kind_check CHECK (
    kind IN ('email', 'email_canonical', 'google', 'apple')
) NOT VALID;

ALTER TABLE gender_lock_fingerprints VALIDATE CONSTRAINT gender_lock_fingerprints_kind_check;
