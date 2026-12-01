-- Tonight T1 (founder 2026-11-30): how precisely a Playing Tonight session is placed on the Tonight
-- map, chosen per session and only ever COARSER than the zone.
--   zone : the ~2 km zone of the owner's public cell (the default, and every session before T1).
--   city : the nearest directory city to the owner's public point (travel point when travelling),
--          else a coarse 0.05-degree cell; the session joins that city's bubble.
-- No location is stored here: the point is derived at read time from the same public geoms the
-- feed already reads.
ALTER TABLE tonight_sessions
    ADD COLUMN IF NOT EXISTS location_precision text NOT NULL DEFAULT 'zone';

ALTER TABLE tonight_sessions DROP CONSTRAINT IF EXISTS tonight_sessions_location_precision_check;
ALTER TABLE tonight_sessions
    ADD CONSTRAINT tonight_sessions_location_precision_check CHECK (location_precision IN ('zone', 'city'));

-- The nearest-city lookup (feed, per city-precision row, and the existing Travel labelling) ranges
-- over a latitude band; without this it scanned the whole directory.
CREATE INDEX IF NOT EXISTS idx_travel_places_city_lat_lon
    ON travel_places (latitude, longitude)
    WHERE kind = 'city';
