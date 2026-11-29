-- G3-B Boost report (MONETIZATION_SPEC "Boost result analytics"). What the booster received during a
-- Boost's window: people who viewed them (Viewed Me rules), Sparks, likes and new conversations.
--
-- The counts are frozen on the first report read after the Boost ends. Views and Sparks are one
-- aggregated activity row per (recipient, actor) whose occurred_at moves on every repeat, so a live
-- count would shrink when a viewer from the window comes back later; frozen, the report the booster
-- reopens says what it said the first time. report_seen_at makes "show the report once" hold across
-- the booster's devices (phone and web). Counts only: no identity is stored here.
ALTER TABLE boost_activations
    ADD COLUMN IF NOT EXISTS report_frozen_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS report_profile_views INTEGER,
    ADD COLUMN IF NOT EXISTS report_sparks INTEGER,
    ADD COLUMN IF NOT EXISTS report_likes INTEGER,
    ADD COLUMN IF NOT EXISTS report_new_conversations INTEGER,
    ADD COLUMN IF NOT EXISTS report_seen_at TIMESTAMPTZ;
