-- G3-F privacy follow-up: a Travel point or planned trip can now be a pin dropped anywhere (snapped to
-- its ~1 km cell), which for a trip is likely the traveller's hotel. Keep two points:
--   geom / latitude,longitude : what OTHER people are matched and measured against (the labelled
--                               directory city's point, or a coarse 0.05-degree cell when no city is
--                               within ~50 km). Every existing reader of these columns is a reader
--                               on behalf of someone else, so they stay coarse with no SQL change.
--   own_geom / own_latitude,own_longitude : the traveller's own pin cell, read only for the
--                               traveller's own centre (their Grid, deck, distances they see).
-- Rows written before this migration were directory places, so own_* stays NULL and readers fall
-- back to geom.
ALTER TABLE travel_locations ADD COLUMN IF NOT EXISTS own_geom geography(Point, 4326);

ALTER TABLE travel_trips ADD COLUMN IF NOT EXISTS own_latitude DOUBLE PRECISION;
ALTER TABLE travel_trips ADD COLUMN IF NOT EXISTS own_longitude DOUBLE PRECISION;
