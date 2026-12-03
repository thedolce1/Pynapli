-- Swipe 2, slice S2-3b review: the deck rank's `pineapple_likes` lookup (JdbcSwipeDeckRankSql) reads the
-- viewer's live Pineapple Likes newest first, bounded, on every deck page. idx_swipe_actions_target_likes
-- (V45) holds every live like and Pineapple Like on a member, ordered by sender, so a popular member's
-- lookup read all their likes and sorted them. This partial index holds only live Pineapple Likes (scarce
-- inventory), in the lookup's order, with the sender included for the join to the rank's candidates.
CREATE INDEX IF NOT EXISTS idx_swipe_actions_target_pineapple_likes
ON swipe_actions (target_user_id, created_at DESC)
INCLUDE (actor_user_id)
WHERE action = 'pineapple_like'
  AND rewound_at IS NULL;
