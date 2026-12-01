#!/usr/bin/env bash
# Regenerates server/src/main/resources/tonight/tonight_venues.tsv.gz from OpenStreetMap
# (Playing Tonight T4 venue directory, PLAYING_TONIGHT_SPEC "Venue check-in (T4)").
#
# Source data (c) OpenStreetMap contributors, licensed ODbL 1.0
# (https://opendatacommons.org/licenses/odbl/). The venue table is treated as a derivative database;
# see docs/THIRD_PARTY_DATA.md for the attribution and share-alike obligations.
#
# Founder decisions 2026-11-30: ONLY `amenity=swingerclub` is imported (nodes, ways and relations,
# ways/relations at their centre). Never a bulk `amenity=nightclub` import, never private homes or
# house parties. Every imported venue starts `pending_review`: members see it only after an admin
# approves it (/v1/admin/tonight-venues).
#
# Usage:
#   ./scripts/generate-tonight-venues.sh                 # queries the public Overpass API
#   ./scripts/generate-tonight-venues.sh <overpass.json> # uses an Overpass JSON export you saved
# Needs curl (online mode), jq and gzip. Set OVERPASS_URL to use another Overpass instance.
#
# Output TSV columns: osm_type, osm_id, name, latitude, longitude. Unnamed elements are dropped.
# First line is a #pynapli-tonight-venues header with a version the server's startup loader
# (TonightVenueDatasetLoader) compares with the loaded one; a new version is UPSERTED (admin decisions
# survive; changed venues go back to review; vanished ones are flagged, never deleted).
# Commit the .gz to ship it; with no resource the server skips the import.
set -euo pipefail

out_dir="$(dirname "$0")/../server/src/main/resources/tonight"
mkdir -p "$out_dir"
out="$out_dir/tonight_venues.tsv"
generated="$(date -u +%Y-%m-%d)"
version="osm-$(date -u +%Y%m%d)"

query='[out:json][timeout:300];
(
  node["amenity"="swingerclub"];
  way["amenity"="swingerclub"];
  relation["amenity"="swingerclub"];
);
out center tags;'

if [[ $# -ge 1 ]]; then
  json="$1"
else
  json="$(mktemp)"
  trap 'rm -f "$json"' EXIT
  curl -sSf --max-time 400 \
    --data-urlencode "data=$query" \
    "${OVERPASS_URL:-https://overpass-api.de/api/interpreter}" > "$json"
fi

{
  echo "#pynapli-tonight-venues version=$version generated=$generated source=OpenStreetMap(amenity=swingerclub) licence=ODbL-1.0 attribution=\"(c) OpenStreetMap contributors\""
  jq -r '
    .elements[]
    | select((.tags.name // "") != "")
    | [ .type,
        (.id | tostring),
        (.tags.name | gsub("[\t\r\n]+"; " ")),
        ((.lat // .center.lat) | tostring),
        ((.lon // .center.lon) | tostring) ]
    | select(.[3] != "null" and .[4] != "null")
    | @tsv
  ' "$json"
} > "$out"

gzip -nf9 "$out"
echo "Wrote $out.gz ($(gzip -dc "$out.gz" | tail -n +2 | wc -l) venues, version $version)"
