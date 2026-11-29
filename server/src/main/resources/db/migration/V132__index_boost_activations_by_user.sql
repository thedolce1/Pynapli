-- The Boost report (latest Boost per person) and the Boost's Viewed Me unlock (any Boost that ended in
-- the last 24 hours) read a person's Boosts whatever their status; the V34 indexes cover 'active'
-- rows only.
CREATE INDEX IF NOT EXISTS idx_boost_activations_user_ends
ON boost_activations(user_id, ends_at DESC);
