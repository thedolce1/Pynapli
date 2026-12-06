-- Psync P-2: a counter of the session's setup. It goes up whenever the setup both partners agree to
-- changes (a filter or deck-size suggestion, a location reset). Undoing a failed deal (V158's
-- deck_empty_at and clearing both Start taps) only applies to the setup that deal was made from, so a
-- late undo can never mark, or clear the Start taps of, a newer setup.
ALTER TABLE psync_sessions ADD COLUMN setup_version INTEGER NOT NULL DEFAULT 0;
