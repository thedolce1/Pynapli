# Pynapli Grid Implementation Spec

## Purpose

This document captures how Pynapli should implement its Grindr-inspired grid so it stays fast, minimal, location-aware, battery-conscious, and technically correct.

The grid is not a social feed and not a swipe deck. It is a live ranked card index.

Core rule:

> Grid is for now. Swipe is for intent.

For grid load-test targets, dense-city scale requirements, and production performance gates, use [PRODUCTION_READINESS_AND_QUALITY_SPEC.md](PRODUCTION_READINESS_AND_QUALITY_SPEC.md) alongside this document.

## Product Contract

The grid answers:

> Who is relevant near me right now?

The grid should feel:

- Instant
- Dense
- Minimal
- Alive
- Stable
- Filterable
- Low-clutter

Users can message from the grid without matching, subject to the recipient's messaging settings.

## Non-Negotiable UX Rules

1. Every grid card represents exactly one autonomous user.
2. No primary couple cards.
3. Linked partners appear only as a small linked-partner icon/avatar.
4. Grid cards stay extremely minimal.
5. Filters carry complexity, not cards.
6. Opening and closing a profile must return the user to the exact same grid position.
7. Filter changes must not visually nuke the whole grid.
8. Distance and presence updates must not constantly reshuffle the grid.
9. Grid messaging is allowed without matching.
10. Battery usage must be conservative.
11. No count of people anywhere on the Grid (founder rule 2026-12-04): not on the filter sheet's
    apply button ("Apply"), the refresh pill ("New people nearby"), the context strip or the
    Favorites header. Counts that are not people on the Grid (active filters, Boost inventory) stay.

## Grid Card Design

Show only:

- Main thumbnail
- Display name
- Online indicator
- Distance, if visible
- Tiny linked-partner avatar/icon, if linked
- Under that mini only, a tiny caption with the partner's own declared age and a short gender mark
  ("34 · W"; M, W, TM, TW, NB; no mark for self-describe), plan G2-3. Only where the mini already
  shows: the server fills `LinkedPartnerMiniDto.age` / `gender` in the same gated row as the mini and
  strips them with it. Never a couple label ("MF"/"FF"), never inferred.

Do not show:

- Bio
- Intent chips
- Lifestyle tags
- Full verification stacks
- Album labels, unless later proven necessary and kept extremely subtle
- Compatibility scores
- Preference lists

The card should answer:

1. Who is this?
2. Are they active?
3. How close are they?
4. Are they linked?

Everything else belongs in filters, profile view, Activity, or chat.

## Linked Partner Display

Every linked partner remains an autonomous account.

Example:

- Alex is 1 km away.
- Jamie is 9 km away.
- Alex and Jamie are linked.

Grid behavior:

- Alex appears as Alex at 1 km.
- Jamie appears as Jamie at 9 km.
- Alex's card can show a tiny Jamie avatar/link icon.
- Jamie's card can show a tiny Alex avatar/link icon.
- The grid must not merge them into a single couple card.

Linked icon tap/long press can show:

- Linked with Jamie
- Partner online/recent state, if allowed
- Partner distance, if allowed
- View profile

If the linked partner hides distance, omit distance or show "distance hidden."

## Backend Architecture

### Data Shape

`POST /v1/grid/query` returns lightweight card DTOs (`GridDtos.kt`), never full profiles: no full bio,
photo lists, album metadata, full preferences, chat history or sensitive profile fields. Full profile
data loads only when a profile opens (`GET /v1/profiles/{id}`).

### Grid Query Pipeline

```text
authenticated user
-> privacy and safety exclusions
-> block/hide exclusions
-> location radius (PostGIS ST_DWithin, <-> nearest-neighbor ordering, GiST index)
-> active filters
-> subscription visibility limits
-> ranking
-> stable cursor pagination
-> lightweight card DTOs
```

Redis holds presence TTLs, the ranked-candidate cache (see Performance Targets), rate limits and
boost state. Authoritative profile state never lives only in Redis.

### Pagination

Sealed, stable cursor pagination. Never offset pagination for the live grid (inserts and removals
make offset pages unstable). The cursor carries the filter hash, rank position (boost bucket, order
bucket, order tiebreak), user-id tie-breaker and seen-count state for tier depth. It is **opaque**:
AES-256-GCM under a key derived from the cursor secret, random nonce, `g2.` prefix; old `v1.`
cursors are rejected as `INVALID_GRID_CURSOR`. Pages are at least 12 cards (`MIN_PAGE_SIZE`); only
the tier depth cap can make a final page shorter. A sparse-area widened answer (see "Default Deck /
Never-Empty") pages under its own scope: the ladder step it was searched at (100, 250 or 500 km, G3-G)
plus the radius the viewer asked for (`gridScopeHash(widenedFromRadiusMeters = ...)`). The client keeps
sending its own radius; a cursor that does not decode under the normal scope is tried under each ladder
step above it, so a widened cursor only ever continues the request that produced it, at its own step.

### Locked cards past the tier depth (Section 3, 2026-11-25)

A Grindr-style paywall on tap. Server side only so far; the client half is a separate slice.

- **Opt-in.** A request with `acceptLockedCards = true` keeps paging past the viewer's tier depth.
  Without it (every client older than Section 3), the Grid stops at the depth with
  `resultLimitReached`, exactly as before, so an old client can never show a locked card as a
  tappable profile. The opt-in is part of the cursor scope (appended only when set), so an opted-in
  cursor never continues a request without it. Saved filters never store it.
- **Windows (endless since G3-D, 2026-11-27).** Positions are 0-based over the whole served list.
  Free: unlocked 0–59, then locked with no end. Social: unlocked 0–599, then locked with no end.
  Select: never locked. The locked window is unbounded (`gridLockedPreviewDepth = Int.MAX_VALUE`), so
  paging continues for as long as there are ranked people, exactly as far as Select's reach, and ends
  only when the candidates run out (no `nextCursor`, `resultLimitReached = false`). Founder direction:
  Grindr's grid is an endless scroll; even a Free viewer can scroll for a long time, and a tap on a
  card past the limit opens the paywall. The old window ends (Free 600, Social 1,200) are gone. These
  come from `EntitlementPolicy` (`gridResultDepthLimit`, `gridLockedPreviewDepth`, `gridUnlockTier`).
- **Decided per page on the server.** Locked or not is a function of the sealed cursor's seen count
  and the entitlement read on that request; nothing from the client. An upgrade or downgrade applies
  on the next page under the same cursor (the scope binds the opt-in, not the tier). A cursor issued
  with a requested page size above the new tier's cap is refused after a tier change
  (`INVALID_GRID_CURSOR`), as before Section 3: page size is in the scope. A page can straddle the
  depth (Social's 600 is not a multiple of 90): locking is per position. Widened (sparse-area) pages
  carry the same seen count, so they lock the same way.
- **Rank and cache.** Locking happens after the rank, the shared rank cache and the per-viewer
  block/hide/online filtering. The cache key and cached rows hold nothing per viewer or per tier.
  Locking never reorders anything (`GridRankOrderPinTest`, `GridLockedCardsIntegrationTest`).
- **A locked card has no identity.** It is built from an allowlist (`toLockedGridCardDto`):
  `userId` and `rankToken` are an opaque per-viewer token, `"locked_"` + base64url of the first 16
  bytes of HMAC-SHA256(viewer id ‖ member id), keyed from the discovery cursor secret under its own
  label. It is stable for that viewer, differs for every other viewer, and never parses as a UUID, so
  every person-targeted route refuses it like any malformed id (`LockedCardTokenRouteRejectionTest`)
  and the presence stream drops it. `displayName` is `""`; `linkedPartner`, `activeAgo`,
  `visitingFrom` and `visitingUntil` are null. It keeps only what a tile shows: the approved
  thumbnail (same URL rules as an unlocked card), the online dot, the public distance bucket when
  the member shows distance, and the `visiting`, `tonightActive`, `verified`, `coupleVerified` and
  `fresh` badges.
- **Scraping guard.** Every page still spends `GRID_QUERY` (720 per user per hour). A page whose range
  reaches into the locked window also spends `GRID_LOCKED_PAGE` (180 per user per hour since G3-D,
  was 60) before any ranking work; over it the page is `429 RATE_LIMITED` and the client's tail row
  offers Retry. With the window endless every Free page after the first spends it, and a refresh or
  filter change starts again; a page of 60 is 20 rows (3–4 phone screens), and a brisk fling is
  about a page every 7 s, so 60 ran out within ~7 minutes of ordinary browsing. 180 covers ~20
  minutes of non-stop fast scrolling (10,800 thumbnail-only, identity-free cards an hour for Free),
  stays well under `GRID_QUERY`, and still caps scripted re-ranking. On a wide pane (about 23+ tiles
  on screen) the client's prefetch asks for page two at first paint, so every Free load, refresh or
  filter change there spends one locked page; 180 absorbs that.
- Accepted residual (G3-D): with no window end, a Free viewer can see every ranked person's locked
  tile (approved thumbnail, distance bucket, badges, online dot) in one session, where before only
  the first 600 were reachable. Bounded by `GRID_LOCKED_PAGE`, and the people are ones this viewer is
  already allowed to see; the asset-id residual below is unchanged in kind, wider in reach.
- Accepted residual (G3-D): deep locked pages rank past the 128-row shared cache window on every
  page, so an endless Free scroll costs the same ranking work as a Select one. Unmeasured under
  load; part of the open deep-page load run.
- Accepted residual (privacy review, 2026-11-25): the thumbnail URL names the media asset (not the
  member), and the same asset id appears on that member's unlocked surfaces (other Grid queries,
  Swipe, profile detail). Matching it is an exact id match, not a look-alike guess, so a viewer who
  already sees that member unlocked somewhere can tell for certain who a locked card is. This is not
  a privacy breach: a locked card is someone this viewer is already allowed to see (blocks, hides,
  contact blocks and visibility all apply first); the lock is a paywall on depth, not a privacy
  control. A per-viewer proxied or separately stored locked thumbnail would close the id match if the
  paywall ever needs to be harder; not built.
- Accepted residual: the tier depth is counted per cursor (per query), not per viewer per day. A
  free viewer can narrow the basic free filters (age, gender, orientation, verified, online) so a
  given person falls inside the first 60 and shows unlocked. That predates Section 3; locked tiles
  (photo, distance, badges, online) now show whom to narrow for. The paywall is therefore soft, like
  Grindr's: it sells convenience and depth, not secrecy. A per-viewer daily seen-count would harden
  it; not built.
- Locked photos are dimmed (about 22%), not blurred, on purpose (Grindr-style cascade: the faces are
  the upsell), and are never prefetched or cached in the cold-start snapshot on the device.

### Location privacy (load-bearing)

An ordinary account can report any location and read every field, so every Grid observable —
displayed distance, order, radius membership, cursor — is a function of (viewer cell, target
cell) only:

- **Cell:** the effective location (active travel point, else home GPS) snapped to a 0.01-degree
  grid (~1.1 km N-S) by `pynapli_location_cell` (V94; pinned in V116 to the explicit
  `round(x / 0.01) * 0.01` formula, round to nearest, ties to even, so a PostGIS upgrade cannot move
  it). Ranking starts from the viewer's cell centre; the shared rank window is keyed by that cell,
  so viewers sharing a window share an origin.
- **Stored point:** since V116 `user_locations.geom` holds only the cell centre. Clients snap the fix
  with `com.pynapli.shared.location.LocationCell` (the Kotlin twin, checked against the SQL by
  `LocationCellStorageIntegrationTest`) and send no accuracy. `JdbcLocationRepository` snaps again in
  SQL, stores `accuracy_meters = NULL` and sets `geohash` to the cell label. Nothing observable
  changed: every reader already went through the cell helpers, and snapping is idempotent. The 1.6 km
  pre-filter padding was sized for raw points and is now more than enough; it is left as is.
  Travel points and planned trips (G3-F: a pin may be dropped anywhere, likely the hotel) keep two
  points (V133). `travel_locations.geom` and `travel_trips.latitude/longitude` are what OTHER people
  are matched, measured and ordered against (Grid membership, distance bucket, order, Visiting soon,
  the reach rule): the labelled directory city's cell, or a coarse 0.05-degree cell when no city is
  within ~50 km. `own_geom` / `own_latitude,own_longitude` hold the pin's ~1 km cell and are read only
  for the traveller's own centre (`COALESCE(tl.own_geom, tl.geom)` in `viewerCenterGeomSql` and the
  other viewer-centre CTEs) and the echo back to them. Labels come from the directory, never from what
  the client searched for. Without a directory (dev and unit tests) both points are the pin's cell.
- **Displayed distance:** cell to cell, then bucketed: under 2 km reads "1 km", whole km to 10 km,
  5 km steps to 50 km, 10 km steps beyond. Deterministic (no per-request noise to average out).
- **Order:** rank tier first (boosted, everyone else, demoted; see "Ranking"), then a whole-km bucket
  of the cell-to-cell distance, then a stable pseudo-random tiebreak seeded by the viewer cell (V95).
  The tier depends only on the candidate, never on where anyone is. Someone who hides distance gets an order
  bucket that does not depend on where they are (uniform over the first min(radius, 25 km)).
- **Radius:** snapped up to 2, 5, 10, 25, 50, 100, 250 or 500 km (`DiscoveryRadiusSteps`; 250 and
  500 km since G3-G, for rural members); membership is cell-to-cell on the effective location (a
  traveller matches only where they travel, never by home). The GiST pre-filter pads the radius by
  1.6 km of cell slack. Above 100 km the pre-filter is everyone within 100 km (exactly the 100 km
  pre-filter, so a wide step is always a superset of the 100 km step) plus the 5,000 nearest homes and
  the 5,000 nearest Travel points out to the radius (`CoarseLocation.nearbyIdsSql`, GiST nearest-first
  scans): in a sparse area that is everyone, in a metro it bounds the rank to a dense 100 km rank plus
  at most 10,000 ids. So in a metro, a picked 250 or 500 km radius shows the nearest few thousand
  beyond 100 km, not everyone in the circle (like Grindr: a head count, not a distance). The cut leaks nothing
  finer than the Grid: `user_locations` holds only cells (V116) and a Travel point is the public point
  the Grid ranks from, so "among the nearest 5,000" is a function of the cell order the cards already show.
- **Displayed distance beyond 100 km (G3-G, V135):** 25 km buckets up to 250 km, then 50 km buckets
  (`pynapli_public_distance_m`, mirrored by `DistanceRounding`); under 100 km nothing changed.
- **Public cell, ~5 minutes behind (V134, founder decision 2026-11-29):** others see a member's new
  cell only after about 5 minutes in it, so a member watched while moving does not leave a trail of
  cells, one per update. `user_locations.geom` is the PUBLIC cell, the one every reader that looks
  at a person *as seen by someone else* uses: Grid membership, distance bucket and order on the
  target side, profile distance, favorites distance, the Tonight feed (owner distance and zone),
  Activity row distances (actor side), Swipe deck membership and action eligibility of the target,
  rewound cards, and the reach rule's target side. Its GiST index is unchanged. `own_geom` is the
  member's latest reported cell and is used only where the member is the viewer: their own Grid,
  Swipe, Visiting soon and Tonight centres, the distances they see, the reach rule's actor side and
  the impossible-travel signal, so their own Grid follows them at once. `public_pending_since`
  marks a pending cell; it becomes public 5 minutes after it was first reported: on the member's
  next report in that cell (two reports 5+ minutes apart), or by `PublicLocationPromotionWorker`'s
  minute sweep for a member who stopped sending (partial index on the pending column). A
  first-ever location is public at once, so new members appear immediately; moving back to the
  public cell clears the pending one. The trigger `user_locations_store_public_cell` (after V116's
  snap) applies this for every writer; a writer that sets only `geom` (seeds, scripts, tests, an
  older build mid-deploy) places both cells at once. Both columns hold cells only, accuracy NULL.
  Travel and browse centres are unaffected (picked places). Proof:
  `PublicLocationCellDelayIntegrationTest`.
- **Known residual (hide distance):** someone who hides distance shows no distance and gets a
  location-independent order bucket, but radius membership is still judged on their real (public)
  cell, so a viewer stepping the radius chips can still learn roughly how far they are (to the
  radius steps). **Closed by SEC-5 (2026-12-11):** radius membership of someone who hides distance
  is judged from their 0.05° block (`pynapli_membership_distance_m`, V187) in every people surface (Grid,
  Swipe deck/pool/eligibility/rewind, Tonight feed, home sparse radius, destination reach), with the
  GiST pre-filters padded 4 km so they stay a superset. Order buckets of members who show distance are
  their distance label's bucket (no finer), and the precut cut snaps to a label edge. Residual: the
  ~5 km block itself is learnable, and a hidden member whose block centre sits past the 2 km step drops
  out of it. Proof: `GridLocationPrivacyTest` (the bracket attack from a 7x7 lattice).

- **Browse a city (G3-C):** a browse token replaces only the browsing viewer's centre with a
  cell (SWIPE_IMPLEMENTATION_SPEC "Browse a city"); every rule above holds from that cell, nobody
  else's query reads it, and Visiting soon ignores it (trips into the viewer's own area).
- **Arbitrary pins (G3-F, founder decision 2026-11-29):** browse, Travel mode and planned trips accept
  a point anywhere, not only a directory place. The server snaps it to its cell before anything else
  (labels, region policy, storage, the echo back), so no exact pin is kept or returned; the region
  policy reads the cell's country from the directory and refuses an unknown country while any rule
  is set. The ~1 km cell is the floor of what browsing reveals, not a guarantee: a browse centre is
  never finer than the cell everyone is already read at, so no answer is finer than cell to cell; the
  12-a-day cap only limits how many centres one account samples. The Select reach rule answers only what the Grid's radius step already answers (100 km, or the actor's home sparse radius, G3-G): it
  judges only the target's effective location (Travel point, else home), never a traveller's home,
  which the Grid never reveals either; only for people the Grid would show (constant for hidden,
  incognito or quarantined people); and far attempts are capped at 30 an hour, past which every target
  beyond reach answers RATE_LIMITED instead of SELECT_REQUIRED (S2-2: a target within reach, or tied,
  is still allowed, so the cap is defence in depth, not the privacy boundary). Only ties the actor can
  see count (a thread in their inbox, a match, a profile link, an announced trip), never a view, Spark
  or like they received, so the answer is never an oracle for the paid Viewed Me / Likes You; a far
  Swipe like is allowed past it only when it matches on the spot (SWIPE_IMPLEMENTATION_SPEC "Privacy
  rule").

Proof: `GridLocationPrivacyTest`, `GridDistancePrivacyTest`, `GridRankCacheCrossViewerTest`,
`GridBrowseDestinationIntegrationTest`, `DestinationReachIntegrationTest`.

Favorites follow the same rules without a radius: the displayed distance is the public bucket of the
cell-to-cell distance (as on profile detail), the order key is that public bucket (never finer than the
card reads), and someone who hides distance gets a bucket that does not depend on where they are
(`FavoriteServiceIntegrationTest`).

## Ranking

**What ships (plan G3, 2026-11-24): distance-first, like Grindr.** Grindr does not sort by online, so
neither do we; Online is a one-tap filter. The keyset order is:

1. **Rank tier** (`boost_bucket`, the first keyset column; the name is kept so older cursors and cached
   windows still decode): `0` boosted (an active boost outranks everything, demotion included), `1`
   everyone else, `2` demoted. Demoted (`GridActivitySql.demoted`) means no activity for 30 days (last
   activity is the later of `user_last_active` and account creation) or no approved, ready, visible
   public photo. A thin member base should show real, active, pictured people first; demoted people are
   never removed, they come after everyone else.
2. Whole-km distance bucket (or a location-independent bucket for people who hide distance).
3. Stable tiebreak seeded by the viewer cell, then user id.

The tier is a function of the candidate only, so the shared, cross-viewer rank window stays shareable and
its cache key is unchanged. `GridRankOrderPinTest` pins it (re-pinned deliberately for G3).

Not copied from Grindr: removing offline people after an hour or two (it would empty a sparse grid) and a
map view (precise-looking pins work against location privacy).

### Dense pre-cut (2026-12-01; measured 1,442 ms -> 115-174 ms cold first page, before the review fixes)

**Why.** EXPLAIN on 63,000 synthetic members: a viewer at the centre of a 60,000-member metro waited
1.4 s for a cold first page (budget 800 ms p95). Every member in the radius went through the full rank
join (users, profiles, settings, tier sets, filters; about 22 µs each) before the sort and the 128-row
LIMIT, so cost was linear in members within the radius. The load seed packs its members 0.00008° apart
(`scripts/grid-api-load-test.ps1`), so nearly all of them share order bucket 0. A cut by distance
alone would still rank them all; the cut has to reach into the tiebreak.

**What.** `queryGridRank` (`JdbcGridRankSql.rankWithPrecut`) first ranks a cut with the unchanged rank
SQL. It keeps that answer only when it provably equals the full rank's rows. One pass:

1. **K**: the km bucket of the n-th nearest stored home (a GiST nearest-first walk of n entries).
2. **Bound B** (`selectPrecut`, one statement, no rank joins): the n-th smallest order key
   (bucket, tiebreak) among homes and active Travel points within K km plus the 1.6 km cell slack.
   It is never above (K km, 0), and on a deep page it is counted from the cursor's key.
3. **Cut set C**:
   - every scanned member with key below B;
   - every boosted member in the radius (tier 0, from `boost_activations`);
   - every member who hides distance, is in the radius, and has a key below B
     (`selectHiddenDistanceKeys`). A hidden member 20 km out can sit in bucket 0, so a nearest-first
     cut alone would drop them.

   Boosted and hidden members are kept only if the full pre-filter would hold them: the padded
   radius, or on 250 and 500 km steps the uncapped 100 km set or the 5,000-nearest pools. So the cut
   never adds anyone the full rank would not consider. A member found both by the scan and as hidden
   is passed once (the rank's `nearby_ids` is not deduplicated).
4. The rank SQL runs over C, passed in as an id array.

**Snapshot isolation.** The cut is exact only if every statement of the request reads one snapshot.
Under READ COMMITTED, a viewer moving or a member boosting between the cut and its rank could leave
holes in the page. `withPinnedJoinOrder` runs the whole rank (K, cut, hidden set, cut ranks, probe, full
rank) in one `REPEATABLE READ, READ ONLY` transaction. A read-only REPEATABLE READ transaction never
raises serialization failures. The pre-cut runs only when the rank owns that transaction. Inside a
caller's transaction the full rank runs: one statement, always complete.

**Hidden-distance set.** Read once per request, keyed with each member's real key. Each pass keeps the
members below its own B. Two exact sources, global while small, otherwise local:
- **Global:** while at most 2,000 Grid-visible members hide distance anywhere
  (`PRECUT_GLOBAL_DRIVER_CAP`, a capped count on the V142 partial index), it reads them all and
  tests membership per member. The two md5s are computed only for members in the pre-filter.
- **Location:** above that, it reads the pre-filter's own GiST lookups (`CoarseLocation.nearbyIdsSql`,
  verbatim) joined to `discovery_settings`. Cost is then local to the radius, whatever the database
  holds. The cap is a fixed size, not a comparison with the radius: in one dense metro with more than
  2,000 hidden members, this walk can read more rows than the global set would.

Membership must be exactly the pre-filter, never a superset. On a wide step, a member inside the
circle but outside the pools would pass the rank's own radius test. The profiler counts
`grid.rank.precutHidden` (the set's size) and `grid.rank.precutHiddenGlobal` or
`grid.rank.precutHiddenLocal` (which source was read).

**Invariants.**
- Every key (tier, bucket, tiebreak, id) depends only on the candidate, the viewer cell, the radius step
  and the seed, never on who else is ranked. So a member in C gets exactly the key the full rank gives
  them.
- A member who shows distance and has a key below B has a bucket under K, so the scan finds them and
  keys them exactly. A scanned member who hides distance or travels may get a wrong scan key; that only
  ever adds them to C.
- So anyone outside C is not boosted and has a key of at least B. A returned row is exact when every
  outsider sorts after it: tier below m, or tier m with a key below B. m is 1, or 2 when the cursor is
  already in tier 2.
- A pass is accepted only when it fills the requested rows and its last row is exact. The test is
  monotone along the order. A short pass is never accepted, because a short window means "this is
  everyone" to the rank cache.

**Tier-1 probe** (`hasTierOneCandidateOutsideCut`). A tail that reaches tier 2 is exact only if nobody
outside C can be tier 1. Tier 1 is exactly "not boosted and not demoted". Every boost in the radius is
already in C. So the probe asks: is there a member outside C whose `GridActivitySql.demoted` is not
true, among the active, not-deleted members in the radius? That is the rank's own tier rule, with its
30-day dormancy and approved-public-photo tests and NULLs handled the same way.
- It ignores the rest of eligibility and the filters, and its candidates may be a superset of the
  pre-filter (the padded radius). So a "yes" may be false; that costs only speed. A "no" is exact.
- Without the dormancy test, every pictured but dormant member in a real database would have answered
  "yes" and sent tier-2 tails to the full rank.
- Two exact drivers, global while small, otherwise local:
  - **Album-driven:** used while at most 2,000 visible profile albums exist anywhere (capped count).
    This keeps the photo-less load seed instant.
  - **Location-driven:** otherwise. It walks homes and active Travel points in the padded radius (on a
    wide step, the 100 km set plus the pools). The branches are `UNION ALL`, streaming, with the cut
    anti-joined as a hashed set. A "yes" stops at its first hit, and a "no" costs the members in the
    radius, never the whole database.
- The profiler counts `grid.rank.precutProbeGlobal` and `grid.rank.precutProbeLocal`.

**Growth and early stop.**
- n starts at 4 × limit: 512 for the 128-row window. It scales with the count's and the online
  over-fetch's larger limits.
- A failed pass multiplies n by 4, for at most 3 passes. It stops early when there are fewer than n
  homes, or when K would reach the radius (100 km on a wide step, so the G3-G pools stay untouched).
- A pass that fills less than a quarter of the window (`PRECUT_FAR_SHORT_DIVISOR`) would fall short
  again at ×4. It jumps straight to the largest cut (16 × the first) instead. In a sparse area or
  under a very selective filter, that cut's K usually sends the request to the full rank at once.
- After that the full rank runs unchanged. So the answer is always the full rank's: same order,
  filters, exclusions (self, blocks both ways, incognito, risk tier), cell-to-cell distances and privacy
  rules.

**Knobs.**
- The rank window (128), the cache key and contents, cursors and `rankToken` are unchanged.
- Deep locked pages (G3-D) and the count go through the same function, each cut sized to its own limit
  and cursor.
- `GridPrecutSeam` is a test-only seam. It forces either source of the hidden set and the probe, and
  runs a hook between choosing a cut and ranking it. Production always uses the default.

**Still linear (cheap per member, no joins).**
- The scan computes a cell distance and one md5 for every home and Travel point within K km plus
  1.6 km. For the packed load seed that is everyone in the cell, about 1–3 µs each against about 22 µs
  for a rank row.
- The hidden-distance set: global hidden members (at most 2,000), or the pre-filter's GiST lookups
  around the viewer. Once per request.
- The probe runs only on a tier-2 tail. A location-driven "no" walks the members in the radius.
- A deep page's cut also holds everyone before its cursor, out to the cursor's bucket. So G3-D scroll
  cost still grows with depth. A late tier-1 cursor whose bucket is past the radius (a tier-1 member
  hiding distance sits up to 24 km out) always runs the full rank.
- A selective filter can fail up to three passes, each ranking 4× the last cut, then run the full rank.
  Its worst case is about 1.3× today's cost plus the passes, against about 2.2× for doubling a km cut.

**Residuals.**
- On wide steps, a boosted or hidden member exactly at the 5,000th-nearest tie of a wide pool may be
  judged differently by the cut and the full rank. Two executions of the full rank can already
  disagree there.
- The 2,000-row driver cap is a guess, not measured. Both sources are exact, so a wrong cap only
  costs speed.
- The location-driven probe and hidden set have not been profiled on the 63,000-member seed. That seed
  is photo-less and shows distance, so it takes the global paths.

**Proof.** `GridRankPrecutEquivalenceTest` compares the cut against the reference (`precut = false`) row
for row. Every risky shape also asserts that the CUT answered (`pass == PRECUT`), under each driver
(default, location forced, global forced):
- first page, window and per viewer; asserts the cut answered and ranked under 1,000 of 3,000 people;
- deep tier-1 cursors leaving more than a page;
- a tier-2 cursor (no probe needed);
- cursors exactly at the tier 0→1 and 1→2 boundaries (the latter certified by the probe);
- a gender filter in a women-heavy cluster;
- a 250 km step over 5,500 ring homes, so the pools really cut, with boosted and hidden-distance
  members ~105 km out (in the pool) and ~230 km out (beyond it, though inside the circle);
- an all-demoted cluster, at 25 and 250 km, certified by the probe;
- pictured but dormant members outside the cut: the probe says no and the cut is accepted;
- a pictured, active member just outside the cut on a tier-2 tail: a bigger cut or the full rank
  answers, still exact;
- travellers (home and travel point both scanned; invisible while travelling; hiding distance), a
  travelling viewer and a browse-centre viewer;
- the load seed's one-cell shape, cut by tiebreak;
- a viewer move plus a boost of an in-cut member, committed from another connection between the cut
  and its rank: the page equals the full rank of the snapshot at transaction start.

Selective filters on the mixed cluster, a count-sized window and a short tail are compared for
equality only; they may fall back to the full rank.

Hides and contact blocks are not in the rank SQL (applied after it in `GridService`), so the test does
not seed them.

The rest of this section is the longer-term ranking intent, not shipped behaviour.

Base ranking:

```text
eligible profiles
-> privacy/block/safety filters
-> location radius
-> active filter rules
-> subscription visibility rules
-> rank by distance + recency + trust + engagement
-> stable sort buckets
```

Suggested rank inputs:

- Distance
- Online/recent activity
- Boost
- Verification
- Profile completeness
- Response rate
- Low report/block rate
- Mutual intent match
- Linked partner clarity
- Event overlap
- Freshness

Avoid rewarding spam:

- High message volume alone should not boost rank.
- Low reply rate and high report/block rate should suppress rank.
- Repeated private album spam should suppress rank.

### Stable Sort Buckets

Do not reorder constantly on tiny changes.

Use coarse buckets:

- distance bucket
- recency bucket
- boost bucket
- trust bucket

Within buckets, use deterministic tie-breakers.

This keeps the grid feeling alive without feeling chaotic.

## Presence States

What ships (plan G2/G4/G11, 2026-11-24):

- **Who can be followed (SEC-5, 2026-12-11):** a Grid presence watch (`/v1/presence/stream`) answers
  live state, snapshot and transitions, only for members within the viewer's own Grid reach (the
  largest radius step from their own centre, hidden distance judged from the block) or tied to them
  (inbox thread, match, profile link, announced trip) or one of their favorites: `JdbcGridPresenceWatchScope`.
  Review decision (2026-12-11): outside that scope presence is UNKNOWN, not offline. The socket answers
  such an id (and any id not showable to the viewer) with one identical `known: false` frame, which the
  client ignores, keeping the dot its HTTP page showed; profile detail, Favorites and Activity rows show
  no dot and no last-active line for it. Browse-a-city pages keep their HTTP online flag and the
  `onlineOnly` filter (Grindr Explore parity, already budgeted by the browse limits). A new favorite
  needs a target within reach or already tied (Grindr: you star people you saw), else the same not-found
  answer as a missing account; existing stars are kept. Watch changes coalesce to one resolve a second
  per socket and spend `PRESENCE_SUBSCRIBE` (2,400/hour); a change refused for budget is retried every
  60 s until applied.
- **Precut at the radius edge (SEC-5 review):** the cut may scan the whole radius (at most 100 km on a
  wide step), so the 2 km step and cuts snapped onto the radius edge are answered by the cut in dense
  areas. Radius membership reuses the computed cell distance (one spheroid distance per candidate; the
  block distance only for hidden-distance members). The 4 km pre-filter pad applies to everyone (the
  location indexes don't know who hides distance): ~2.8x the candidate area at 2 km, ~1.9x at 5 km.

- **Online** (green dot): a Redis key `presence:user:{id}` with a **15-minute** TTL
  (`RedisPresenceRepository.ONLINE_TTL_SECONDS = 900`), refreshed only by real use: an authenticated
  HTTP request (`AuthService.authenticate`'s `onAuthenticated` hook), a realtime socket **opening**, and
  `POST /v1/presence/heartbeat`, which a foregrounded app calls about every 60 s so an idle screen keeps
  its dot. Not activity (`authenticateWithoutActivity` / `authenticatedUserWithoutActivity`): a socket's
  60 s re-auth tick (a forgotten socket can't keep someone online), the rate-limit plugin's token lookup,
  push-device registration (also sent from the background) and unregistration (the first step of
  logout), listing and signing out sessions, password change, data export and account deletion. Logout
  and account deletion delete the key at once (`PresenceService.endPresence`) and leave a 2-minute
  `presence:ended:{id}` tombstone holding the end time. A refresh carries the time its activity was
  claimed on the request; if presence ended at or after that time it writes nothing and announces
  nothing (checked before the write and again after it, deleting the key if a logout landed in between),
  so a refresh still queued at logout can't bring the dot back. Signing in again counts at once. Writes are
  claimed per user at most once a minute per instance (`PresenceService.claimRefresh`) and run off the
  request path (bounded launcher), so a request never waits on Redis for presence. One refresh is one
  `SET … EX 900 GET` and, at most once a minute, one `user_last_active` upsert.
- **Who is broadcast:** the presence stream accepts any subscribed id (at most 200 per socket, extras
  dropped), so the gate is on the sending side: a transition goes out only for someone the Grid itself
  could show (`JdbcPresenceVisibility`: active, not deleted, profile visible, Grid-visible, not incognito,
  not hidden while travelling, not quarantined), checked per transition and failing closed. Blocks and
  contact blocks are then applied per viewer by the stream route.
- **Snapshot on subscribe (2026-12-01):** each subscription frame is answered with the current state of
  the ids it adds (`PresenceSnapshotService`, `PresenceStreamRoutes`), as ordinary delta frames, so a
  card whose owner came online or went offline before it entered the window is right as soon as it
  does. "Adds" means not yet answered on this socket since the id last entered (an id that left and
  came back is answered again; a superseded subscription loses nothing). One batched read per
  snapshot: the viewer's blocks and contact blocks, `JdbcPresenceVisibility.broadcastableAmong` (the
  same rule as the transitions, one query), then one Redis read. An id is "online" only if every gate
  passes and Redis says so; every other asked-for id gets the same "offline" frame, so the answer
  never separates someone who blocked the viewer, hides from them or went incognito from someone simply
  offline. `lastActiveAt` is the answer minute, never anyone's activity. Bounded per socket: one
  snapshot worker, conflated (frames that arrive while one runs collapse into one pass over the latest
  set), at most one snapshot a second (`PRESENCE_SNAPSHOT_MIN_INTERVAL_MILLIS`), at most 200 ids; on
  top of the client's 300 ms settle. A reconnect resubscribes, so every watched card is refreshed then
  too. A failure answers nothing (the card keeps what the page said). Known race: a transition sent
  between the snapshot's read and its frames can be overwritten by the older answer until the next
  transition (milliseconds wide). A failed snapshot leaves its ids unanswered, so the next frame
  retries them. Re-reading is harmless for timing: the online key's lapse is jittered AT ITS SOURCE
  (`RedisPresenceRepository`: every refresh sets a 900 s + random 0-60 s lifetime), so no reader (the
  snapshot, a Grid page, a profile) can time someone going offline to the second (privacy review
  2026-12-01; a per-viewer re-answer cooldown was tried and dropped: the Grid page exposes the same raw
  state). Accepted risk: like the transitions stream, the snapshot answers any id the client names,
  not only ids it was served (a scraped id can be asked "online now?", with the same gates); limiting
  subscriptions to served ids is a later hardening. Tests: `PresenceSnapshotTest`,
  `PresenceVisibilityIntegrationTest`, `GridLivenessTest`.
- **Came online / went offline:** a refresh whose `SET … GET` finds no previous key emits "came online"
  in real time (a product choice). `PresenceOfflineScanner` finds lapsed keys every 30 s and sends each
  "went offline" after its own random 0–60 s delay, dropped if the person is back by then. What the delay
  protects: a subscriber can't read off, to the second, when the key lapsed and so when the app was last
  used (last use + 15 minutes). What it doesn't: "came online" is exact, so a watcher still learns when
  someone opens the app; last use is still known to within roughly 15–17 minutes; and a determined
  watcher who polls profiles, the Grid page or the subscribe snapshot learns the same coarse facts, never
  the lapse to the second (the key's own lifetime is jittered 0-60 s). The `lastActiveAt` field is the emission time
  cut to the minute, so it says nothing the arrival time doesn't.
- **Last activity** (`GridActivitySql.lastActiveAt`): the later of `user_last_active` (V106, backfilled
  from sessions in V127) and account creation. Server-side only, never returned. The one definition:
  the card's `activeAgo`, Active today, Fresh, and the profile's `lastActive` all read it.
- **Card activity key** (`GridCardDto.activeAgo`, `GridActiveAgo`): `online`, `15m`, `1h`, `3h`, `today`,
  `week`, or null (older than 7 days, never seen, or incognito). Each key covers the window up to its bound
  after the previous one. Because the dot already holds 15 minutes, `15m` shows only when presence and
  last activity disagree (a Redis flush); the usual first offline key is `1h`. A hidden member keeps
  today's online-dot rules but gets no key.
- **Fresh** (`GridCardDto.fresh`, the `freshOnly` chip): the account is under 72 hours old or added an
  approved public photo in the last 24 hours (album `added_at`; there is no approval timestamp), and was
  active in the last 24 hours. Looser than Grindr's 1 hour because we are sparser. Replaces "Recently
  joined"; `recentlyJoinedOnly` from older clients and saved filters is read as `freshOnly`.
- **Dormant:** no activity for 30 days: demoted in the rank (see "Ranking"), never hidden.
- Profile detail keeps its own coarser `lastActive` buckets (`LastActiveBucket`: online, 15 min, today,
  this week), bucketed from the same instant as the card (privacy review F4, closed 2026-12-01):
  `JdbcLastActiveRepository.lookup` reads `GridActivitySql.lastActiveAt`, no longer session
  `last_seen_at`, so a card and its profile never disagree (each card key falls inside one profile
  bucket: `1h`, `3h` and `today` are "Active today"). Incognito shows nothing on either
  (`LastActiveCardProfileAgreementIntegrationTest`, `LastActiveIntegrationTest`).

## Location Strategy

Location should be useful but battery-conscious and privacy-aware.

### Location Rules

- Use last known location for instant first render.
- Request fresh location after initial render.
- Use while-in-use location by default.
- No continuous exact GPS streaming. The one continuous source is the foreground watch (below):
  balanced power / hundred-metre accuracy, a 200 m minimum distance, only while the app is in front,
  and only the cell is ever sent.
- Snap to coarse cells and coarse buckets, never per-request noise (see Location privacy).
- Respect hide-distance settings, including in ordering.
- Stop active location updates when app backgrounds.
- Use movement thresholds before sending location updates to backend.

### Movement Thresholds

Recommended behavior:

- Less than 100-250m movement: no grid reorder; optionally update visible distance text.
- 250m-1km movement: refresh ranking quietly, preferably offscreen first.
- City/neighborhood change: fetch new grid.
- Filter change: fetch filtered IDs, diff, animate.

Current implementation:

- The mobile client keeps the exact last-submitted device coordinate locally.
- Movement under 250m is not submitted to the backend and does not refresh the grid.
- Movement from 250m to 1km submits location and refreshes the existing grid quietly: the grid state holder keeps the existing cards visible, never flips `isRefreshing` while cards exist, and a failed quiet refresh leaves the visible cards and prior `errorMessage`/`errorCode` untouched. The new feed is swapped in atomically when it arrives.
- Movement of 1km or more submits location and requests a normal grid refresh (clears `errorMessage`, sets `isRefreshing`, and surfaces failures).
- Android uses last-known location first, then a cancellable one-shot `LocationManagerCompat.getCurrentLocation` request only when needed: each enabled provider in turn (network, then GPS, then fused on API 31+), 15 s each, on every API level (LOC-1: below API 30 it used to fail at once, and on 30+ only the network provider was tried). The last-known fix also reads the passive provider; passive is never asked for a fresh fix. "Services off" is `LocationManagerCompat.isLocationEnabled`, not the provider list: location on with no usable provider is "no fix" (Try again), never a Settings switch that is already on. `MainActivity.onStop` cancels any pending one-shot location request so the Grid does not keep GPS work alive after the app backgrounds; a member's ask cut short that way is marked unanswered and retried on return. Signing out (or another account signing in) cancels it too.
- One account guard for every shell's fix (LOC-1 fix round 1): `LocationStateHolder.beginFix()` ties a fix to the account signed in when it starts (none signed in: no fix), and `submitAndRefresh` / `markUnavailable` / `markPermissionDenied` / `markServicesOff` given that ticket drop the answer if the member signed out or another account signed in meanwhile. A fix is never sent for the wrong account or while signed out, and a late failure never arms the next account's retry. Android, iOS, web and desktop all go through it.
- Location is required at sign-up (LOC-1, founder 2026-12-08: no Skip; ONBOARDING_AUTH_SPEC, Permissions). The OS asks once; afterwards location refreshes silently whenever the permission is granted.
- Denied location keeps the Grid in a recovery state (`LocationRequiredPrompt`, shared with Swipe): no Grid cards are shown, the `Use current location` action remains available, and the app displays `Location permission is required to load nearby profiles.` after Android permission denial. When asking again cannot help (permission blocked for good, location services off, a browser that remembers the refusal) it offers "Open Settings" on Android and iOS or directions to the site setting on the web. LOC-1: the card is only the fallback for when the permission is not granted or the fix failed; with the permission granted the shell heals the account silently (below). The skip-cost line is gone with Skip.
- Swipe parity (LOC-1): a deck refused with `LOCATION_REQUIRED` (`SwipeUiState.needsLocation`: that code and no cards) shows the same prompt and button instead of "Couldn't load your deck", and the deck is dealt again once per location sent (the member's share, a heal, a retry), whether the send lands before or after the deck's own answer: a deal still on the wire is superseded (the Swipe holder drops an older deal's answer). The prompt's button always does something: when this account already sent a location this session, a tap also deals again at once.
- Silent heal (LOC-1): when the last live Grid or Swipe answer was `LOCATION_REQUIRED` (Swipe's refusal sets `GridStateHolder.markServerLocationMissing`) (no `user_locations` row: a first fix that failed, a sign-up resumed past the Location step, an account from before location was required), the member is signed in and out of the sign-up stepper, and the OS or browser permission is already granted (`silentLocationHealAllowed`; live as `silentLocationHealWanted`), the shell takes one fix and calls `submitAndRefresh` with no dialog (the card shows its progress). Android runs it as soon as that answer arrives and on `onStart`; iOS through `IosAppGraph.onSilentLocationFixWanted` while authorized (the Swift hook takes a fix only when already authorized and never requests authorization; not yet wired: there is no Swift shell, see IOS_BRINGUP_PLAN step 4); the web after the Permissions API reports `granted`. Never while a fix is already running (`fixRunning`), so a tap, the retry and the heal on one answer send once. A failed heal is not looped: the next try is the retry on return or the member's tap. This retires the old skipped-member rule (a member who skipped had no server location, so another account's grant on the same device never sent theirs): there is no Skip any more, so a granted device sends for whoever is signed in, as on Tinder and Grindr.
- Retry on return (LOC-1): an ask that ended without a location (a refusal, services off, no fix, a failed send) is asked again, visibly, when the member comes back with the permission granted (`locationRetryOnReturnAllowed`), in the sign-up stepper too. It clears the stale error and blocked reason. Without the permission nothing happens. iOS retries on the edge to authorized (at `startRealtime` and whenever CoreLocation reports the grant, which can come after `didBecomeActive`), from one decision point shared with the heal, and a grant reported again lifts "blocked for good" so Share shows again (`permissionGrantedAgain`).
- Services-off banner (LOC-1): a member whose server location is known (`serverHasLocation == true`), with the permission granted, who comes back with location switched off (`LocationManagerCompat.isLocationEnabled`) sees a small, dismissible Grid banner, "Location is off. Turn it on to keep your grid nearby.", that opens `ACTION_LOCATION_SOURCE_SETTINGS` (`servicesOffNoticeWanted`, `LocationUiState.servicesOffNotice`; closed, it stays away until sign-out; the photo nudge keeps the top slot when both apply). No Play Services resolution dialog. Android only: a browser has no such switch, and iOS reports it through authorization.
- Resume refresh (2026-11-24, Section 1): on app resume (Android `onStart`, and once at cold start after the session settles) and on a web tab becoming visible (and a signed-in page load), the silent refresh runs iff `silentLocationRefreshAllowed` holds: signed in, not in the sign-up stepper, the OS or browser permission *already* granted, and the server already holding a current location for this account, seen as the last live Grid answer not being `LOCATION_REQUIRED` (`GridStateHolder.serverHasLocation`: null until a live answer and after sign-out, so cached cards never count; no location is echoed to the client). Nothing about it is stored on the device. A cold start waits up to 20 s for that first live answer. An account the server holds no location for is the silent heal's case (above), not this one. Travel needs no exception: a Travel-mode viewer without a current location is answered `LOCATION_REQUIRED` (`GridTravelOnlyViewerTest`), because the viewer lookup reads `user_locations` and only overlays the travel point. Accepted residual: an existing member who signs in on someone else's device where location is already granted gets their location refreshed without a new prompt, as on Grindr. Such a member gets a fresh fix, silently: no progress, no error text, never a prompt (Android checks the permission; the web checks `navigator.permissions` reports `granted` first). Android uses a last-known fix under 2 minutes old, else one cancellable `getCurrentLocation` that `onStop` cancels. `LocationStateHolder.refreshInBackground` applies the thresholds above plus one more rule: a fix still in the last sent 0.01-degree cell is not sent. When it is sent, the grid refreshes quietly (cards swap in place). The movement anchor stays in memory only, so the first fix after a process start is always sent. Coordinates are never logged.
- Sign-out resets `LocationStateHolder` (state, anchor, and any submit still in flight), so the next account on the device sends its own first fix.
- Foreground watch (G3-E, 2026-11-29; "a member on a streetcar down St Clair"): while the app is in front, Grindr keeps the grid current as you move, and so does Pynapli. Each shell runs an OS watch only while the app is in front, the account is eligible and the permission is *already* granted; it never prompts. Eligibility is `foregroundLocationWatchEligible` (the account half of `silentLocationRefreshAllowed`, live: signed in, not in the sign-up stepper, `serverHasLocation == true`), so a sign-in, sign-out or first live Grid answer starts or stops the watch in place.
  - Android: `AndroidForegroundLocationWatch`, `LocationManagerCompat.requestLocationUpdates` on the network provider (GPS only when it is the one left), `QUALITY_BALANCED_POWER_ACCURACY`, an update at most every 30 s and only after 200 m, `LocationListenerCompat` (minSdk 23). Started from `onStart`, a permission grant and eligibility changes; `MainActivity.onStop` stops it, which `scripts/android-location-policy-check.ps1` asserts (continuous updates are allowed only in that file).
  - iOS: CoreLocation stays in Swift (IOS_BRINGUP_PLAN step 4). `IosAppGraph.onLocationWatchWanted` tells Swift when to start or stop one `CLLocationManager` (`distanceFilter` 200 m, `kCLLocationAccuracyHundredMeters`, When-In-Use only, no background updates, no new Info.plist key); Swift forwards fixes to `foregroundLocationFix` and authorization to `locationAuthorizationChanged`. It rides with `startRealtime`/`stopRealtime`.
  - Web: `navigator.geolocation.watchPosition` (`enableHighAccuracy: false`, `maximumAge` 30 s) only after the Permissions API reports `granted` and while the tab is visible; `clearWatch` on a hidden tab, sign-out or a revocation (error code 1, silently).
  - Desktop dev shell: none (fixed coordinate).
  - Every fix goes through `ForegroundLocationFollower` (common): the eligibility check again, then the silent submit (cell only, only when the cell changed and the move passed 250 m), at most one send every 45 s counted from each attempt, failed ones included. Fixes inside the window are conflated and the newest is sent when it ends, so the last cell of a trip is never lost. That is at most 80 sends an hour on a highway, under the server's `LOCATION_UPDATE` 360 an hour. Fixes are never logged.
  - When a send moved the cell, the Grid follows with `GridStateHolder.followMovement`, never `load()`: whatever the distance, no spinner and no full reload. In Travel mode the Grid is centred on the travel place, so the home cell is still sent silently but the Grid is not refetched. (No city-browse mode exists on this base; when one lands it joins Travel in `movementMovesGrid`.)
  - `followMovement` fetches page one for the current filters, updates the shown tiles in place (distances and presence of everyone still on page one), then holds the new order. If the viewer is settled at the top (first row showing, no scroll or fling, no profile open, Nearby showing; off screen, the remembered scroll is at the top), it swaps in at once: `GridScreen`'s top keeper calls `requestScrollToItem(0, offset)` first, so the viewport stays put and tiles animate into their new slots (`animateItem`) instead of the lazy grid following the old first card. Otherwise the pill reads "Updated for where you are" (`GridUiState.movedOrderReady`, which outranks "New people nearby") and the order applies on tap or once the viewer is back at the top. The same people in the same order (a short hop) needs no pill. A liveness refresh keeps a held movement order; one asked before the move is dropped; a load, filter change, travel change or sign-out drops it.
  - What others see lags on purpose: the server keeps a member's public cell about 5 minutes behind
    their latest one ("Location privacy", V134), while their own Grid uses the latest cell at once.
  - Watched app-wide while in front, not only on Grid and Swipe: the cost is one balanced-power request with a 200 m floor, the throttle caps sends, and the server's cell also serves Swipe, Messages and profile distances. A per-tab start/stop would add churn on every tab switch for little battery gain.

## Client Implementation

`GridStateHolder` exposes `StateFlow` UI state; `GridProfileGrid` renders a `LazyVerticalGrid` with
stable keys (`key = card.id`; a locked card's opaque per-viewer token is unique too), a `contentType`,
and `Modifier.animateItem()` on both card `items` blocks (G3-A, 2026-11-27; it was claimed here before
it was built) so a hide's backfill and a filter answer move tiles instead of snapping. Under the
system's reduced-motion setting (`rememberReducedMotion`) tiles jump straight to their places. Images load through Coil 3 (the only image loader). Compact panes
keep a fixed 3-up grid; wider panes use adaptive columns at the same tile size (see
[WEB_PWA_GAMEPLAN.md](WEB_PWA_GAMEPLAN.md)).

## Grid State Retention

Opening a profile must not destroy the grid.

Persist:

- Current cards
- Active filters
- Pagination cursor
- `LazyGridState`
- First visible item index
- First visible item offset
- Last grid version
- Last location bucket

The profile should open as:

- a modal/bottom sheet, or
- a navigation destination over retained state.

Do not refetch/rebuild the grid when closing a profile unless the user explicitly refreshes or the grid state is expired.

### Profile open (2026-11-24, Section 2, plan G5/G6)

- A profile opened from the Grid (Nearby or Favorites) is one page of a horizontal pager over that
  list, in grid order, starting at the tapped card (`profile/GridProfileBrowser.kt`, rules in
  `ProfilePagerController`). Phones show it full screen (`PynapliBottomSheet(compactFullScreen)`:
  back, the close button and a downward drag close it); Medium+ windows keep the right-hand panel
  with Previous/Next and the Left/Right arrow keys (only while the panel itself has focus, so the
  composer keeps its keys; Esc closes).
- A page paints from its card at once. The full profile (`GET /v1/profiles/{id}`), and with it the
  server's profile view, loads only when a page **settles**; pages passed through mid-swipe fetch
  and record nothing, and the tapped card is not fetched twice. A slower answer for an earlier page
  is dropped (`ProfileDetailStateHolder.open`).
- Settling within 3 cards of the end calls the list's own `loadMore()` (the grid or Favorites state
  holder), once per list size. The grid's scroll position is not moved by paging; closing returns
  to where the viewer was.
- Photos inside a pager page change by tapping the left/right third (pips stay); the middle third
  (or the photo, when there is only one) opens the full-screen photo viewer (DESIGN_SPEC "Profile
  photo viewer"). The horizontal swipe belongs to the pager.
- Block or hide removes the card from the Grid, Favorites and the cold-start cache and the pager
  moves on to the next person (the previous one at the end; it closes when nobody is left).
  Hide with backfill (plan G2-4, Grindr's hide): the cards after the hidden one move up one slot in
  place (no reorder, no refresh, the `LazyGridState` position stays), so the slot fills with the
  next person at once; when that leaves fewer than 24 cards loaded (about two phone screens) and the
  server has more, the next page is asked for at once on the same cursor (a hide on a full first page
  never fetches ahead, so a Free viewer never spends a locked page on it)
  (`GridStateHolder.removeCardById`, `GridFilterBarParityTest`). Hide is silent (the hidden person is
  never told) and one-way (the hidden person still sees the hider; mutual hide is a founder call).
  The unhide list is the Safety Center's "Hidden profiles": newest first, up to 500, each with a
  name, a small avatar (the grid thumbnail of the first approved profile photo with its stable cache
  key; none across a block either way, from someone hiding from the viewer, or for an account that
  is gone) and Unhide (`GET` / `DELETE /v1/hidden-profiles/{userId}`;
  `HiddenProfileUnhideListIntegrationTest`).
  Reporting then swiping on drops the reported person the same way closing does. A card leaving the
  list for any other reason (un-starred in Favorites, a quiet refresh) stays on screen until the
  viewer moves on.
- A profile opened from outside the list (a linked partner's mini) keeps the single-profile sheet.
- Actions (G6): when the profile allows grid messages, a "Say something…" composer is pinned at the
  foot; sending opens or reuses the Grid conversation and posts the message (MESSAGING_SPEC
  "Starting from a profile"), then lands in the thread. When the server returns
  `messagingUnavailableReason = "VERIFY_TO_MESSAGE"`, the profile offers "Verify to message", which
  opens the photo-verification sheet; any other refusal keeps the disabled Message button. Spark is
  one tap. Favourite and hide/block/report stay in the top bar.
- Locked cards (Section 3): `ProfilePagerController.isLocked` is the per-card seam; a locked page
  shows the paywall, never fetches a profile, and the pages end at the first locked card (see "Locked
  cards" below; the server side is "Locked cards past the tier depth").

In common (G3-A, 2026-11-27): the peek lists the tags the viewer also has first, in each lifestyle
row (experience, swap, room, other) and in the logistics and intents row, each half in the profile's
own order, Grindr's "My Tags" in common. The rule is `inCommonTags` in `:shared`
(`com.pynapli.shared.profile`); it only reorders and flags what the server sent, so any lifestyle
gating is untouched. Experience counts when both have the same level; boundaries never count (a limit
is not a shared interest). The viewer's own tags come from the Profile Hub's already-loaded profile
(`me.profile`, saved values, not an unsaved draft), read when a profile opens: no request of its own,
nothing for the own preview, and nothing flagged until the Hub has loaded. A shared pill draws in the
neutral text colour with a small check (never the premium gold) and screen readers hear "In common"
as its state.

### Launch path (2026-11-24, Section 1, plan G1)

- A stored session goes straight to the shell; `GET /v1/me` runs in the background, and only a
  terminal auth answer signs out (ONBOARDING_AUTH_SPEC, Returning members). The cached grid
  therefore paints without waiting on the network.
- While the cold-start snapshot is read, the grid shows the tile skeleton (the same phase as a first
  network load), and cached cards crossfade in over it.
- The first page joins a load already in flight: when the Location step's `submitAndRefresh` (or a
  resume location refresh) has a request on the wire for the current filters, `GridScreen`'s
  `primeFromCacheThenLoad` waits for it instead of starting a second request that would supersede
  it. Only that compose-time path joins. A filter change, pull-to-refresh or location move always
  calls `load()`, which bumps the generation and drops the older answer. A joined load that is
  cancelled before it answers makes the grid load for itself.

### Liveness (2026-11-24, Section 2, plan G7)

- Cards never move under the finger. While the Grid is on screen, Nearby is showing and the app is
  in front, `GridStateHolder.runLiveRefresh` asks for the first page every 60 s
  (`LIVE_REFRESH_INTERVAL`) through `refreshLive`: cards already shown update in place (online dot,
  `activeAgo`, New marker, photo); a shown card from page one that the fresh page no longer holds
  stays in its slot with presence unknown (no stale green dot for someone who went hidden), while
  cards from later pages are left as they were (only page one is fetched),
  and people not on screen are held back behind a "New people nearby" pill (`GridNewNearbyPill`;
  no number, `GridUiState.newNearbyReady`).
  Tapping the pill, pull-to-refresh or the wide-window Refresh button applies the held-back order and
  scrolls to the top. A move to another cell while scrolled down holds the order for the new place
  behind the same pill, reading "Updated for where you are" (G3-E; "Location Strategy").
- `refreshLive` is not a `load()`: it never bumps the feed generation (a page being appended
  survives), never touches filters, spinner or errors, fails silently, and skips while any other
  Grid request is on the wire. A load, filter change, travel change (`invalidate`), block/hide (for
  that person) or sign-out drops the held-back page.
- The loop rides with the realtime jobs (`PynapliCommonGraph.startRealtime`), so Android and iOS
  cancel it in the background; the web shell pauses it on a hidden tab (`setAppVisible`).
- Resume and tab return: presence older than 60 s refreshes in place; an order older than 15 min
  (`RESULTS_EXPIRE_AFTER`) is replaced quietly. Two time marks keep the rules apart (last live answer
  vs. last applied order). App resume refreshes only the Grid on screen; a later tab return covers it.
- Cached cards (cold-start snapshot) paint with presence unknown (no dot, no active caption, no New
  marker) until the first live answer.
- A presence "went offline" delta sets `activeAgo = "15m"` (the server sends it when its online hold
  ends); "came online" sets `"online"`. A subscribe-snapshot frame is applied the same way and changes
  only a card whose dot it contradicts (an offline card keeps its own page bucket).

### Header, tile and web cache (2026-11-24, Section 2, plans G8, G11, G12)

- Header: avatar, the location pill ("Nearby", the browsed city while browsing (G3-C, any plan, with a
  "Browsing <place> · Back to nearby" row; SWIPE_IMPLEMENTATION_SPEC "Browse a city"), or the Travel
  city while Travel mode is on; never a precise place) which opens the same `TravelModeSheet` and
  `TravelLocationStateHolder` Swipe uses
  (Select paywall focus; every travel change reloads the Grid and marks the Swipe deck stale), then
  the Boost control, Refresh (wide windows) and Tonight; no header Filters icon. Below it one chip row for both views: Filters (with its active count),
  Online, Favorites (a view switch, not a filter; it replaced the Nearby/Favorites switch), Fresh,
  Tonight, Verified. Active chips carry a check as well as the accent outline. Singles and Linked
  live in the sheet's Who section; distance lives in the sheet. A filter chip tapped while Favorites
  shows returns to Nearby.
- Header Boost control (G3-B, 2026-11-27, `boost/BoostControl.kt`, `BoostStateHolder`): a gold bolt
  (Boost is premium, so the accent is right) in the header actions, never in the chip row. While a
  Boost runs it becomes a countdown pill, "Boosted · 23:14" on wide windows and "23:14" on phones so
  the location pill keeps its room; the countdown reads the server's `activeBoostEndsAt` and, at zero,
  refetches instead of trusting the local clock. Tapping opens a Boost sheet (`PynapliBottomSheet`):
  the balance and "Use a Boost now" (`POST /v1/boosts`, the server's inventory and one-active rules),
  or with none to spend "Get a Boost", which opens the plans/store sheet on its Boost row
  (`StorePaywallFocus.Boosts`); server refusals show the server's message (`BOOST_INVENTORY_REQUIRED`
  becomes the store offer). The sheet also opens the Boost report (MONETIZATION_SPEC "Boost result
  analytics"), which opens by itself once after a Boost ends. Same composable on phone, tablet,
  desktop and web; the balance refreshes on resume and when the store sheet closes; sign-out clears it.
- Partner marks (G2-3; Swipe, Psync and Tonight 2026-12-01): a partner mini carries the partner's own
  declared age and gender mark, "34 · W" (`partnerMiniCaption`; self-describe and unknown keys get no
  mark; never a couple label), drawn by one composable (`PartnerMarkCaption`) on the Grid tile, the
  Swipe/Psync card badge and the Tonight row (beside the name: the row's 20 dp mini has no room under
  it). The server fills `LinkedPartnerMiniDto.age`/`gender` only with a mini it shows this viewer: on
  Grid, profile, Swipe and Psync inside the same gated partner row (`partnerShownToViewer`: active,
  visible, not incognito, not quarantined, no block or hide, the owner's `partner_visibility`; Psync
  for both partners), stripped with the partner everywhere it is stripped. Tonight's mini only needs a
  session participant, so there the marks need the Grid's rule for a public partner
  (`JdbcTonightFeedRepository.PARTNER_MARKS_SHOWN`: active link, visible, not incognito, not
  quarantined, `partner_visibility = 'public'`); verified-only and matches-only owners show no marks
  on Tonight. There is no separate "hide my age" setting: age is `profiles.display_age`, the same value
  the owner's own card shows (`SwipePartnerMarksIntegrationTest`, `TonightFeedServiceIntegrationTest`,
  `PartnerMarksRenderTest`).
- Tile: online dot, name, verified check, distance bucket, partner mini, Tonight moon, Visiting
  pill, a gold "New" tag when the server marks the card `fresh`, and an "Active 15m ago / 1h / 3h /
  today / this week" caption from `activeAgo` when not online. No photo is a neutral raised surface
  with a silhouette, the same for everyone (no colour by list position).
- Web keeps the cold-start snapshot in `sessionStorage` only (`sessionStorageGridSnapshotStore`):
  a reload paints instantly, closing the tab forgets it, and any `localStorage` copy under the key is
  removed. It is stored with the account's id and painted only for that account
  (`AccountBoundGridSnapshotStore`): a cross-tab account switch, or no session, reads as empty and
  removes it; sign-out clears it.
- Empty: "No one nearby yet" only when there are no cards, no active filter and no error; the server
  widens a sparse first page, the client only renders. On the home Grid that means nobody within
  500 km, so the subtitle points at Explore (the location at the top) rather than a wider radius. When
  the server says it widened (`GridQueryResponseDto.widened`), the context strip says "Showing people up
  to 250 km away" from `widenedRadiusMeters`, in the member's unit (G3-G; "Showing people farther
  away" from an older server).
- Presence heartbeat (plan G2, client): `PresenceHeartbeat` sends `POST /v1/presence/heartbeat`
  once on becoming eligible and about every 60 s while signed in, out of the sign-up stepper and
  visible; launched with the realtime jobs (stopped in the background on Android and iOS, paused on
  a hidden web tab); never retried (`PresenceHeartbeatTest`).

### Locked cards (2026-11-25, Section 3, client)

The server decides which cards are locked (Free: 60 unlocked then locked; Social: 600 unlocked then
locked; the locked scroll has no end since G3-D; Select: never). The client never computes entitlement; it renders what it
is sent and keeps locked cards away from everything that needs a real person.

- Opt-in: the live Grid query (`GridFilters.toGridFeedRequest`) sends `acceptLockedCards = true`.
  Saved presets and the stored filters keep the plain `toGridQueryRequest` payload.
- Contract: a locked `GridCardDto` has `locked = true`, a per-viewer opaque `userId` starting with
  `locked_`, an empty `displayName`, `activeAgo = null`, and only the approved thumbnail, online
  dot, distance bucket and visual badges. `GridQueryResponseDto.lockedFromIndex` (0-based overall
  index) and `unlockTier` (`social` or `select`) describe the boundary. The client treats the flag
  or the `locked_` prefix as locked (`isLockedCard`) and drops name, activity bucket and partner mini
  from a locked card at mapping, so a server slip never reaches a tile, a cache or a screen reader.
- Paging continues through locked pages; locked cards stay in the list in server order. Since G3-D
  the locked pages never end before the people do, on any plan.
- Endless scroll (G3-D): the next page is asked for when the last visible card is within about 1.75
  screens of the end (`shouldPrefetchNextGridPage`, `gridPrefetchLookahead`: visible items × 1.75,
  floor 12 cards, ceiling 48, strictly below the smallest plan page so a wide pane never fetches
  again right after a page lands). `GridStateHolder.loadMore` claims its in-flight flag inside one
  atomic state update, so the trigger, the hide backfill and Retry never send the same cursor twice.
  While more pages exist the list ends in one row of shimmering tiles (`GRID_TAIL_SKELETON_TAG`), in
  flight or not, never a spinner; a failed page swaps it for Retry. Paging only appends (overlaps
  de-duplicated by id): shown tiles keep their slots and objects, so nothing reorders or reloads.
  Proof: `GridEndlessScrollTest`.
- Never for locked cards: the presence subscription (`visibleUserIds`), the cold-start snapshot
  (saved without them, and filtered on read), the "New people nearby" pill, Favorites (dropped at
  mapping; a `locked_` favourite change is ignored), or a profile fetch
  (`ProfileDetailStateHolder.open` refuses a locked card, so block, hide, favourite and message have
  no target). A quiet refresh may still update a locked tile in place when the server reuses its
  token.
- Boundary banner: one full-width row in the Grid just before the first locked card in the list
  (`GridUiState.lockedBannerIndex`). It is anchored on the list, not on `lockedFromIndex`, because a
  block, hide or page de-duplication shifts the list but not the server's index. Copy: "See everyone
  nearby with Social|Select"; its button opens the plans sheet on that plan's row
  (`StorePaywallFocus.Social` / `Select`, from `storePaywallFocusForUnlockTier`). The load-more
  trigger and thumbnail prefetch count cards, not grid items, around it (`cardIndexForGridItem`).
- The "Social unlocks more nearby profiles." row above the Grid is not shown once the list has a
  lock boundary (`GridFeedUi.hasLockBoundary`, or locks already on screen when a later page reports
  the cap). It stays only as the fallback when the server reports the cap without locked cards.
- Tap: a locked tile opens the plans sheet on `unlockTier` (`routeGridTileTap`), never a profile.
- Profile pager: `ProfilePagerController.isLocked = { it.isLockedCard }`. The pages end at the first
  locked card, so swiping past the last visible person shows one "See plans" page (it closes the
  pager and opens the plans) rather than hundreds of identical ones, and settling there loads no
  more pages. A block or hide moves on to an unlocked person (the previous one at the boundary) and
  closes the pager when none is left.
- Plan change: `GridStateHolder.onPlanTierObserved` takes the plan from the Store (reloaded after a
  purchase or restore) and from the Profile Hub (sign-in, resume: a lapse or a partner's benefit
  ending). The first value is a baseline; a change marks the cards expired and resets the scroll
  anchor, and while the Grid is on screen reloads quietly and scrolls to the top
  (`GridEvent.ScrollToTop`). Off screen the next return reloads. The baseline resets on sign-out.

## Filter Application

On filter change:

1. Compute filter hash.
2. Request filtered card IDs/DTOs.
3. Keep old list visible while loading.
4. Apply returned list as one state update.
5. Let stable keys animate changed cards.
6. Preserve scroll where reasonable.

Do not:

- Clear the whole grid first.
- Show a full-screen spinner if old data exists.
- Reset scroll to top unless the user chooses a radically different context or location.

Paid filters and persistence (2026-11-24, Section 2, plan G9):

- The paid set mirrors the server's `DiscoveryFilters.requiresAdvancedEntitlement` exactly: any
  Lifestyle tag, and every Logistics tag except "Public meet first". Choosing one clears only that
  filter (`GridFilters.withoutPaidFilters`), keeps the viewer's other choices, shows the paywall row
  and opens the plans (`GridEvent.OpenPaywall`). The client always asks; a server
  `ENTITLEMENT_REQUIRED` strips the paid filters and re-asks once for the rest (the client's view
  of the plan can lag a purchase, so it never pre-strips). The plans open only for filters the
  viewer just applied, never for a cold-start restore after a plan lapsed or a quiet refresh (those
  still strip and show the row). A refusal superseded by a newer choice or sign-out changes
  nothing. `AGE_VERIFICATION_REQUIRED` takes out only the lifestyle tags. The sheet shows a lock on
  paid chips for Free viewers (the profile hub's plan, `GridFilters.advancedFiltersAllowedFor`;
  display only, unknown shows none).
- Filters persist across cold starts on the device only (`GridFilterStore`): SQLDelight `app_meta`
  on Android and iOS, a file on the dev desktop shell, `localStorage` on web. Stored in the saved
  preset shape (no cursor, no cards, no place), restored before the first query, cleared on sign-out.
  Bound to the signed-in account (`AccountBoundGridFilterStore`, privacy review F9): stored with
  the account's id and restored only for it; a cross-tab account switch, no session or a corrupt or
  unbound blob reads as nothing saved and is deleted. A filter read or write already under way at
  sign-out is dropped (account epoch), and the sign-out clear always lands after it (one lock).
- Fresh (`freshOnly`) replaced "Recently joined"; a preset saved with `recentlyJoinedOnly` restores
  as Fresh.

Filter correctness (2026-11-26, G2-1):

- One filter fragment: every Grid filter predicate lives in `GridFilterSql`, shared by the nearby
  rank and "Visiting soon", so the two never drift.
- Linked / Singles mean exactly "the card shows this viewer a partner mini" / "it shows none"
  (`LinkedPartnerFilterSql`, the couple-verified badge's partner rule plus contact blocks; same
  predicate on the Swipe deck and the linked-only Swipe candidate lookup). The owner's
  partner_visibility, the viewer's hides, contact blocks and blocks either way hide the partner from
  the filter exactly as from the tile, so the filter can't reveal a hidden partner. Proof:
  `LinkedFilterPartnerVisibilityIntegrationTest`, whose oracle is the service's own unfiltered tiles.
  Partnered merged into Linked; free-text `relationship_context` is no longer matched
  (FILTERS_SPEC "Who").
- The distance slider stops only on the server's radius steps and labels the step searched
  (`DiscoveryRadiusSteps`); off-step stored radii snap up like the server (`GridRadiusStepsTest`).
- Visiting soon applies every filter, lists the soonest arrival first (then L-08 bucket, then id),
  pages by keyset and is sealed into the cursor scope (`VisitingSoonDiscoveryTest`).
  Its trip rule (`announcedTripSoonSql`) and the tile's Tonight badge rule (`TonightBadgeSql`) are
  shared with the Swipe card's visiting dates and "Playing tonight" pill (S2-4b). The badge counts a
  session only when it is on the map and its owner is Grid-visible, as in the Tonight feed.
- Active today, the activeAgo caption and Fresh read one source, `user_last_active`
  (`GridActivitySql.activeToday`).

Couples in the filters (2026-11-26, G2-3; merged and verified):

- Partner filters (partner's gender, age range, orientation, photo verified) and the "No single men"
  quick chip, FILTERS_SPEC "Partner". `PartnerFilterSql` sits in `GridFilterSql` right after Linked,
  so nearby and Visiting soon share it; it is per viewer, so these requests take the uncached rank.
- The sheet's Partner section sits under Who; Single women / Single men shortcuts set Singles plus
  that gender. Couples stay individual tiles.
- Every sheet change (Apply, Clear all, a saved preset) switches Favorites back to Nearby.

## Default Deck / Never-Empty

The Grid must never look broken because a viewer left filters at their defaults or in a sparse
area. Two layers guarantee this:

1. **Default = all nearby.** With no filters selected, the Grid is an unfiltered proximity query:
   every discoverable, eligible profile within the viewer's radius, ranked normally (Boosted →
   proximity → recency). No structured filter means no `WHERE` predicate is applied for that
   dimension — the cardinality gate (`cardinality(?::text[]) = 0 OR ...`) short-circuits an empty
   filter to "match everyone", so an empty filter set never narrows the result.
2. **Sparse widening ladder (plan G10 2026-11-24; ladder G3-G 2026-11-30).** If the **first page** at
   the requested radius would show fewer than 12 people (`SparseGridLadder.SPARSE_FIRST_PAGE`), the
   server ranks again one ladder step out, 100 km, then 250 km, then 500 km (only the steps above the
   radius asked for), stops at the first step whose first page holds 12 people, and serves that step,
   or the 500 km step when none fills. Each step is a superset that starts with the same nearby people.
   Server-side; the response says `widened` and `widenedRadiusMeters` (the step searched). It mirrors
   the Swipe deck's radius relaxation (`SwipeDeckRelaxation.relaxRadius`, which may now also reach
   500 km at home).

   **Why (founder 2026-11-30, "include 100km+ for rural users ... how does grindr handle a sparse
   grid? we should do the same").** Grindr's grid displays "the folks closest to you"
   ([help.grindr.com/hc/en-us/articles/12155355365011](https://help.grindr.com/hc/en-us/articles/12155355365011)),
   ordered by proximity ([grindr.com/blog/mitigating-risk-for-the-global-grindr-community](https://www.grindr.com/blog/mitigating-risk-for-the-global-grindr-community)),
   so it fills up wherever you are and the distance it spans varies with local density; there is no
   published fixed radius, and its plans limit how many profiles you see (the App Store listing sells
   more profiles per tier), not how far away they are. Pynapli keeps its radius slider (a swinger who
   picks 25 km means it) and so deviates in one way: the ladder overrides a chosen radius only when the
   first page is nearly empty. **N = 12** (one minimum page, not a plan page of 60): a 2 km Grid with
   40 people stays a 2 km Grid; the rank tier sorts before distance, so every widening lets far people
   outrank demoted locals (and puts a boosted member 400 km away first), and widening less keeps locals
   first; and the same 12 decides who gets extended reach (SWIPE_IMPLEMENTATION_SPEC "Browse a city":
   reach = max(100 km, the actor's home sparse radius), counted per actor on exactly their own Grid),
   where 60 would hand 250 km reach to most suburbs. A Free or Social Grid that shows people beyond the
   viewer's reach says so: `contactReachMeters`, "Messaging people farther than 100 km away needs
   Select". A browse token caps every radius (Grid, count, Swipe) at 100 km.

   **Deploy order:** V135 (coarser buckets beyond 100 km) must deploy after V134 (G3-E public-cell
   delay); merge G3-E before G3-G.

   **Never past 500 km for the home Grid**; Explore ("Browse a city") is for farther. A browsed city
   (G3-C) still widens no farther than 100 km, as before.

Rules for widening (`GridService.queryGrid`):

- **First page only.** It fires when `cursor == null`. A later short page is honest exhaustion of a
  scrolled grid — never widen mid-pagination.
- **It pages normally.** The widened answer carries a cursor sealed to the widened scope (the step
  searched plus the radius asked for; see "Pagination"), and the follow-up pages are ranked at that
  step. (Before G10 a widened page was edge-fill only with `nextCursor = null`.)
- **Respects explicit filters.** Widening only relaxes *distance*. Any structured filters the viewer
  did select (gender, orientation, intents, lifestyle, verified, online-only, Fresh, etc.) still apply
  at the wide radius — a filter is still a promise.
- **Counts what the viewer would see.** The 12 are counted after blocks, hides, contact blocks and the
  online filter. This deliberately replaces the earlier "honest empties" rule (viewer-specific empties
  never widened): with a threshold rather than zero, the number that matters is the number of people on
  screen, so "Online" in a quiet area now shows online people farther out instead of two tiles.
- **Location privacy is unchanged:** every pass is the same cell-to-cell rank at a fixed radius step
  (the ladder's steps are `DiscoveryRadiusSteps` steps), so it reveals nothing a viewer could not get by
  choosing that step themselves.
- **Cost:** a city's first page fills at the radius asked and nothing more runs. A sparse first page
  costs one extra rank per step climbed (at most three); a sparse area's ranks are small by
  definition, and the 250 and 500 km steps rank the bounded nearest-first pool (see "Radius"), so a
  metro request that only looks sparse because of narrow filters still climbs at bounded cost. Each
  pass uses the shared 5 s rank window, whose key includes the radius searched (`GridRankCacheKey`).
  Tests: `GridServiceTest` ladder cases, `GridSparseLadderIntegrationTest` (a rural viewer with people
  at 80, 180 and 420 km reaches 500 km nearest first; 13 within 250 km stops at 250 km and pages there;
  a dense city viewer never widens).

## Realtime Updates

Use WebSocket deltas for:

- Online/offline state
- Recently active changes
- Boost starts/ends
- Viewed/flirted activity
- Incoming message badges
- Typing status

Do not use WebSockets to stream full grid reorders constantly.

Presence deltas (`/v1/presence/stream`, `PresenceDeltaDto`) are sent for both transitions: `online =
true` when someone comes online, `online = false` (after a random 0–60 s delay) when their 15-minute
key lapses. Only for members the subscribed surface could show (Grid: `grid_visible`; Swipe since S2-7: `swipe_visible`, and only for cards dealt to the viewer, SWIPE_IMPLEMENTATION_SPEC "Live presence on the deck"); at most 200 ids per Grid socket, 12 per Swipe socket (see "Presence States").
Presence delta shape:

```kotlin
@Serializable
data class PresenceDelta(
    val userId: String,
    val online: Boolean,
    val lastActiveAt: Instant
)
```

Client behavior:

- Update visible online dots immediately.
- Update offscreen card models.
- Do not reorder unless threshold rules say to.
- Subscribe to what the viewer is looking at (G3-A, 2026-11-27). The Nearby grid reports its visible
  item range (`GridScreen`, a `snapshotFlow` over `LazyGridState.layoutInfo`); the holder maps it to
  cards around the locked banner (`GridStateHolder.onGridItemsVisible`, `cardIndexForGridItem`) and
  subscribes to the 200 cards nearest the screen: the visible cards, then 30 below, then 30 above
  (`PRESENCE_WINDOW_MARGIN`), then outward from both edges until the cap is spent
  (`presenceWindowIds`); Favorites still go first and the total stays within 200
  (`presenceSubscription`). A list within the cap is watched whole wherever the viewer is, as before;
  only a longer one follows the viewer. Before the grid lays out it is the cards from the top. A new range is followed only once it held still for
  300 ms (`PRESENCE_WINDOW_SETTLE`), so a fling sends one subscription, not dozens; a card change (a
  page, a delta) applies at once. The range lives outside `GridUiState`: it never refetches, reorders
  or touches the scroll anchor (`GridPresenceWindowTest`, virtual clock). Cards entering the window get
  their current state from the server's subscribe snapshot (see "Snapshot on subscribe" under Presence
  States); the client applies those frames like any delta (no change, no recomposition).

## Image Loading

The grid lives or dies by thumbnail performance.

Rules:

- CDN thumbnails.
- Fixed thumbnail sizes.
- Preload upcoming visible range.
- Use memory + disk cache.
- Avoid original images in grid.
- Decode to displayed size.
- Use placeholders for missing photos.
- Avoid layout shifts when thumbnails load.

Recommended card image ratio:

- Square, 1:1.

This keeps the grid stable and dense.

### Server-made thumbnails (G2-2, 2026-11-26)

- **Variant:** `v1-thumb-480`: longest side 480 px, aspect kept, never upscaled, baseline JPEG q0.80,
  EXIF orientation applied then all metadata stripped, made with JDK ImageIO only
  (`media/ThumbnailRenderer.kt`). Why 480: a tile is a ~120-145 dp square, ~360-435 px at 3x, and it
  crops to a square, so the short side is what shows. A 3:4 portrait at 480 keeps a 360 px short side
  (384 would leave 288, soft on 3x screens). Roughly a fifth of the 1080 px original's pixels.
- **Key:** `media/{assetId}/v1-thumb-480.jpg`, same bucket and provider as the original
  (`MediaThumbnails.kt`), so the same signature scheme guards it (GCS V4 or Cloud CDN signed URL;
  locally `/v1/media/uploads/local/{assetId}/thumb`). Bump `v1` when the recipe changes.
- **Only from approved public profile photos** (TRUST_AND_SAFETY_SPEC "Photo pre-screening"). Made
  right after a profile photo is approved (pre-screen auto-approve in `MediaUploadActions`, a
  moderator's approve in `AdminMediaReviewService`), off the request path, two at a time, plus a
  rate-limited backfill and cleanup loop (`MediaThumbnailWorker`: 20 generations and 500 rows checked
  every 30 s by default, one replica via JobLock; `PYNAPLI_MEDIA_THUMBNAILS_ENABLED`,
  `_THUMBNAIL_INTERVAL_MS`, `_BACKFILL_PER_TICK`, `_SWEEP_PER_TICK`). Bookkeeping in V130 (DATA_MODEL_SPEC).
- **Who sees which:** Grid and Favorites tiles, partner minis (Grid, Swipe, profile) and Activity rows
  get the thumbnail when it is ready, else the original. Swipe cards and the profile pager get the
  card rendition below when it is ready, else the original; they carry the first photo's thumbnail
  key so the pager and the card paint the cached Grid tile first. Locked cards (Section 3) get the
  thumbnail URL but no cache key. One indexed readiness lookup per page covers every photo the page
  shows, for both renditions (`MediaImageResolver`); if it fails, originals are served.
- Formats ImageIO can't read (WebP, HEIC, CMYK JPEG) and >50 MP originals fail terminally and keep
  the original. Logs carry the asset id and an outcome word, never a URL, key or byte.

### Card rendition (S2-5b, 2026-12-03; shipped #264)

- **Variant:** `v1-card-1080`: longest side 1080 px, never upscaled (a smaller original is re-encoded
  at its own size), JPEG q0.82, orientation applied then all metadata stripped
  (`MediaCardRenditions`, `ThumbnailRenderer.renderRenditions`). 1080 is the app's own upload crop and
  a full-bleed card at ~2.5-3x; originals from other paths can be up to 15 MB, and the app's q90 is
  heavier than a card needs. Key `media/{assetId}/v1-card-1080.jpg` next to the thumbnail, same bucket,
  provider and signature scheme (locally `/v1/media/uploads/local/{assetId}/card`).
- **Same job as the thumbnail:** one claim, one read of the original, one decode (subsampled for the
  card at >= 1.5x its edge) renders both, both are written, and one statement marks both ready after
  re-checking eligibility and that the claim still stands (V148 `card_ready_at`). The claim sets both
  markers first: `thumbnail_variant` for the thumbnail object and `card_variant` for the card object,
  which only the new reconciler clears, so a pre-V148 replica's sweep during a deploy can't orphan a
  card. A photo that already had a ready thumbnail gets the card only, so the thumbnail's bytes and key
  stay as clients cached them; the backfill finds rows missing a ready card or thumbnail in the same
  bounded batches (`idx_media_assets_card_backfill`). The cleanup walk (rows with either marker,
  `idx_media_assets_rendition_present`) and every retire delete both objects, a half-written card
  included, and then clear the row only if the photo is still not eligible: one approved again
  meanwhile keeps its markers, loses readiness and its claim (a racing generator then can't mark
  ready), and the backfill makes both again. V130's indexes stay for pre-V148 replicas.
- **Served by** `MediaImageSet.card()`: the card when ready, else the original with the original's
  key. Used by the Swipe card (`photoUrls`/`photoCacheKeys`) and the public profile DTO
  (`profilePhotoUrl`, `photoUrls` and their keys) behind the shared profile pager. Psync's deck refresh
  checks the stored photos in one lookup per deck read: a photo no longer eligible comes off the card
  (and off the partner mini), a stored rendition still ready is re-issued with its key, one no longer
  ready falls back to the original with `:orig`. Private-album, chat and verification media never go
  through it.

Production photo URLs are short-lived signatures whose query changes on every response (CDN
`Expires`, GCS `X-Goog-Date`); a URL-keyed client cache re-downloads every tile on every refresh,
the 60 s live refresh included. Every Grid, profile, Swipe and Activity photo DTO therefore carries a
server-made key next to its URL (`thumbnailCacheKey`, `photoCacheKeys`, `profilePhotoCacheKey`,
`actorPhotoCacheKey`; additive and defaulted in `:shared`): `"<assetId>:v1-thumb-480"` for the
thumbnail, `"<assetId>:v1-card-1080"` for the card rendition, `"<assetId>:orig"` for the original,
always the key of the URL actually returned. The app
passes it as Coil's `memoryCacheKey` and `diskCacheKey` (`media/CachedImageModel.kt`; Coil 3.4 uses
an explicit memory key as is, and the network fetcher's disk key is `diskCacheKey ?: url`), so a
re-signed URL for the same bytes is a cache hit. The Grid and Swipe prefetchers use the same keys.

**The key names bytes; it grants nothing.** The signed URL still guards access: a cache entry exists
on a device only because the server once gave that viewer a URL, and the key fetches nothing by
itself. Clients never build keys. Web (Wasm) has Coil's memory cache but relies on the browser's HTTP
cache for disk, which is URL-keyed, so on web the gain is the in-session memory cache.

### Cache headers, Cloud CDN and private copies (media delivery, 2026-12-18)

- **Stored `Cache-Control`** (`media/MediaCachePolicy.kt`, decided from the object key alone and
  signed on every GCS PUT): `media/{id}/v1-thumb-480.jpg` and `media/{id}/v1-card-1080.jpg` are
  `public, max-age=2592000, immutable`; every other object (originals of every album kind, private
  album and chat photos and their copies, selfies, videos, anything unrecognised) is
  `private, no-store`. Existing objects: `scripts/gcs-media-cache-backfill.ps1` (dry run by default).
  API responses and local dev routes keep `no-store`.
- **Cloud CDN** (`PYNAPLI_MEDIA_DELIVERY_PROVIDER=cdn`, host `media.pynapli.com`; default
  `signed_gcs`, which is also the one-setting rollback): Cloud CDN caches the response to any validly
  signed request whatever its `Cache-Control` says, so only the thumbnail and card are ever CDN-signed
  (`CdnMediaAssetUrlResolver` refuses any other key). Originals, private album and chat photos and
  selfies always get a direct 15-minute GCS V4 signed URL. A removed photo stops being reachable within
  ~15 minutes (link lifetime; the edge checks the signature on every hit), no purge call. Setup,
  costs, rollback: `infra/cdn/README.md`; staging check: `scripts/media-cdn-smoke.ps1`.
- **Public surfaces on renditions:** match celebration, Playing Tonight rows/minis/map, profile-link
  rows and conversation avatars load the thumbnail through `MediaImageSet` like the Grid. Admin and
  selfie review keep the original.
- **Private copies** (`MediaPrivateRenditions`): every private album and chat image gets
  `v1-private-thumb-480` and `v1-private-1080` (`media/{id}/v1-private-*.jpg`, `private, no-store`,
  EXIF stripped), made from the same decode as the clean copy at upload/send (best effort), with a
  resumable backfill (`MediaPrivateRenditionWorker`, 20 per 30 s, three attempts; V198). The purge
  deletes both with the original; the public sweep never touches them. The original is owner-only once
  the 1080 copy is ready: a granted viewer or chat recipient gets the 1080 copy as `contentUrl` /
  `mediaUrl` and the 480 copy as `thumbnailUrl` / `mediaThumbnailUrl`, issued only where the original
  was allowed before (fallback: the original while copies aren't ready). The private album grid loads
  the 480 copy, the 240 dp chat bubble the 1080 copy, all through `PrivateImageCache` (no disk cache).
  View-once opens serve the 1080 copy's bytes.

## Page size per plan (G2-2)

The live Grid asks for `limit = 120` (`GridFilters.MAX_FEED_PAGE_REQUEST`); the server clamps to the
plan (`SubscriptionPolicy`: Free 60, Social 90, Select 120, never below 12) and reports the size it used
as `GridQueryResponseDto.pageSize`. Saved presets and stored filters keep 60. The page size stays in
the cursor scope, and a cursor sealed under any plan's page size (60, 90, 120) continues under the
current plan after an upgrade or lapse (same sealed anchor and seen count, re-sealed under the new
size); any other size is refused as before. Section 3 locking is positional, so it is unaffected.
Tests: `GridTierPageSizeTest`.

## Chip taps (G2-2)

A chip tap updates the chips at once, waits 150 ms (`LatestFilterRequest.CHIP_DEBOUNCE`), then
loads. A newer tap or filter apply cancels the older one, whether still waiting (it never sends) or
on the wire (its HTTP call is cancelled); applying from the sheet is not debounced. The feed
generation guard still drops any late answer. Tests on virtual time: `GridChipDebounceTest`.

## Rank cache and visibility (G2-2, checked 2026-11-26)

The shared rank window (`JdbcGridRepository.queryGridRankCached`, `candidateRankCache.load`
~line 225) is cross-viewer. Where each visibility rule is applied:

| Rule | Where | After the cache? |
| --- | --- | --- |
| Self | `JdbcGridRepository.kt` ~246 (`filterNot { it.userId == viewerUserId }`) | Yes |
| Blocks (both ways) | `visibleToViewer` in `GridService.kt` (profile key `grid.visibility`), shared with the G2-4 count | Yes |
| Hides and contact blocks | `GridService.kt` (lists), `visibleToViewer` (`grid.visibility`) | Yes |
| Account status, profile visibility, `grid_visible`, incognito, visible-while-travelling, risk tier | Rank SQL `JdbcGridRankSql.kt` (`base_candidates` WHERE), re-read for a window page by `GridOwnerRecheckSql.stillDiscoverableOnGrid` (`JdbcGridRepository.kt` ~71) | Yes, since G2-2 |
| Photo moderation (thumbnail, partner mini) | Page hydration (`JdbcGridHydrationSql`), never cached | Yes |
| linkedOnly, verified couples, partner filters, No single men, Haven't chatted (G2-4), travelling viewer, the G2-4 count | Never use the window (`isGridRankCacheEligible`, `JdbcGridRepository.kt` ~206) | n/a |
| Visiting soon | Its own per-viewer query with every owner rule live (`queryVisitingSoonRank`), never cached, so no re-read is needed | n/a |

Before G2-2 the owner row of the table was applied only inside the window, so someone who went
incognito stayed for up to one TTL. A page served from the window now re-reads exactly those
predicates for its ids and drops anyone who no longer passes; the next cursor anchors on the last
ranked row, so a dropped row skips nobody. Filter-class predicates (age, tags, verified) are not
re-read: a profile edit may take one TTL to move someone in or out of a filtered window, which hides
no one. Test: `GridRankCacheVisibilityTest` (5-minute window; incognito, off-grid, hidden, suspended,
quarantined, blocked either way and hidden members all vanish on the next query).

With that in place the TTL and window are config (`PYNAPLI_GRID_RANK_CACHE_TTL_MS`, default 5000,
0 = off; `PYNAPLI_GRID_RANK_CACHE_WINDOW`, default 128). Defaults are unchanged: raise the TTL only on
a measured hit rate. Swipe's deck rank cache has the same shape and was not changed here.

The rank tier (boosted / normal / demoted) no longer runs correlated subqueries per candidate before
the LIMIT: it joins three sets built once over the nearby candidates (`tier_boosted`,
`tier_photo_owners`, `user_last_active`), same rule, same order (`GridRankOrderPinTest` unchanged,
`GridRankTierJoinTest`).

## Measuring on a laptop (G2-2)

- **Rank passes per request:** send `X-Pynapli-Profile: 1` (with profiling enabled); the response's
  `X-Pynapli-Profile-Counts` lists `grid.rank.pass` (ranked pages this request ran, 2 when a sparse page
  widened), `grid.rank.widenPass`, `grid.rank.cacheHit` / `grid.rank.cacheMiss` (shared window),
  `grid.rank.uncached` (bypass: linked, verified couples, travelling viewer, TTL 0) and
  `grid.rank.windowFallback` (the window could not settle the page, so it ranked again for the
  viewer). `X-Pynapli-Profile` keeps the millisecond spans (`grid.images`, `grid.db.ownerRecheck` are new).
- **Image cache hits per refresh:** debug builds (Android debuggable, the dev desktop shell) log one
  line per settled Grid refresh, tag `PynapliGridImages` on Android: `grid images: memory=36 disk=0
  network=0 errors=0`. Counts only, never a URL, id or key; release builds never log it.
- **Make local URLs behave like production:** local media URLs are stable, so a laptop shows no cache
  problem. `PYNAPLI_MEDIA_LOCAL_URL_CHURN=true` (local storage only) appends a per-second query, like
  a signed URL, for the A/B.
- **Bytes per page:** the thumbnail/original split is visible in the URLs (`/thumb` locally); sum the
  responses in the browser's network panel or the emulator's network inspector.

## Subscription Gating

Grid volume is gated by tier (Free / Social / Select page size and depth, enforced server-side; see
[MONETIZATION_SPEC.md](MONETIZATION_SPEC.md)). Past the depth an opted-in client gets locked,
identity-free cards with no end, until the ranked people run out (see "Locked cards past the tier depth"). **Never gate** basic safety filters, basic
singles/linked/intent clarity, block/report, or basic location privacy.
Past the limit the server keeps paging with locked cards for clients that opt in (Section 3, see
"Locked cards" under Grid State Retention); the client never decides what is locked.

## Boost

Boosted users should appear higher in the grid, but not destroy relevance.

Boost rank should still respect:

- Blocks
- Safety exclusions
- Privacy exclusions
- Recipient visibility settings
- Location context

Boost should not put a user into feeds where they are wholly irrelevant or disallowed.

## Anti-Abuse

The open grid messaging model needs protections:

- Message rate limits
- First-message cooldowns
- Duplicate intro detection
- Report/block suppression
- Private album request throttles
- New-account trust limits
- Suspicious automation detection

Do not reward raw outbound message volume in ranking.

Reward:

- Replies received
- Positive engagement
- Good standing
- Verification
- Profile completeness
- Low block/report rates

## Performance Targets

- First cached render under 500ms after the app shell is ready; first network render under 1.5s on a
  normal mobile network; first page 30–60 cards; CDN thumbnails, never originals.
- Profile open/close never loses grid state or scroll position; a filter apply never blanks the grid
  if old cards exist; presence updates never trigger a full refetch.
- Local API budgets (p95, `scripts/grid-api-load-test.ps1`, 5,000 candidates): grid initial 800ms,
  filter 500ms, page two 800ms, profile open 800ms. The last 500-concurrent warm run (2026-06-15)
  was zero-error and inside every budget. `-ServerProfile` runs need
  `PYNAPLI_API_PROFILING_ENABLED=true`. Run history is in git and
  `docs/archive/IMPLEMENTATION_HISTORY.md`.
- How the Grid meets the budget: a two-phase query (rank/cap candidate ids, then hydrate only the
  page), covering partial indexes (`V43`), and a shared ranked-candidate cache
  (`GridCandidateRankCache`: in-memory per instance, `RedisGridCandidateRankCache` in production, key
  `grid:candidates:v2:cell:{lonE2}_{latE2}:radius:{r}:w:{window}:f:{filterHash}` keyed by the
  viewer's 0.01-degree cell, TTL 5s). The cache
  is exclusion-free: per-viewer blocks/hides are applied after it in `GridService`, and linked-only and
  travel-active viewers bypass it. A page is served from the window only when a window row remains
  past it or the window came back short (it holds everyone in range); otherwise that page is ranked
  for the viewer directly, so a cached walk equals an uncached one and never ends early.
  **The Redis path fails open** to direct queries on any Redis error.
- Plan G3/G10 cost (2026-11-24, not yet measured): the rank tier adds, per in-radius candidate on a
  cache miss, one `user_last_active` primary-key probe and the approved-photo `EXISTS` (one
  `media_albums (owner_user_id, kind)` probe, which stops there for people with no album, else the album
  item and asset probes), after the boost check. On the 5,000-candidate load seed (no photos) that is
  about two extra index probes per candidate. Page hydration adds a `users`, `discovery_settings` and
  `user_last_active` lookup plus the Fresh photo check per page card. The load test's seeded metro
  fills its first page, so it never widens; a sparse first page elsewhere costs one extra rank per
  ladder step climbed (at most three, G3-G), each a sparse rank or, past 100 km, a 100 km rank plus at
  most 10,000 nearest-first ids. Not yet measured: an EXPLAIN of the 500 km pool on a dense seed. The
  500-concurrent Grid load test (including presence, now one `SET … GET` per user a minute) must be
  rerun before this is called inside budget.

Battery: no continuous exact GPS in the background, no tight polling loops, stop foreground location
updates when the app pauses, prefer event deltas over polling.

## Implementation Checklist

- [x] Lightweight card DTO; full profile endpoint is separate.
- [x] PostGIS radius query (GiST pre-filter, cell-to-cell membership) with coarse privacy-safe ordering.
- [x] Redis presence TTLs; ranked-candidate cache (above).
- [x] Sealed (encrypted) stable cursor pagination, 12-card minimum page; tier volume caps with
  seen-count state in the cursor.
- [x] Location privacy: coarse cells, coarse display buckets, coarse order, snapped radius steps,
  effective-location membership (L-07..L-10, L-14).
- [x] Redis-backed Grid query rate limiting (`RateLimitService`).
- [x] Load harness and 500-concurrent proof inside budget (local single instance).
- [x] Compose grid: stable keys, fixed square cards, `LazyGridState` hoisted to the screen so it
  survives body branch flips and the profile sheet (`GridScreenScrollPreservationTest`).
- [x] Filter changes keep cards visible until the new feed lands (`GridStateHolderTest`); the filter
  sheet scrolls to its actions on small screens.
- [x] Visual-signature regression (`GridScreenVisualRegressionTest`) and connected Android QA
  (`scripts/android-grid-qa.ps1`, goldens in `scripts/android-grid-qa-goldens.json`).
- [x] Presence deltas over `/v1/presence/stream` flip online dots in place (no reorder, no refetch);
  per-delta block filter and explicit subscription scope; `PresenceOfflineScanner` emits offline
  deltas; client reconnects with backoff. Android WebSockets need the OkHttp engine.
- [x] Pull-to-refresh (`GridPullToRefresh`) preserves filters; a Refresh button covers pointer
  devices. Since 2026-11-24 an explicit refresh applies the new order and returns to the top (plan
  G7); background refreshes never move cards.
- [x] Instant cached first render (`GridSnapshotStore`, last 60 cards) followed by a quiet refresh.
- [x] Location updates are thresholded before submission; denied-location QA
  (`scripts/android-grid-denied-location-qa.ps1`).
- [x] Foreground location watch on Android, iOS (Kotlin seam; Swift side with the Mac) and web, the
  Grid following a move without moving a card under the finger (G3-E, 2026-11-29; written, not yet
  built or run; `ForegroundLocationFollowerTest`, `GridFollowMovementTest`). Open: device walks.
- [ ] Partial: no background location, guarded by `scripts/android-location-policy-check.ps1`;
  physical-device battery profiling (`scripts/android-grid-battery-profile.ps1`) and store policy
  review remain.
- [x] Thumbnail prefetch of the next 12 cards into Coil's cache.
- [x] Server-made grid thumbnails from approved photos only, stable cache keys, chip debounce and
  cancel, page size per plan, owner visibility re-read after the shared rank window, joined rank tier,
  rank-pass and image-source measurement hooks (G2-2, 2026-11-26; see "Image Loading" through
  "Measuring on a laptop"). Merged and verified; measured: thumbnails are 7.4% of the original bytes,
  and the 60 s refresh with URL churn made 0 network image fetches. The rank planning fixes (#238,
  #240) took page 2 p50 from 333 to about 220 ms and a filter change p50 from 194 to 126 ms under 10
  concurrent clients.
- [x] Message rate limiting; ranking does not reward spam volume.
- [x] Never-empty: with no filters the Grid is a plain proximity query, and a **first page** showing
  fewer than 12 people climbs the sparse ladder (100, 250, 500 km; G3-G) and pages normally under a
  widened cursor scope sealed to the step (plan G10; `GridServiceTest`, `GridSparseLadderIntegrationTest`).
  Explicit filters still apply.
- [x] Presence like Grindr's (plan G2): any authenticated request, a socket opening or
  `POST /v1/presence/heartbeat` keeps the dot for 15 minutes (socket re-auth ticks, session sign-outs
  and deletion don't count; logout and deletion drop it); the stream sends came-online and jittered
  went-offline, only for Grid-eligible members, 200 ids per socket (`PresenceServiceTest`,
  `PresenceOfflineScannerTest`, `PresenceVisibilityIntegrationTest`, `PresenceActivityGuardTest`,
  `AuthServiceTest`). Grid load test presence run pending.
- [x] Rank tier (plan G3): boosted, normal, then demoted (dormant 30 days or no approved photo), pinned
  in `GridRankOrderPinTest`.
- [x] Fresh (plan G4): server-side rule for the card's `fresh` flag and the `freshOnly` chip, which
  replaced "Recently joined" (`GridFilterDiscoveryTest`).
- [x] Card `activeAgo` key (plan G11; `GridActiveAgoIntegrationTest`).
- [ ] Larger dense-metro and production-hardware load runs; Redis hit rate under multi-instance load.
- [x] Favorites (V105): private star in profile detail; `PUT`/`DELETE /v1/favorites/{id}` (idempotent,
  no activity or notification, cap 500, free) and a paged `GET /v1/favorites` of Grid cards, online first
  then the public distance bucket; hidden-distance people get a location-independent position; Grid
  visibility rules on every read (blocks, hides, incognito, banned, deleted, quarantined drop out);
  sealed viewer-bound cursor (`FavoriteServiceIntegrationTest`). A Favorites chip in the Grid's chip
  row switches views (it replaced the Nearby/Favorites switch, 2026-11-24).
- [x] Favorites: online dots update live through the Grid presence stream while the view is showing;
  the starred list is in the account data export. A long-press quick menu on Grid cards is deliberately
  not built: one tap opens the profile, which holds the star and every other action.
- [x] Last seen (V106): profile detail shows a server bucket (`online_now`, `active_15m`, `active_today`,
  `active_week`) from a throttled heartbeat and session activity; never a timestamp; none for incognito
  (`LastActiveIntegrationTest`). The card face shows the Grid card's own coarse `activeAgo` bucket
  (2026-11-24, plan G11), never a timestamp.
- [x] Tab return keeps the Grid's cards, order and scroll (presence refreshes in place after 60 s; the
  order is replaced quietly only after 15 minutes); a block or
  hide also leaves the cold-start cache; sign-out or a dead session wipes the Grid and its cache
  (`GridInstantLoadTest`).
- [x] A failed next page stops auto-paging and offers Retry; an unfiltered empty Grid shows an empty state
  (`GridPagingAndEmptyStateTest`, `GridPhaseTest`: "No one nearby yet" only with no cards, filters or
  error).
- [x] Liveness (plan G7): 60 s quiet in-place refresh while visible and in front, "New people nearby" pill,
  60 s resume refresh, cached presence unknown (`GridLivenessTest`, virtual clock).
- [x] Header (plan G8): Filters count + Online/Favorites/Fresh/Tonight/Verified chips; Nearby or
  Travel-city pill opens Travel mode from the Grid.
- [x] Filters (plan G9): a paid filter clears only itself and opens the paywall; locks in the sheet;
  filters persist locally and clear on sign-out (`GridPaidFiltersAndPersistenceTest`).
- [x] Tile (plan G11): New marker, active-ago caption, neutral no-photo silhouette
  (`GridCardLivenessMarksTest`); DESIGN_SPEC allows the Tonight moon, Visiting pill and ~1 dp gap.
- [x] Web cached first paint in `sessionStorage` only (plan G12), bound to the signed-in account
  (`AccountBoundGridSnapshotStoreTest`).
- [x] Free-cap row names the plan that lifts the cap (Social from Free, Select from Social;
  `GridPaywallTierTest`). With locked cards in use (Section 3) it is replaced by the in-grid banner
  and kept only as the fallback when the cap comes without locked cards.
- [x] Section 3 client: locked tiles, boundary banner, tap to plans, pager end page, locks kept out of
  presence, snapshot, New nearby and Favorites, reload on plan change (`GridLockedCardsTest`,
  `ProfilePagerControllerTest`, `StorePaywallFocusTest`).
- [x] Section 3: server half of the contract, emulator + browser QA with a Free and a paid account;
  merged and verified (PR #234).
- [x] Section 2: emulator + browser QA of the pill, chips, travel pill, locks and profile pager;
  merged and verified (PR #233).
- [x] Swipe between profiles in grid order, full screen on phones, panel with Previous/Next and arrow keys
  on wider windows; fetch on settle only; next page at the end; block/hide moves on; tap-to-change photos;
  inline first-message composer and "Verify to message" (`ProfilePagerControllerTest`,
  `ProfileComposerStateHolderTest`, `ProfileDetailPagingTest`). Emulator and browser walk still owed.
- [x] G2-1 (2026-11-26, merged and verified): Linked uses the partner mini's visibility
  gate (privacy fix, Grid + Swipe), Singles / Partnered from the visible link, the distance slider on
  the server's steps, Visiting soon filtered + ordered + paged, one Active-today source, and dead code
  plus the Favorites reset removed (see "Filter correctness" under Filter Application).
- [x] G2-1: build, full test run, independent privacy review of the Linked fix, emulator + browser walk
  (PRs #237 to #241).
- [x] G2-3 (2026-11-26, merged and verified): Partner filters and "No single men" behind
  the Linked gate (Grid, Swipe, Psync), the Partner section and Single women / Single men in the sheet,
  the partner's age and gender mark under the tile's partner mini.
- [x] G2-3: build, full test run, independent privacy review, emulator + browser walk (PRs #237 to
  #241).
- [x] G2-2 and G2-4: built, tested and merged (PRs #237 to #241); G2-2 measurements under
  "Server-made grid thumbnails" in this checklist.
- [x] G3-A "feels live" (2026-11-27): presence follows the 200 cards
  nearest the screen (`GridPresenceWindowTest`), tiles animate on backfill and filter answers (`animateItem`, off
  under reduced motion), and the profile peek lists tags the viewer shares first, marked "In common"
  (`InCommonTagsTest`, `ProfileInCommonTagsTest`; see "Profile open").
- [x] G3-A: built, tested and merged (PR #242).
- [ ] G3-A: emulator + browser look (scroll past card 200 and watch a dot change, hide a card and
  watch the backfill slide, open a profile that shares tags).
- [x] Grid close-out (2026-12-01, written, gates pending): presence snapshot for cards entering the
  window, one last-active definition for card and profile, partner age/gender marks on Swipe, Psync
  and Tonight minis (see "Partner marks" below).
## Do Not Implement

- Do not use offset pagination for live grid pages.
- Do not fetch full profile data for every visible card.
- Do not rebuild the whole grid on every presence update.
- Do not reset scroll after viewing a profile.
- Do not continuously reorder for tiny location movements.
- Do not make linked users into couple cards.
- Do not put intent/tag clutter on grid cards.
- Do not make background GPS a default requirement.
- Do not reward users for blasting messages.
- Do not paywall safety-critical filtering or block/report.
