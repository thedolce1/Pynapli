-- G3-G (rural and sparse areas): discovery radius steps now reach 250 km and 500 km. Beyond 100 km a
-- public distance reads in coarser buckets still, so a far card never resolves finer than its radius
-- step warrants. Mirrored exactly by DistanceRounding.toPublicDistanceMeters():
--   < 2 km -> 1 km; < 10 km -> whole km; < 50 km -> 5 km steps; < 100 km -> 10 km steps;
--   < 250 km -> 25 km steps; otherwise 50 km steps.
-- Everything under 100 km reads exactly as before (V94).
CREATE OR REPLACE FUNCTION pynapli_public_distance_m(d double precision)
RETURNS integer
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
AS $$
    SELECT CASE
        WHEN d < 2000 THEN 1000
        WHEN d < 10000 THEN (floor(d / 1000) * 1000)::integer
        WHEN d < 50000 THEN (floor(d / 5000) * 5000)::integer
        WHEN d < 100000 THEN (floor(d / 10000) * 10000)::integer
        WHEN d < 250000 THEN (floor(d / 25000) * 25000)::integer
        ELSE (floor(d / 50000) * 50000)::integer
    END
$$;
