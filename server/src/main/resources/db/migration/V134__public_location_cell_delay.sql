-- Others see a new cell only after ~5 minutes in it (founder decision 2026-11-29, G3-E; GRID
-- "Location privacy"). A member watched while moving (a streetcar down St Clair) would otherwise
-- leave a trail of cells, one per update, for anyone watching their distance. Now:
--
--   own_geom              the member's latest reported CELL. Their OWN discovery centre (Grid, Swipe,
--                         Tonight, distances they see) uses it at once.
--   geom                  the PUBLIC cell: what everyone ELSE sees (Grid membership, distance
--                         bucket and order on the target side, profile distance, favorites, Tonight,
--                         Swipe eligibility of the target, the reach rule's target side). Unchanged
--                         meaning for every existing target-side reader, and the GiST index on it
--                         (V4) keeps serving radius membership.
--   public_pending_since  when the member first reported own_geom while it differed from geom;
--                         NULL when they agree. Once it is 5 minutes old, geom advances to own_geom.
--
-- Promotion happens (a) in the trigger below, on the member's next location write once the pending
-- cell is 5 minutes old (two consecutive reports >= 5 min apart in the cell), and (b) for a member
-- who stopped sending, in PublicLocationPromotionWorker's periodic sweep. A first-ever location is
-- public at once, so new members appear immediately. Cells only: both columns hold cell centres and
-- accuracy stays NULL (the V116 trigger still snaps geom, clears accuracy and labels the geohash from
-- the public cell; nothing reads the geohash).

ALTER TABLE user_locations ADD COLUMN IF NOT EXISTS own_geom GEOGRAPHY(Point, 4326);
ALTER TABLE user_locations ADD COLUMN IF NOT EXISTS public_pending_since TIMESTAMPTZ;

-- Backfill (the V116 trigger only snaps geom, a no-op here): everyone's own cell is their current cell.
UPDATE user_locations SET own_geom = geom WHERE own_geom IS NULL;

-- The sweep reads only rows with a pending cell.
CREATE INDEX IF NOT EXISTS idx_user_locations_public_pending
    ON user_locations (public_pending_since)
    WHERE public_pending_since IS NOT NULL;

-- Two points are the same point (cells are snapped, so the coordinates compare exactly).
CREATE OR REPLACE FUNCTION pynapli_same_cell(a geography, b geography)
RETURNS boolean
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
AS $$
    SELECT CASE
        WHEN a IS NULL OR b IS NULL THEN a IS NULL AND b IS NULL
        ELSE ST_X(a::geometry) = ST_X(b::geometry) AND ST_Y(a::geometry) = ST_Y(b::geometry)
    END
$$;

-- The public-cell delay, enforced for every writer. Its own trigger, so V116's function stays as it
-- was; it fires after user_locations_store_cell (row triggers fire in name order), so geom is
-- already the snapped cell here. Which column a writer changed says what it meant:
--   * own_geom changed (JdbcLocationRepository, the one app writer): the member moved. The public
--     cell first catches up with a pending cell that is already 5 minutes old; then the new own cell
--     is pending from now, unless it is the public cell again.
--   * only geom changed (seeds, load-test scripts, tests, the sweep, or an instance still on the
--     previous build during a rolling deploy): a direct placement, public and own at once.
--   * neither changed (the same cell reported again): a pending cell 5 minutes old is promoted;
--     otherwise the row is kept as written.
-- An INSERT is a first-ever location: public at once.
CREATE OR REPLACE FUNCTION pynapli_user_locations_public_cell()
RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    public_cell geography;
BEGIN
    IF TG_OP = 'INSERT' THEN
        -- The app writes both columns as the same cell; a writer that names only geom gets it copied.
        NEW.own_geom := COALESCE(NEW.own_geom, NEW.geom);
        NEW.public_pending_since := NULL;
    ELSIF NEW.own_geom IS NULL THEN
        NEW.own_geom := NEW.geom;
        NEW.public_pending_since := NULL;
    ELSIF NOT pynapli_same_cell(pynapli_location_cell(NEW.own_geom), OLD.own_geom) THEN
        public_cell :=
            CASE
                WHEN OLD.public_pending_since IS NOT NULL
                     AND OLD.public_pending_since <= now() - interval '5 minutes'
                THEN OLD.own_geom
                ELSE OLD.geom
            END;
        NEW.geom := public_cell;
        NEW.geohash := pynapli_location_cell_label(NEW.geom);
        NEW.public_pending_since :=
            CASE WHEN pynapli_same_cell(pynapli_location_cell(NEW.own_geom), public_cell) THEN NULL ELSE now() END;
    ELSIF NOT pynapli_same_cell(NEW.geom, OLD.geom) THEN
        NEW.own_geom := NEW.geom;
        NEW.public_pending_since := NULL;
    ELSIF OLD.public_pending_since IS NOT NULL
          AND OLD.public_pending_since <= now() - interval '5 minutes' THEN
        NEW.geom := pynapli_location_cell(NEW.own_geom);
        NEW.geohash := pynapli_location_cell_label(NEW.geom);
        NEW.public_pending_since := NULL;
    END IF;
    -- Whatever path, the own cell is a cell.
    NEW.own_geom := pynapli_location_cell(NEW.own_geom);
    RETURN NEW;
END
$$;

DROP TRIGGER IF EXISTS user_locations_store_public_cell ON user_locations;
CREATE TRIGGER user_locations_store_public_cell
BEFORE INSERT OR UPDATE ON user_locations
FOR EACH ROW
EXECUTE FUNCTION pynapli_user_locations_public_cell();

-- After the trigger exists: an INSERT that names no own_geom (an older build, a seed) gets it there.
ALTER TABLE user_locations ALTER COLUMN own_geom SET NOT NULL;
