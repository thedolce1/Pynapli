-- Psync P-2 M3: when both partners tapped Start and the deal found nobody for the agreed setup, the
-- session goes back to 'ready' with both Start taps cleared and this set, so either partner's next
-- read says "Nobody matches your filters yet" and offers to change them. Cleared when the setup
-- changes (suggest-filters) and when a deal succeeds.
ALTER TABLE psync_sessions ADD COLUMN deck_empty_at TIMESTAMPTZ;
