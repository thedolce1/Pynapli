-- P-4 M12 (PSYNC_SPEC "Deck rules (P-4)"): at the deal, the targets both partners answered in the same
-- earlier Psync session within 30 days stay out of the couple's deck (psyncCoupleAnsweredTargets). That
-- read starts from one partner's decisions across all their sessions; the existing indexes are keyed by
-- session first, so this one finds them by actor.
CREATE INDEX IF NOT EXISTS idx_psync_session_actions_actor_target
    ON psync_session_actions(actor_user_id, target_user_id, created_at);
