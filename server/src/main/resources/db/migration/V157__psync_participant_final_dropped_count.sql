-- Psync P-1: each participant's count of dealt cards dropped for them that they never answered, frozen
-- when the session completes. While a session is active or paused the count is computed live (cards drop
-- as targets turn ineligible, are blocked, hidden or reported, or hide from the participant). Once it has
-- ended the frozen value is read instead, so re-fetching an old session can't reveal what happened to
-- its targets afterwards. NULL: the session never completed (it was cancelled, or not yet ended).
ALTER TABLE psync_session_participants
    ADD COLUMN final_dropped_unanswered INTEGER CHECK (final_dropped_unanswered >= 0);
