-- Grid dense pre-cut (GRID_IMPLEMENTATION_SPEC "Dense pre-cut"): a cut rank must include every
-- Grid-visible member who hides distance, wherever they are in the radius, because their order bucket
-- does not depend on where they are (V95). This partial index lets the cut read just those members
-- (usually a small share of everyone) instead of scanning discovery_settings.
CREATE INDEX IF NOT EXISTS idx_discovery_settings_grid_hidden_distance
ON discovery_settings (user_id)
WHERE show_distance = false AND grid_visible = true AND incognito = false;
