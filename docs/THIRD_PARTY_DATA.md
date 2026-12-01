# Third-Party Data

Datasets bundled into the product, with their licenses and attribution obligations.

## GeoNames place directory (travel-mode search)

- **What:** `server/src/main/resources/travel/travel_places.tsv.gz` — world cities (GeoNames
  `cities15000` + `admin1CodesASCII` region names) and US ZIP / Canadian forward-sortation-area
  postal centroids (GeoNames postal exports). Backs `GET /v1/location/travel/search`.
- **License:** [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Attribution required.
- **Attribution:** "Contains data from [GeoNames](https://www.geonames.org), licensed under
  CC BY 4.0."
- **Regeneration:** `scripts/generate-travel-places.sh <workdir>` (header comment documents the
  source download URLs). The TSV header carries a version stamp the server's startup loader uses
  to decide whether to reload `travel_places`.
- **In the app:** the attribution line is shown under Travel mode search results (where the data
  is displayed) and as "Place data: GeoNames (CC BY 4.0)" in Settings > Legal, linking to
  geonames.org (`LegalLinks.GEONAMES_ATTRIBUTION` / `LegalLinks.GEONAMES`).

## OpenStreetMap venues (Playing Tonight venue directory)

- **What:** `tonight_venues` rows imported from OpenStreetMap elements tagged `amenity=swingerclub`
  (nodes, ways and relations at their centre; name and point only), by `TonightVenueDatasetLoader` from
  `server/src/main/resources/tonight/tonight_venues.tsv.gz`. Founder decisions 2026-11-30: only
  `amenity=swingerclub`, never a bulk `amenity=nightclub` import, never private homes or house parties;
  each imported venue is shown only after an admin approves it. Admin-added venues (lifestyle bars,
  sauna clubs, party venues) sit in the same table.
- **License:** [ODbL 1.0](https://opendatacommons.org/licenses/odbl/). The venue table is treated as a
  derivative database: attribution is required, and if the derivative database is publicly used, it
  (or the changes) must be offered under ODbL. Counsel to confirm the share-alike scope before launch.
- **Attribution:** "© OpenStreetMap contributors (ODbL)" (`LegalLinks.OSM_ATTRIBUTION`), linking to
  https://www.openstreetmap.org/copyright (`LegalLinks.OSM`).
- **Regeneration:** `scripts/generate-tonight-venues.sh [--allow-small] [overpass.json]` (Overpass query
  in the header; needs curl, jq, gzip). It refuses an Overpass `remark` (incomplete result) and fewer
  than 100 venues, and drops `access=private` and lifecycle-tagged elements. The TSV header carries a
  UTC timestamp version, generation time, source and licence line. A new version is UPSERTED, never
  replaced, and never overwrites the live name or point: OSM's values sit beside them for an admin to
  apply; a rename or a move over 75 m sends the venue back to review, a venue gone from OSM is flagged,
  and admin decisions and edits survive.
- **Not yet shipped:** no dataset resource is committed (T4a). Without it the loader skips quietly and
  only admin-added venues exist. Committing the generated `.gz` is the step that imports OSM data.
- **In the app:** every nearby-venue answer carries the attribution line for the client to show with
  the list (T4c), and Settings > Legal shows "Venue data: © OpenStreetMap contributors (ODbL)".
