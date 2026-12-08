-- RT-2 review fixes (red team 2026-12-08, R2): time alone must never end Travel quickly.
--
-- V166's pynapli_plan_tier_rank counted a subscription only while status IN ('active','grace') AND
-- current_period_end > now(). Play moves the period end only after the renewal charge, and our RTDN
-- or the 5-minute sync stores it after that; a sync that lands in that gap even stores the row as
-- 'expired' (the applier maps a verified period end in the past to 'expired'). For that window a
-- paying member looked planless: readers hid their Travel and the sweep (TravelPlanEnforcement)
-- ended it for good, cancelling their trip (and Social cannot re-enable for 30 days).
--
-- Two windows now, one function:
--
-- * Read gate (pynapli_plan_tier_rank -> pynapli_travel_held / pynapli_trips_held): a subscription
--   counts while status IN ('active','grace','expired') and its period ended less than an hour ago.
--   One hour covers the renewal-to-sync gap (RTDN is seconds, the sync worker 5 minutes) with room
--   for an outage, and 'expired' is included because a sync inside the gap stores exactly that. The
--   cost is that someone who really lapsed stays discoverable as a traveller for at most an hour
--   after the period they paid for. 'revoked' (refund/revocation) never counts, so events stay
--   immediate. 'pending' (an unverified purchase) never counts for readers.
--
-- * Sweep (pynapli_plan_tier_rank_at(user, now() - interval '3 days')): the sweep ends a row only
--   when its owner has held no plan at any time in the last three days: any non-revoked status
--   ('pending' = account hold / paused, 'expired', 'canceled' included) whose period ended within
--   the buffer still counts. This is a superset of the read gate, so it never makes anyone more
--   visible: it only keeps the row so Travel resumes if the renewal does land. Explicit events
--   (refund/revocation, admin revoke, unlink) keep ending rows immediately via the read gate.
--
-- Stored entitlements and the linked partner's subscription get the same window. The link itself
-- must be active now (an unlink is an event). Statuses outside these sets never count.
--
-- COST: pynapli_plan_tier_rank_window cannot be inlined (MAX over UNION ALL) and is evaluated per
-- active Travel row in the Grid precut, the wide-pool KNN, the Swipe deck and presence. An explicit
-- high COST makes the planner apply the spatial and cheap predicates first. The thin wrappers are
-- plain SQL and inline into their callers, leaving the window function's cost in the plan.
CREATE OR REPLACE FUNCTION pynapli_plan_tier_rank_window(
    target_user_id UUID,
    held_since TIMESTAMPTZ,
    subscription_statuses TEXT[]
)
RETURNS INTEGER
LANGUAGE sql
STABLE
COST 500
AS $$
    SELECT COALESCE(MAX(plan.tier_rank), 0)
    FROM (
        SELECT CASE s.tier WHEN 'select' THEN 2 WHEN 'social' THEN 1 ELSE 0 END AS tier_rank
        FROM subscriptions s
        JOIN users u
          ON u.id = s.user_id
         AND u.status = 'active'
         AND u.deleted_at IS NULL
        WHERE s.user_id = target_user_id
          AND s.status = ANY(subscription_statuses)
          AND s.current_period_start <= now()
          AND s.current_period_end > held_since

        UNION ALL

        SELECT CASE e.tier WHEN 'select' THEN 2 WHEN 'social' THEN 1 ELSE 0 END AS tier_rank
        FROM entitlements e
        JOIN users u
          ON u.id = e.user_id
         AND u.status = 'active'
         AND u.deleted_at IS NULL
        WHERE e.user_id = target_user_id
          AND e.status = 'active'
          AND e.starts_at <= now()
          AND (e.ends_at IS NULL OR e.ends_at > held_since)

        UNION ALL

        SELECT CASE s.tier WHEN 'select' THEN 2 WHEN 'social' THEN 1 ELSE 0 END AS tier_rank
        FROM user_profile_links upl
        JOIN users linked_user
          ON linked_user.id = upl.linked_user_id
         AND linked_user.status = 'active'
         AND linked_user.deleted_at IS NULL
        JOIN subscriptions s
          ON s.user_id = linked_user.id
         AND s.status = ANY(subscription_statuses)
         AND s.current_period_start <= now()
         AND s.current_period_end > held_since
        WHERE upl.user_id = target_user_id
          AND upl.status = 'active'
          AND upl.unlinked_at IS NULL
    ) plan
$$;

-- Read gate: the plan a member holds for what others see (one hour renewal buffer, see above).
CREATE OR REPLACE FUNCTION pynapli_plan_tier_rank(target_user_id UUID)
RETURNS INTEGER
LANGUAGE sql
STABLE
COST 500
AS $$
    SELECT pynapli_plan_tier_rank_window(
        target_user_id,
        now() - interval '1 hour',
        ARRAY['active', 'grace', 'expired']::TEXT[]
    )
$$;

-- Sweep: the best plan the member held at any time since [as_of] (any non-revoked status). The
-- sweep calls it with now() - interval '3 days'.
CREATE OR REPLACE FUNCTION pynapli_plan_tier_rank_at(target_user_id UUID, as_of TIMESTAMPTZ)
RETURNS INTEGER
LANGUAGE sql
STABLE
COST 500
AS $$
    SELECT pynapli_plan_tier_rank_window(
        target_user_id,
        as_of,
        ARRAY['active', 'grace', 'pending', 'expired', 'canceled']::TEXT[]
    )
$$;

-- Same bodies as V166, now with the explicit cost.
CREATE OR REPLACE FUNCTION pynapli_travel_held(target_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
COST 500
AS $$
    SELECT pynapli_plan_tier_rank(target_user_id) >= 1
$$;

CREATE OR REPLACE FUNCTION pynapli_trips_held(target_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
COST 500
AS $$
    SELECT pynapli_plan_tier_rank(target_user_id) >= 2
$$;
