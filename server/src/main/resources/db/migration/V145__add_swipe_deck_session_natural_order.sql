-- Swipe 2, slice S2-3 review (S3, SWIPE_IMPLEMENTATION_SPEC "Ranking (S2-3)", "Rank caching").
--
-- The natural order a deck session was ranked in for its first page: up to 200 unboosted ids plus the
-- boosted, the viewer cell it was ranked from (keyed with the server-only ranking key, never a readable
-- location), and whether the list holds everyone the rank could deal. Later pages of the same session
-- re-rank only these ids (fresh eligibility, exclusions and card data) instead of ranking the whole radius again, and rank
-- the whole radius again only when the list runs out. Per viewer only: never shared across viewers.
-- NULL = no stored order (a session from before this column, or one whose rank came back empty).
-- Deleted with its session by SwipeDeckPruneWorker.
ALTER TABLE swipe_deck_sessions
ADD COLUMN IF NOT EXISTS natural_order JSONB;
