-- SEC-1 birthdate lock: when the member last changed their birthdate in the profile editor (a first
-- birthdate is not a change). Before age verification one change per 30 days; after it, none.
ALTER TABLE profiles ADD COLUMN IF NOT EXISTS birthdate_changed_at TIMESTAMPTZ;
