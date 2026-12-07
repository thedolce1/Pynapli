-- Psync P-5 (PSYNC_SPEC "Privacy and retention (P-5)").
--
-- M8: what both partners see about the shared deck is identical. Since P-5, completion freezes ONE
-- dropped count per session (every dealt card dropped for the couple, answered or not), written to both
-- participant rows of final_dropped_unanswered (V157; the name predates P-5), and each participant's own
-- answers on the cards that were NOT dropped (final_reviewed). final_both_liked is the session's
-- both-liked count over those cards, the same on both rows. An ended session's recap reads only these, so
-- neither a later block or deletion nor the decision retention below can change it.
ALTER TABLE psync_session_participants
    ADD COLUMN final_reviewed INTEGER CHECK (final_reviewed >= 0),
    ADD COLUMN final_both_liked INTEGER CHECK (final_both_liked >= 0);

-- M11 retention markers: when the sweep minimised a session's card snapshots (7 days after it ended), and
-- when it deleted its cards and decisions (90 days after it ended).
ALTER TABLE psync_sessions
    ADD COLUMN cards_minimised_at TIMESTAMPTZ,
    ADD COLUMN decisions_purged_at TIMESTAMPTZ;

-- Sessions completed before P-5: the two partners' frozen dropped counts could differ (the per-viewer
-- rule). Make them equal (the larger), so the two recaps say the same deck size.
UPDATE psync_session_participants p
SET final_dropped_unanswered = m.max_dropped
FROM (
    SELECT session_id, MAX(final_dropped_unanswered) AS max_dropped
    FROM psync_session_participants
    WHERE final_dropped_unanswered IS NOT NULL
    GROUP BY session_id
) m
WHERE p.session_id = m.session_id
  AND p.final_dropped_unanswered IS DISTINCT FROM m.max_dropped;

-- ... and freeze their recap counts as they read today, before the decision retention can remove them.
-- Reviewed is capped at the (equalised) deck size, so no legacy recap says more reviewed than dealt.
UPDATE psync_session_participants p
SET final_reviewed = LEAST(
        (
            SELECT COUNT(*) FROM psync_session_actions a
            WHERE a.session_id = p.session_id AND a.actor_user_id = p.user_id
        ),
        GREATEST(s.deck_size - COALESCE(p.final_dropped_unanswered, 0), 0)
    ),
    final_both_liked = (
        SELECT COUNT(*) FROM (
            SELECT a.target_user_id
            FROM psync_session_actions a
            WHERE a.session_id = p.session_id AND a.action IN ('like', 'pineapple_like')
            GROUP BY a.target_user_id
            HAVING COUNT(DISTINCT a.actor_user_id) = 2
        ) both_liked
    )
FROM psync_sessions s
WHERE s.id = p.session_id
  AND s.status = 'completed';

-- The retention sweep finds ended sessions by when they ended (a session cancelled without an ended_at
-- falls back to its deadline), oldest first. One partial index per sweep step, each predicate the step's
-- own WHERE (DataRetentionService), so neither step walks sessions it has already handled:
-- MINIMISE_OLD_PSYNC_CARD_SNAPSHOTS (not yet minimised, not yet purged) ...
CREATE INDEX IF NOT EXISTS idx_psync_sessions_retention_minimise
    ON psync_sessions ((COALESCE(ended_at, expires_at)))
    WHERE status IN ('completed', 'expired', 'cancelled')
      AND decisions_purged_at IS NULL
      AND cards_minimised_at IS NULL;
-- ... and PURGE_OLD_PSYNC_DECISIONS (not yet purged).
CREATE INDEX IF NOT EXISTS idx_psync_sessions_retention_purge
    ON psync_sessions ((COALESCE(ended_at, expires_at)))
    WHERE status IN ('completed', 'expired', 'cancelled')
      AND decisions_purged_at IS NULL;

-- Account deletion minimises every card that shows the deleted member: as the target, or as a target's
-- partner mini (the expression the presence watch also reads).
CREATE INDEX IF NOT EXISTS idx_psync_session_cards_target
    ON psync_session_cards(target_user_id);
CREATE INDEX IF NOT EXISTS idx_psync_session_cards_partner_mini
    ON psync_session_cards((card_snapshot -> 'linkedPartner' ->> 'userId'));
