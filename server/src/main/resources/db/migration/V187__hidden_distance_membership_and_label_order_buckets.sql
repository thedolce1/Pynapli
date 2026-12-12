-- SEC-5 location privacy.
--
-- #31: hiding distance must hide the place, not only the number. Radius membership used the member's
-- 0.01-degree cell whether or not they show distance, so an attacker moving their own centre and
-- stepping the radius could bracket a hidden-distance member to that ~1 km cell. A member who hides
-- distance is now matched from their effective point snapped to a 0.05-degree block (~5.6 km
-- north-south), the size the Tonight "Just my city" fallback already uses. Every radius membership test
-- (Grid, Swipe deck, like/rewind eligibility, Tonight feed, the Select reach policy and the sparse-radius
-- ladder) goes through pynapli_membership_distance_m. Residual: the 0.05-degree block itself is still
-- learnable by repeated probing, and a watcher sees when the member crosses into another block.
-- Pre-filters pad the radius by CoarseLocation.PREFILTER_PAD_METERS (4 km, at least half a block's
-- diagonal at the equator), so the exact test never misses anyone.
--
-- #33: result order must not be a finer distance signal than the distance label. For members who show
-- distance the order bucket was whole km at every distance; it is now the label's own bucket
-- (pynapli_public_distance_m: 1 km under 2 km, whole km to 10 km, then 5, 10, 25 and 50 km steps).
-- Within one bucket the order is the stable pseudo-random tiebreak. The hidden-distance branch is
-- unchanged. V95 is not edited; this replaces the function body with the same signature.

CREATE OR REPLACE FUNCTION pynapli_hidden_distance_point(g geography)
RETURNS geography
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
AS $$
    SELECT ST_SnapToGrid(g::geometry, 0.05)::geography
$$;

-- Distance used for radius membership. show_distance NULL (no settings row) keeps the cell test, as
-- before; such a member is not discoverable anyway.
CREATE OR REPLACE FUNCTION pynapli_membership_distance_m(
    show_distance boolean,
    viewer geography,
    target geography
)
RETURNS double precision
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
AS $$
    SELECT CASE
        WHEN show_distance IS FALSE
            THEN ST_Distance(pynapli_location_cell(viewer), pynapli_hidden_distance_point(target))
        ELSE pynapli_coarse_distance_m(viewer, target)
    END
$$;

CREATE OR REPLACE FUNCTION pynapli_order_bucket_m(
    show_distance boolean,
    coarse_distance_m double precision,
    radius_m integer,
    seed text,
    candidate uuid
)
RETURNS integer
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
AS $$
    SELECT CASE
        WHEN show_distance THEN pynapli_public_distance_m(GREATEST(coarse_distance_m, 0))
        ELSE ((pynapli_order_tiebreak(seed || ':hidden', candidate)
               % GREATEST(1, LEAST(radius_m, 25000) / 1000)) * 1000)::integer
    END
$$;
