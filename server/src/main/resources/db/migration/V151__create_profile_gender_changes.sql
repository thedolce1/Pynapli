-- S2-4c gender lock (founder decision 2026-12-03; PROFILE_SETTINGS_SPEC "Gender lock").
--
-- Kind-based filters ("Looking for", "Who can like me", Tonight's looking-for) are only honest if a
-- member cannot flip their gender at will. Rule, enforced by the server inside the profile write's
-- transaction (row lock on profiles):
--   - setting a gender from none (sign-up "Your profile" step, the "Pick your gender" gate) is free;
--   - after that the member gets exactly ONE change in the app, from the profile editor;
--   - any further change through the member API is refused with GENDER_CHANGE_LOCKED;
--   - support (an admin) can always set it.
--
-- Every set or change writes one row here. A member is locked when they have at least one 'editor'
-- row ('editor' rows are only ever written for a real change from one of the five keys to another;
-- a first set is 'onboarding' or 'gate'). Existing members start with their one change available
-- (no backfill). Also a moderation signal (TRUST_AND_SAFETY_SPEC). Deleted with the account.
--
-- changed_by is the admin's X-Admin-Id for 'support' rows (free text, like admin_audit_log), else NULL.
CREATE TABLE IF NOT EXISTS profile_gender_changes (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    from_gender TEXT,
    to_gender TEXT NOT NULL,
    source TEXT NOT NULL,
    changed_by TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT profile_gender_changes_source_check CHECK (source IN ('onboarding', 'gate', 'editor', 'support')),
    CONSTRAINT profile_gender_changes_changed_by_check CHECK ((source = 'support') = (changed_by IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS idx_profile_gender_changes_user ON profile_gender_changes (user_id, created_at);
