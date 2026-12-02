-- Swipe 2, slice S2-1 (SWIPE_IMPLEMENTATION_SPEC "Unmatch", "Stale deck sessions").
--
-- swipe_unmatches: one row per pair that has unmatched (Tinder-like: either side, silent, final). The
-- match row itself is deleted in the same transaction (cascading its acknowledgements, celebrations and
-- undelivered side effects), so this row is what remembers the unmatch:
--   * no match is ever inserted again for the pair (Swipe, like-back, Psync resolution);
--   * both people's live decisions on each other stay (an un-rewindable pass both ways): neither is
--     dealt the other in Swipe or Psync again, and neither can rewind or like back toward the other;
--   * the pair's conversation is hidden from both and closed for messaging (MessagingConversationGuard,
--     mirroring a block), while its messages and participant rows stay server-side so a report can
--     still quote them;
--   * the Grid is not affected (the unmatch is lighter than a block).
-- An account deletion removes the row with the user.
CREATE TABLE swipe_unmatches (
    user_a UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    user_b UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    -- Who unmatched. Never shown to the other person; kept for moderation and support only.
    unmatched_by_user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_a, user_b),
    CONSTRAINT swipe_unmatches_canonical_order_check CHECK (user_a < user_b),
    CONSTRAINT swipe_unmatches_by_member_check CHECK (unmatched_by_user_id IN (user_a, user_b))
);

-- "Everyone I unmatched or who unmatched me", read per viewer by the messaging guard.
CREATE INDEX idx_swipe_unmatches_user_b ON swipe_unmatches (user_b);

-- SwipeDeckPruneWorker deletes deck sessions (their cards cascade) once no card token in them can be
-- accepted any more; it scans by generation time.
CREATE INDEX IF NOT EXISTS idx_swipe_deck_sessions_generated_at
ON swipe_deck_sessions (generated_at);
