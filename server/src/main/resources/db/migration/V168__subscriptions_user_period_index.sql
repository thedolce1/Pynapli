-- RT-2 (red team R2): the Travel plan gate (pynapli_plan_tier_rank_window, V167) reads a member's own
-- and their linked partner's subscriptions with statuses outside the V29 partial index
-- (idx_subscriptions_user_active covers only 'active' and 'grace'). Without this index each call,
-- made once per active Travel row in the Grid and Swipe queries, scans the whole subscriptions table.
-- A plain index on (user_id, current_period_end) serves every status window the gate and the sweep use.
CREATE INDEX IF NOT EXISTS idx_subscriptions_user_period
    ON subscriptions (user_id, current_period_end DESC);
