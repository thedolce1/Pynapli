-- RT-2 (red team 2026-12-08, R2 and M2).
--
-- 1. pynapli_plan_tier_rank: a member's paid plan right now, as a rank (2 = Select, 1 = Social,
--    0 = Free), by exactly the rules SubscriptionService.getEntitlement applies (the
--    ACTIVE_ENTITLEMENT_QUERY in JdbcSubscriptionEntitlementSql): their own active or in-grace
--    subscription, an active stored entitlement (admin, promo), or the subscription of the partner
--    they are linked to (plans are 2-for-1 for linked couples). Keep the two in step.
--
--    Plans lapse by time (current_period_end passes, an entitlement's ends_at passes, a link ends),
--    with no event to hook, so every reader of an active Travel row or a planned trip asks this at
--    read time: a Travel row counts only while its owner can hold Travel (Social or Select; Social is
--    the one-switch preview), and a planned trip shows only while its owner is on Select (planning is
--    Select). A lapsed, refunded or unlinked member's Travel row is ignored the moment the plan ends,
--    and TravelPlanEnforcement then ends it for good.
CREATE OR REPLACE FUNCTION pynapli_plan_tier_rank(target_user_id UUID)
RETURNS INTEGER
LANGUAGE sql
STABLE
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
          AND s.status IN ('active', 'grace')
          AND s.current_period_start <= now()
          AND s.current_period_end > now()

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
          AND (e.ends_at IS NULL OR e.ends_at > now())

        UNION ALL

        SELECT CASE s.tier WHEN 'select' THEN 2 WHEN 'social' THEN 1 ELSE 0 END AS tier_rank
        FROM user_profile_links upl
        JOIN users linked_user
          ON linked_user.id = upl.linked_user_id
         AND linked_user.status = 'active'
         AND linked_user.deleted_at IS NULL
        JOIN subscriptions s
          ON s.user_id = linked_user.id
         AND s.status IN ('active', 'grace')
         AND s.current_period_start <= now()
         AND s.current_period_end > now()
        WHERE upl.user_id = target_user_id
          AND upl.status = 'active'
          AND upl.unlinked_at IS NULL
    ) plan
$$;

-- An active Travel row counts only while this is true for its owner (Social or Select).
CREATE OR REPLACE FUNCTION pynapli_travel_held(target_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
AS $$
    SELECT pynapli_plan_tier_rank(target_user_id) >= 1
$$;

-- A planned trip (Visiting soon) shows only while this is true for its owner (Select).
CREATE OR REPLACE FUNCTION pynapli_trips_held(target_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
AS $$
    SELECT pynapli_plan_tier_rank(target_user_id) >= 2
$$;

-- 2. M2: which inventory row paid for a Boost, so a refunded subscription's Boost (paid from the
--    plan's included allowance, allowance_period_start IS NOT NULL) can be ended while a Boost the
--    member bought separately stands. Older rows stay NULL and are never ended by a refund (they
--    run out within the hour anyway).
ALTER TABLE boost_activations
    ADD COLUMN IF NOT EXISTS consumed_inventory_id UUID REFERENCES premium_inventory(id) ON DELETE SET NULL;
