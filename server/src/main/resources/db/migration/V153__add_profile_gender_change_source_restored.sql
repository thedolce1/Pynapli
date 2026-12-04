-- S2-4c review (founder decision 2026-12-03, "deletion fingerprint"): an account created with an
-- email address or a Google / Apple sign-in that matches a gender lock fingerprint of a deleted
-- account (V154 gender_lock_fingerprints, kept 12 months) starts with that gender, recorded as a
-- 'restored' row. 'restored' counts like 'editor' for the lock: the one in-app change is already
-- used, so deleting and re-registering never resets it.
--
-- changed_by stays NULL for 'restored' (no admin involved). V151's
-- `(source = 'support') = (changed_by IS NOT NULL)` CHECK already requires exactly that, so only the
-- source CHECK changes. NOT VALID, then VALIDATE: every existing row passes the wider CHECK.
ALTER TABLE profile_gender_changes
DROP CONSTRAINT IF EXISTS profile_gender_changes_source_check;

ALTER TABLE profile_gender_changes
ADD CONSTRAINT profile_gender_changes_source_check CHECK (
    source IN ('onboarding', 'gate', 'editor', 'support', 'restored')
) NOT VALID;

ALTER TABLE profile_gender_changes VALIDATE CONSTRAINT profile_gender_changes_source_check;
