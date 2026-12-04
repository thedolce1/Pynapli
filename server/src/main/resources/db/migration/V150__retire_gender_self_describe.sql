-- S2-4c (founder decision 2026-12-03): gender has no "Self-describe" option and no "no gender"
-- choice any more; it is one of the five ProfileTaxonomies keys and required.
--
-- Members who had self-described their gender go back to "not picked yet": gender and its free-text
-- label are cleared, and the app asks them to pick one of the five before the main app (the
-- "Pick your gender" gate). Until they do they have no member kind, exactly like a member who never
-- set a gender. Orientation's own self-describe (orientation / orientation_detail) is untouched.
--
-- The gender_detail column stays (no destructive schema change; the server no longer reads or writes
-- it for gender, and account deletion still scrubs it).
--
-- Deliberately NO CHECK constraint on profiles.gender: during a rolling deploy an older replica can
-- still write 'self_describe', and a CHECK would turn that into a 500 on its profile saves. The
-- server's validation (ProfileRequestParsers: INVALID_GENDER) is the authority, and the clients treat
-- any value outside the five as "not picked yet" (ProfileTaxonomies.needsGender).
UPDATE profiles
SET gender = NULL,
    gender_detail = NULL
WHERE gender = 'self_describe';
