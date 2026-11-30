-- G3-G (rural and sparse areas): Swipe decks may search the 250 km and 500 km steps
-- (DiscoveryRadiusSteps), so a deck session can record a radius up to 500 km. V44 capped it at
-- 100 km; never edit an applied migration, so the check is replaced here.
ALTER TABLE swipe_deck_sessions DROP CONSTRAINT IF EXISTS swipe_deck_sessions_radius_check;
ALTER TABLE swipe_deck_sessions
    ADD CONSTRAINT swipe_deck_sessions_radius_check CHECK (radius_meters BETWEEN 1000 AND 500000);
