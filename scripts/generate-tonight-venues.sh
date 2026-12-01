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
# house parties: `access=private` elements and elements carrying lifecycle-prefixed tags (disused:,
# abandoned:, was:, demolished:, removed:, razed:, destroyed:, closed:, construction:, proposed:) are
# dropped. Every imported venue starts `pending_review`: members see it only after an admin approves
# it (/v1/admin/tonight-venues).
#
# Usage:
#   ./scripts/generate-tonight-venues.sh [--allow-small] [<overpass.json>]
# Without a file it queries the public Overpass API (set OVERPASS_URL for another instance). Needs
# curl (online mode), jq and gzip.
#
# Safety checks (a bad export must never reach the loader, which flags venues missing from it):
#   - an Overpass `remark` (timeout, out of memory: a truncated result) fails the run;
#   - fewer than MIN_ROWS (100) venues fails the run unless --allow-small.
#
# Output TSV columns: osm_type, osm_id, name, latitude, longitude (jq @tsv escapes, which the loader
# undoes). Unnamed elements are dropped. The first line is a #pynapli-tonight-venues header whose
# version (osm-YYYYMMDDTHHMMSSZ, UTC) the server's TonightVenueDatasetLoader compares with the loaded
# one; a new version is UPSERTED (admin decisions and edits survive; OSM changes are flagged for an
# admin; vanished venues are flagged, never deleted). Commit the .gz to ship it; with no resource the
# server skips the import.
set -euo pipefail

MIN_ROWS=100
allow_small=false
if [[ "${1:-}" == "--allow-small" ]]; then
  allow_small=true
  shift
fi

out_dir="$(dirname "$0")/../server/src/main/resources/tonight"
mkdir -p "$out_dir"
out="$out_dir/tonight_venues.tsv"
generated="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
version="osm-$(date -u +%Y%m%dT%H%M%SZ)"

query='[out:json][timeout:300];
(
  node["amenity"="swingerclub"]["access"!="private"];
  way["amenity"="swingerclub"]["access"!="private"];
  relation["amenity"="swingerclub"]["access"!="private"];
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

if ! jq -e '.remark == null' "$json" > /dev/null; then
  echo "Overpass returned a remark (incomplete result): $(jq -r '.remark' "$json")" >&2
  exit 1
fi

rows="$(jq -r '
  .elements[]
  | select((.tags.name // "") != "")
  | select((.tags.access // "") != "private")
  | select([(.tags // {}) | keys[] | test("^(disused|abandoned|was|demolished|removed|razed|destroyed|closed|construction|proposed):")] | any | not)
  | [ .type,
      (.id | tostring),
      .tags.name,
      ((.lat // .center.lat) | tostring),
      ((.lon // .center.lon) | tostring) ]
  | select(.[3] != "null" and .[4] != "null")
  | @tsv
' "$json")"

count=0
if [[ -n "$rows" ]]; then
  count="$(printf '%s\n' "$rows" | wc -l | tr -d ' ')"
fi
if [[ "$count" -lt "$MIN_ROWS" && "$allow_small" != true ]]; then
  echo "Only $count venues (minimum $MIN_ROWS); refusing to write. Re-run with --allow-small if that is expected." >&2
  exit 1
fi

{
  echo "#pynapli-tonight-venues version=$version generated=$generated source=OpenStreetMap(amenity=swingerclub) licence=ODbL-1.0 attribution=\"(c) OpenStreetMap contributors\""
  if [[ -n "$rows" ]]; then printf '%s\n' "$rows"; fi
} > "$out"

gzip -nf9 "$out"
echo "Wrote $out.gz ($count venues, version $version)"
