# Pynapli Playing Tonight Spec

Last updated: 2026-11-30

## Purpose

Playing Tonight is Pynapli's immediate availability signal for linked partners and social lifestyle users.

It is inspired by Grindr's Right Now (as of November 2026: 1-hour sessions, 10 free per week, and an opt-in map with a user-chosen location offset), adapted for Pynapli's partner-link model.

Core rule:

> Playing Tonight is an explicit short-lived availability signal, not a couple account.

## Product Role

Playing Tonight answers:

> Who is active, available, and intentionally open tonight?

It should support:

- Linked partners looking together.
- Individuals looking solo.
- Social/event availability.
- Public-meet-first intent.
- Venue/event discovery.

## Session Rules

For linked-together sessions:

- Either partner can propose.
- Both partners must approve before it goes live.
- Either partner can end it.
- Session ends if partner link ends.
- Session ends if a participant's gender changes (S2-4c review, 2026-12-03): the editor or support
  change ends every proposed, scheduled or active session the member takes part in (a together
  session ends for both), and the venue check-in on each session it ends goes with it (no other
  check-in, on any other session, is touched). No push is sent; HTTP is canonical.
- Structural changes require re-approval.

For solo sessions:

- User can activate their own solo Tonight state.
- Linked partner is not automatically included.

Recommended duration:

- 2 hours.

Recommended reminder:

- 15 minutes before expiration.

## What Others See

Keep public details restrained:

- Display name/profile context.
- Linked partner mini-avatar if linked and visible.
- Availability intent: solo, together, social, events.
- Hosting/travel/public meet first.
- Approximate zone/city.
- Optional short note, max 100 characters.
- Optional moderated session photo.

No explicit content.

## Surfaces

Grid:

- Individual grid tile can show a subtle Playing Tonight indicator.
- The Swipe card shows the same signal as a small "Playing tonight" pill (S2-4b): one SQL rule,
  `TonightBadgeSql`, serves the Grid tile badge, the Grid filter and the Swipe card. It counts a live
  or due session only when, as in the feed, the session is on the map (`map_visible`) and both its
  owner and the member are Grid-visible (someone on Swipe only shows no pill), plus the T2 verified-only
  gate. A Psync card shows it only when both partners are photo-verified, re-checked on every deck read.
- Open item: the badge shows to every viewer who can see the person; the feed additionally matches the
  session's looking-for against the viewer. The badge does not apply looking-for yet.
- No couple card on the grid.
- If both linked partners are active, each tile shows its own distance and a linked icon.

Playing Tonight feed:

- Can show session rows/cards because the feed is session-specific.
- Session row must still make individual accounts clear.
- Tapping opens the relevant individual profile/session context.

Map:

- Zone-based only.
- No street-level pins.
- Default is zone-only.
- `zoneKey` is the owner's **effective** location (travel point when travelling) on a 0.02-degree
  grid (~2.2 km N-S), and is omitted when the owner hides distance. Since V116 it is computed from
  the owner's **cell**, in integers: with the cell centre at k hundredths of a degree, the zone is
  `floor(k / 2)` on each axis (`pynapli_tonight_zone_x/_y`), keyed `{x}_{y}`. A cell centre on a
  zone edge (even k) belongs to the zone east / north of the edge, negative coordinates included
  (k = -235 gives -118). A zone never splits a cell. The old `floor(raw / 0.02)` cut through the
  middle of every second cell, so a zone plus a coarse distance could say which half of a cell
  someone was in. Pins whose raw point lay in the quarter of a zone just west or south of an edge
  moved one zone east or north. Feed distance is cell to cell, radius snaps to the Grid steps, a traveller is matched
  only at the travel point, and order is the Grid's coarse order (never exact distance).
- Map/list visibility is opt-in per session.
- Markers are placed only in the part of the map nothing covers (below the top floater, above the
  sheet, beside the side panel), so the viewer's own marker is always visible.

### Real map and zone bubbles (Tonight T1, 2026-11-30)

Blueprint: Grindr's Right Now map view (grindr.com/blog/introducing-map-view-a-new-way-to-see-whos-on-right-now;
help.grindr.com/hc/en-us/articles/27411680066323 and /52846752470803-Right-Now). Grindr's map shows only
people in a Right Now session who opted into the map, at an approximate location with a user-chosen
precision, with a list/map toggle, map filters (hosting, age, position) and live updates. Pynapli
keeps all of that except where privacy for swingers needs more (founder decisions 2026-11-30):

- **Zone bubbles, never pins.** One marker per ~2 km zone with its count ("3 tonight", shown even at 1)
  and up to three small thumbnails. Tapping a bubble narrows the sheet (phone) or side panel
  (tablet/desktop) to that bubble's sessions; "Show all" clears it. Bubbles that would overlap at the
  current zoom merge into one marker that sits on its biggest member's point (never an average) and
  lists all their sessions. Grindr deviation: Grindr shows offset individual pins; a pin per couple
  would out who is where even with an offset, so Pynapli only ever shows areas.
- **No discreet mode.** The per-session map switch (`mapVisible`) is the opt-in, as before.
- **Precision per session, only ever coarser than the zone** (server-enforced, `location_precision`,
  V137): "About 2 km" (`zone`, default; the bubble is the zone CENTRE, `(2n + 0.5)` hundredths of a
  degree on each axis) or "Just my city" (`city`; the nearest directory city, within ~50 km, to the
  owner's PUBLIC point, which is the travel public point when travelling; else the coarse
  0.05-degree cell of that point, the G3-F public-point rule). A city session joins that city's
  bubble, and its row's `zoneKey` is the city point's zone, never its own. Anything else is refused
  (`INVALID_TONIGHT_PRECISION`). No finer choice exists.
- **What "Just my city" hides, and what it does not** (privacy review 2026-11-30). On the Tonight
  map AND list a city session is measured only from where it is placed: its distance ("Paris area ·
  1 km"), its place in the order and whether it is inside the viewer's radius all come from the city
  point's cell, so a viewer who moves their own cell learns nothing about the owner's part of town.
  A city session can therefore be in a viewer's Tonight radius while the owner's own cell is outside
  it, and the reverse. It does NOT hide the person elsewhere: their Grid tile and profile still show
  their usual ~1 km cell distance (the start sheet says so).
- **Couples are on the map only if both partners would be.** A together session is list-only (no
  bubble, no `zoneKey`) and shows no distance (ordered like a hidden-distance row, since the owner's
  distance would place the co-located partner) when either partner hides distance, browses
  incognito, or the partner can't be resolved (fail closed).
- **Bubbles are the feed, grouped.** `bubbles` on the feed response are built from exactly the rows
  that passed every feed rule (blocks both ways, hides, "Hide from people you know", owner
  eligibility, risk, incognito, travel opt-out, intent/orientation/lifestyle/boundary filters and the
  lifestyle age gate), so a count or thumbnail never says anything the list does not. Thumbnails are
  the rows' own owner photos. Owners who hide distance are in the list only, never on the map.
- **Camera.** Opens on the viewer's effective location as the client already knows it (the travel
  point when travelling, else the cell it last sent; the server echoes nothing), else the nearest
  bubble. Refetches (every minute, on resume and after a filter) swap markers in place and never
  move the camera; only the member does, or "Back to my area" on native maps.
- **List/Map toggle** at the top of the feed, remembered for the app session.
- **Filters** are the feed's filters (intent pills plus the Filters sheet: orientation, lifestyle
  with the age gate, boundaries): one request returns rows and bubbles, so nothing is duplicated.
  Grindr's hosting and age map filters have no Tonight feed filter yet (open item).
- **Fallback.** Without a map (no `PYNAPLI_MAP_TILES_URL`, the desktop dev shell, an iOS shell
  without `IosBubbleMapFactory`) the abstract zone canvas stays.
- **Web.** The MapLibre GL JS map is a DOM layer over the Compose canvas, so it covers only the strip
  between the floater and the sheet (phone width) or beside the panel, draws its own bubble markers,
  and hides while a Tonight sheet is open.

Layout by window width (all clients, including the web companion at `/tonight`):

- Phone: full-bleed map, top floater, draggable bottom sheet.
- Tablet/desktop (Medium+): a side panel (back, own-session card, feed) beside the map.

## Interactions

A user can:

- Message from Grid/session if allowed.
- Flirt.
- View profile.
- Request private album if allowed.
- Block/report.

For linked-together sessions:

- A "message session" action can create a thread visible to both linked partners only if the incoming user chooses the together/session context and the session participants allow it.
- Messaging one individual from their profile remains individual unless partner invite flow is used.

Do not automatically route every message/flirt during a session to both partners.

## Monetization

Free:

- Limited weekly sessions.
- Browse Playing Tonight.

Social:

- More/unlimited sessions.
- Saved defaults.

Select:

- Priority in Tonight feed.
- Advanced Tonight filters.
- Travel/event Tonight features.

Do not paywall:

- Ending session.
- Declining partner session.
- Block/report.
- Location privacy.

## Edge Cases

- Partner declines: no public signal.
- Partner goes offline: pause linked-together session briefly, then end if not restored.
- Location permission lost: remove from map/feed until restored.
- Photo rejected: session continues without photo.
- Free limit reached: current session completes, next blocked until reset.
- Block/report: target removed from session context.

## Looking for, plan later tonight, verified only (T2, 2026-11-30)

Founder decisions 2026-11-30; all three are free (founder decision 2026-11-26: no plan for any filter).

**Member kinds** (`TonightMemberKinds` in `:shared`, turned into SQL by `TonightKindSql`, so server,
clients and this mapping can't drift): `couple`, `single_woman`, `single_man`, `single_other`.

- A viewer is `couple` when they have an active link to an active partner (either direction);
  otherwise their kinds come from their own `profiles.gender`.
- A session owner is `couple` for a together session, or when their linked partner is shown to this
  viewer (`LinkedPartnerFilterSql.visiblePartnerExists`, the exact gate behind the partner mini, so the
  match never reveals a hidden partner); otherwise their gender's kinds.
- Gender to kinds: `woman` = single_woman; `man` = single_man; `non_binary` = single_other;
  `trans_woman` = single_woman AND single_other; `trans_man` = single_man AND single_other. Trans
  members follow their gender identity (as the 2026-11-27 "No single men" decision already counts a
  trans man as a man) and also count for "Trans & non-binary". No declared gender has no kind: such
  a member matches only sessions looking for anyone. Since S2-4c (2026-12-03) gender is required and
  the self-describe gender option is gone (V150 cleared legacy `self_describe`), so this is only a
  member who has not yet answered the "Pick your gender" screen; a legacy key still maps to no kind.
- The viewer's kind is always derived server-side; a client never says who it is.

**Mutual match.** A session's `lookingFor` (empty = anyone). The feed defaults to "Matches you": a
session shows only if its `lookingFor` is empty or overlaps the viewer's kinds, AND, when the viewer's
own live or scheduled session has a `lookingFor`, only if the owner's kinds overlap it. "Everyone"
(`showEveryone`) drops only this match. It runs in the feed SQL before the limit, so bubbles stay the
same rows as the list. Empty state: when Matches you is empty but Everyone would list someone, the
client says "Nobody tonight is looking for someone like you yet" with "Show everyone".

**Plan later tonight.** `startsAt` up to 12 hours ahead (server-enforced, `INVALID_TONIGHT_START_TIME`);
default now. Status model: a new `scheduled` status between approval and live:

- solo, later: created `scheduled`; solo, now: `active` (as before);
- together: `proposed` until the partner answers; approved more than a minute before `startsAt` it becomes `scheduled`,
  approved after it `active` at once (window from approval, as before);
- `scheduled` becomes `active` at `startsAt` (`started_at = starts_at`); the window counts from
  `startsAt`. The 5-minute Tonight worker flips due sessions first in each tick
  (`status = 'scheduled' AND starts_at <= now` is the idempotency guard); until then reads already
  treat a due scheduled session as live (feed, Grid badge and filter), and reading your own session
  flips it at once.
- One session at a time counts scheduled ones. End and quick exit cancel a scheduled session. A
  planned session counts against the free weekly cap when it is created, even if cancelled before its
  start: it is listed as a "Later" row from then on, so a refund would give free, unlimited feed presence
  (review 2026-11-30).
- Before its start a scheduled session is a "Later · 22:00" row in the list (time in the viewer's
  zone), after the live rows: never on the map, no zone, no Grid moon badge.
- No "you're live" push exists (the Tonight kinds are invite, accepted, declined, ended, reminder), so
  activation sends none; `TONIGHT_ACCEPTED` copy now says "joined" since it also fires for a planned
  approval.

**Verified only.** Owner switch "Only photo-verified members can see this" (`verifiedOnly`). A viewer
sees the session (feed row, bubble count and thumbnail, Grid moon badge, Grid "Playing tonight"
filter, the Swipe card's pill) only when photo-verified (`profiles.face_photo_verified_at`, the Grid's "Face photo verified"
column; photo verification writes it together with `verified_at`). Unverified viewers get no hint.
The owner must be photo-verified (`TONIGHT_PHOTO_VERIFICATION_REQUIRED`); the start sheet shows the
switch off with "Verify your photo to use this" and a link to the Hub's photo verification. The Grid
"Playing tonight" filter is now per viewer, so it is never served from the shared rank cache.

## Safety check-in and quick exit (T3, 2026-11-30)

Founder decisions 2026-11-30: a safety check-in makes Playing Tonight better than Grindr's Right Now,
and it stays in-app only (nothing is sent outside the app). Full rules in TRUST_AND_SAFETY_SPEC
"Safety check-in".

- A **Share my night** pill under the floater opens the safety sheet (`SafetyCheckInPanel` in
  `PynapliBottomSheet`): share the night with the linked partner, set an "I'm OK" interval, an
  optional nickname for the partner, and optionally the area (about 2 km, or only the city at city
  precision) for the partner. Once shared, the pill shows the status ("Sharing · due 00:30", "Check in
  now", "Check-in overdue"). The same panel is in the Safety center; the partner sees the night there.
- The night is independent of the session: ending, expiring or quick-exiting a session never stops
  the check-in, and a night lasts until the member ends it (12 hours at most).
- **Quick exit** (shown while the viewer has a live or proposed session): one tap, no confirmation,
  ends the session at once (`POST /v1/me/tonight/quick-exit`), which takes them off the feed and map; a
  together session's partner gets the usual "ended" push.
- Safety pushes open Playing Tonight with the safety sheet (`target = safety`).

## Venue check-in (T4)

Founder decisions 2026-11-30:

- Venues are OpenStreetMap `amenity=swingerclub` places, shown only after an admin reviews them, plus
  lifestyle bars, sauna clubs and party venues an admin adds (from member suggestions or directly). No
  bulk `amenity=nightclub` import. Never private homes or house parties.
- The venue table is accepted as an ODbL derivative database: "© OpenStreetMap contributors (ODbL)"
  in the app and in Legal (docs/THIRD_PARTY_DATA.md). Counsel to confirm.
- Checking in is free for photo-verified members and not counted against the weekly session cap (T4b).

T4a (2026-11-30, written, not yet built or run) is the directory only and exposes NO member data: no
check-ins, counts or rosters, and no client UI.

- V140: `tonight_venues` (source `osm` | `pynapli`, kind, status `pending_review | active | closed |
  rejected`, the venue's own point, city label from the nearest directory city as "Just my city" uses,
  OSM change/missing markers, closure report count and flag), `tonight_venue_suggestions` (no
  coordinates; the author is dropped once an admin decides) and `tonight_venue_closure_reports` (keyed
  HMAC token of member + venue, never the member id).
- OSM import: `scripts/generate-tonight-venues.sh` writes a versioned TSV (refuses an Overpass remark
  or fewer than 100 venues; drops `access=private` and lifecycle-tagged elements);
  `TonightVenueDatasetLoader` UPSERTS it at startup under a transaction lock, once per version, and a
  failed load never blocks boot. A dataset never overwrites the live name, point or city: OSM's values
  are kept beside them (`osm_*`) for the admin to apply by editing. New elements wait for review; an OSM
  rename or a move over 75 m flags the venue and sends an active one back to review (a loader audit
  row); a smaller nudge changes nothing visible; a venue gone from OSM is flagged once per drop-out,
  never deleted, and not raised again after an admin decides; an empty dataset flags nothing. No
  dataset is committed yet, so the loader skips and only admin-added venues exist until the founder
  runs the script.
- Member routes (`POST /v1/tonight/venues/nearby | suggest | report-closed`): nearby lists active
  venues within a Grid radius step (at most 50 km) of the member's own cell, with a coarse distance
  bucket and never anyone's coordinates; members may suggest any kind except a plain nightclub, naming
  the city through place search, with no map links or typed coordinates anywhere in the text; three
  distinct closure reports flag a venue for an admin, never hide it. Limits: 120 lists/h (fails open),
  5 suggestions/day and 10 closure reports/day (fail closed; suggestions also capped at 5 per 24 h in
  the database).
- Admin routes (`/v1/admin/tonight-venues`): review, approve, reject, edit, close, reopen; suggestions
  approve (the admin places the venue) or reject. Approving needs `confirmedPublicBusiness: true`
  (never a private home or a house party). Operator-level, reason required, audited. Every decision,
  edits included, clears the venue's flags and closure reports; the flagged list is newest flag first
  with a cursor. Deciding a suggestion drops its author, note, website and OSM link.
- Closure report tokens are stored by the day and swept after 90 days (the Tonight maintenance tick).
- Account deletion removes the member's still-pending suggestions and, recomputing their token per
  venue, their closure reports; the data export lists their pending suggestions.
- The check-in table (T4b) must never get a history table: a check-in says where a member is now.

### T4b venue check-in (2026-11-30, written, not yet built or run)

Founder decisions 2026-11-30 (final): a check-in is visible ONLY to photo-verified members checked in
at the same venue; everyone else sees at most an anonymous bucketed count; the venue name is never on
the Grid, a profile, the map, feed rows or pushes; free for photo-verified members and not counted
against the weekly session cap.

A check-in is a short-lived attachment to a LIVE session, never a new public signal (V141
`tonight_venue_check_ins`, one row per session, no venue column on `tonight_sessions`).

- **Who:** a participant of a live session (`active`, not paused; a planned session that hasn't started
  can't), photo-verified (`TONIGHT_CHECK_IN_VERIFICATION_REQUIRED` 403), not risk-restricted
  (`RISK_RESTRICTED`), not incognito (`TONIGHT_CHECK_IN_UNAVAILABLE` 409), whose OWN cell
  (`user_locations.own_geom`, from a device-reported location, never `travel` or `manual_city`, never
  the travel point) is within 1.5 km of an `active` venue (`TONIGHT_VENUE_TOO_FAR` 400,
  `TONIGHT_VENUE_NOT_FOUND` 404), reported in the last 10 minutes (`TONIGHT_CHECK_IN_LOCATION_STALE`
  409), and not at the travel-restricted risk tier the impossible-travel signal raises. Every
  participant's PUBLIC point (the cell the feed places by, which trails the device by 5 minutes after a
  move) must already be within 3 km of the venue and nobody may have an active Travel point, so the
  session is already city-placed for everyone else before the check-in exists; until then check-in and
  approval answer `TONIGHT_CHECK_IN_LOCATION_STALE` ("try again in a few minutes"). One per session
  (`TONIGHT_CHECK_IN_ALREADY_ACTIVE` 409); no live session is `TONIGHT_CHECK_IN_NO_LIVE_SESSION` 409.
- **Location heartbeat (client, T4c):** while a check-in exists, the app reports its location at least
  every 5 minutes even when it has not moved (the usual 250 m movement gate does not apply), or the
  member goes stale after 10 minutes (off the roster and the crowd) and is checked out after 30.
- **Together sessions:** the check-in starts `pending_partner`; the partner approves (same gates as
  checking in, judged on the partner personally) or declines (deleted; neutral push). Approving counts
  the visibility delay again from the approval. A pending proposal older than 15 minutes is dropped by
  the sweep with the same neutral push. Either partner can check out.
- **Visibility delay:** "15" is 10-20 minutes, "30" is 25-35 minutes (SecureRandom jitter); no
  immediate option (`INVALID_TONIGHT_CHECK_IN_DELAY`). Check-out is immediate.
- **Duration:** until the session ends, capped at 6 hours from checking in; extending a session never
  extends the cap.
- **Verified only is left alone:** checking in never changes the session's T2 `verified_only` (review
  2026-12-01: forcing it made the Grid moon badge vanish and return for unverified viewers, which
  bracketed the check-in window). The roster and the crowd are photo-verified on both sides anyway.
- **Placement:** every session whose owner's PUBLIC point is within 3 km of an `active` venue is placed
  as "Just my city" on the Tonight map and list, checked in or not, so city placement near a club says
  nothing about a check-in. Checking in also sets the session's `location_precision` to `city` for the
  rest of the session (nothing restores it), so neither the check-in nor the check-out changes how the
  session is placed. Nothing else about the venue enters a feed row.
- **"Here now"** (`POST /v1/tonight/venues/here`): the caller must hold a live check-in at that venue,
  past its own `visible_from`, be photo-verified, not incognito or restricted, have their own cell
  within 3 km by an own location reported in the last 10 minutes, and their own SESSION must pass the
  roster's own owner and presence SQL (`TonightVenuePresenceSql`: map opt-in, visible profile,
  grid-visible, travel opt-out, every participant there), so only a session the roster could list may
  read it. Rows are the other sessions checked in there past their own delay, through the feed's own SQL
  (a venue mode of the same query, every owner gate identical, plus photo-verified owner, every
  participant there by a fresh own cell) and the feed's own exclusions (`TonightRowVisibility`: blocks
  both ways, the viewer's hides, "Hide from people you know", the T2 mutual match); a couple's whole row
  drops if EITHER partner is excluded. When the caller is in a couple, the exclusions are the union of
  BOTH partners' (a phone held beside the partner never shows someone hidden from that partner). No
  distance, zone, bubble key or bubbles. Anyone else, and any
  malformed or unknown venue id, gets the same empty body (no distinct error to probe with).
- **Crowd:** `POST /v1/tonight/venues/nearby` items gain `crowd` (`"3+"`, `"10+"`, `"25+"`), only for
  photo-verified viewers who are not incognito or restricted, nothing below 3. It is anonymous and the
  SAME for every viewer: sessions checked in past their delay that the roster could list to someone
  (owner gates, every participant verified, unflagged and there by a fresh own cell), with no viewer
  exclusions and no viewer match (review 2026-12-01: a per-viewer count let a viewer hide or block a
  suspect and watch the bucket move). Each venue's bucket is a snapshot held a jittered 10-20 minutes
  (`TonightCrowdSnapshot`), so an exit moves it no sooner than an arrival does.
- **Safety (T3):** `shareVenueWithPartner` (default off, `PATCH /v1/me/tonight/check-in`) makes the
  partner's safety view say "At <venue>, <city>" instead of the area line, read live from the check-in
  row, gone the moment it ends.
- **Every end deletes the row** in the same transaction: check-out, quick exit, session end, expiry,
  decline, partner-offline end and unlink (V141 trigger on the session's status), venue closed,
  rejected or sent back to review (trigger on the venue's status), account deletion
  (`deleteTonightCheckInsOf`), and the sweep (session not live, cap passed, venue not listed, a
  participant who must be there gone past 3 km, without a usable own cell or silent for 30 minutes,
  unverified, incognito, restricted or flagged for impossible travel, stale pending). A member flagged
  for impossible travel after checking in also drops from the roster and crowd at once. The sweep runs on the Tonight maintenance tick
  under its job lock and logs counts only. A venue hard delete cascades the rows away (nothing deletes
  venues today); a pending proposal dropped by a venue change sends no push (UX only).
- **Quick exit** ends the session first (the trigger drops the check-in in the same transaction), then
  always checks out as a backstop (in a `finally`), so a check-out error can never stop the exit and an
  error ending the session never skips the check-out.
- **Limits:** `TONIGHT_CHECK_IN` 6/day plus a 30-minute cooldown between check-ins (any check-in,
  same venue included; the cooldown is checked before a daily unit is spent), `TONIGHT_VENUE_ROSTER`
  60/h, all keyed by member only and fail closed.
  Check-out and quick exit are never limited, skip the global request ceilings and need no Redis.
- **Pushes:** `tonight_check_in_proposed` and `tonight_check_in_declined`, partner only, gated like
  other partner invites, payload `{target: "tonight"}` with no venue; copy "Your partner suggested a
  change to tonight's session" / "Tonight's session is staying as it was". Members at the same venue
  are never pushed.
- **Export:** only the member's current check-in (venue name, city, times), labelled "deleted when you
  check out". Nothing logs a member id with a venue id.

Threat model (summary; mitigations above):

| Threat | Mitigation | Residual risk |
| --- | --- | --- |
| Screenshots of "Here now" | Only verified members physically there (1.5 km to check in, 3 km to read) see it, after their own delay | A co-present verified member can still screenshot who was there |
| People who know you | Blocks both ways, hides and "Hide from people you know" apply exactly as on the feed, to either partner of a couple; the crowd is the same for every viewer, so hiding or blocking someone can't test whether they are counted | Someone you know who is not on your lists and is at the same venue sees you |
| Distance cross-referencing | Roster rows carry no distance or zone; every session within 3 km of a listed venue is city-placed on the Tonight map and list, checked in or not | The Grid tile still shows the usual ~1 km cell distance (as for "Just my city") |
| Spoofed or stale location | Check-in, approval, reading and being listed or counted need an own location reported in the last 10 minutes; the sweep checks out after 30 silent minutes; the impossible-travel risk tier can't check in | A mock-location app that keeps reporting a plausible fake point can still check in from elsewhere (no device attestation yet) |
| Timing (arrival correlation) | 10-20 or 25-35 minute jittered delay; approval restarts it; no "visible now" | Long stays are still observable by co-present members |
| Hostile verified viewer | Must be there by own cell (no travel point, no typed city), 60 rosters/h, 6 check-ins/day with a 30-minute cooldown, same exclusions as the feed | A determined verified member who goes to the venue sees who is there |
| Partner | The venue reaches the partner only through the explicit safety toggle, read live | A partner who is shown it knows the venue while it lasts |
| Venue staff | The venue gets nothing: no counts below 3, no roster unless a member is checked in there | Staff with an app account at the venue are ordinary co-present members |
| Scraping | Same empty body for every non-co-present caller, venue ids only in POST bodies, limits fail closed | A ring of verified accounts at many venues could sample rosters |
| Data at rest | One row per live check-in, hard-deleted on every end, no history or audit table, no venue on sessions | A database snapshot or backup taken during a check-in shows it until rotated |
| Side channels | Pushes never name the venue; the crowd is viewer-independent, bucketed, never below 3 and a 10-20 minute snapshot; check-in waits until the session is already city-placed near the venue (public point within 3 km, no Travel) and changes neither placement nor verified-only; city placement stays after check-out | Crowd changes across buckets over a night hint at arrivals; each server instance keeps its own snapshot schedule, so a poller hitting several instances sees a little finer timing; a session that is still city-placed after leaving a club area (sticky) looks like one that checked in or chose "Just my city"; the linked partner's safety view shows the city instead of the area from check-in (a trusted party) |
| Admin insider | No admin route reads check-ins; venue close deletes them | A database operator can read live rows |

### T4c venue check-in client (2026-12-01, written, not yet built or run)

Compose in `:composeApp` (`tonight/VenuePickerSheet.kt`, `CheckInConfirmSheet.kt`, `VenueHereSheet.kt`),
state in `PlayingTonightStateHolder` (`TonightVenueState`); the server decides every rule.

- **Entry:** under the session floater, "Check in at a venue" while the viewer's session is `active`.
  A viewer who isn't photo-verified (`viewerPhotoVerified` on the feed) goes to the existing photo
  verification instead. The session DTO has no pause flag, so a paused session still shows the row and
  the server answers `TONIGHT_CHECK_IN_NO_LIVE_SESSION`.
- **Picker:** nearby venues with name, kind ("Lifestyle club", "Lifestyle bar", "Sauna club",
  "Nightclub", "Party venue"), city, the coarse distance in the viewer's unit (`distanceBucketMeters`
  through `formatDistanceForUnit`, else `distanceLabel`) and the crowd ("3+ here"); a local text filter
  (no server search); "Report closed" per venue (overflow, no confirmation, neutral thanks); "Suggest a
  venue" (name, city through `/v1/places/search` with its licence line, kinds without nightclub,
  optional website and note, "Public venues only. Private homes and house parties can't be added.";
  never coordinates or an OSM link); the response's `attribution` at the bottom.
- **Confirmation:** "Only verified members who are checked in here too will see you, from about 15
  minutes after you check in. Nobody else sees the venue: not on the Grid, your profile, the map or any
  notification. Checking out removes it straight away, and we don't keep a record." (the minutes follow
  the chosen delay); "About 15 min" (default) / "About 30 min"; together sessions add "Your partner has
  to approve this first, and the delay counts from their approval."; a session at zone precision adds "While you're here, others see your session
  at city level only, and it stays that way for the rest of tonight." Refusals are the client's own
  copy, never the server's message: location stale ("We're still updating your location. Try again in
  a few minutes.", plus "Check-in isn't available while Travel is on." when Travel is on), too far,
  verification (with a way to verify), the 30-minute gap ("You checked in recently. Try again a little later.", `TONIGHT_CHECK_IN_COOLDOWN`), the daily limit ("...Try again tomorrow."), unavailable/restricted, and neutral copy plus a
  session refetch for no live session, already checked in, venue gone and nothing to approve.
- **Floater:** "Checked in · visible here from 22:40" (local time of `visibleFrom`), then "Checked in ·
  Here now"; "Waiting for your partner" for the proposer; "Your partner suggested a check-in" with
  Decline / Approve for the partner (`needsYourApproval`). Never the venue name (shoulder-surfing): it
  appears only in the sheets. Check out is one tap, no confirmation; a failed check-out puts the
  check-in back with an error, even when the session can't be re-read either (it is never shown as
  checked out while it may not be). A second tap while a check-in, approval or decline is in flight
  sends nothing. Notices and errors never name the venue.
- **Here now:** opened from the floater; the venue name, then once the viewer's own delay has passed the
  roster through the feed's own row composable (no distance; the server sends none) or "Nobody else
  visible here yet." Read on open and on Refresh only (60 an hour). Rows open profiles like feed rows.
  Approve / Decline and check-out are here too.
- **Safety panel:** "Share the venue with my partner" (default off, `PATCH`), only while checked in and
  only with a linked partner; if the change can't reach the server, the switch goes back to what the server
  still has. The partner's view shows whatever area line the server sends, and holds screen
  protection while it names a place.
- **Screen protection:** `ScreenSecurity` (`security/ScreenSecurity.kt`, a CompositionLocal provided by
  `MainActivity`, reference-counted): the picker, the confirmation, Here now, the Tonight safety sheet and a partner's
  night that names a place hold it, so Android sets `FLAG_SECURE` while any is open. Sheets request it
  through `PynapliBottomSheet(secure = true)` BEFORE their window exists, so the bottom-sheet or dialog
  window inherits the flag. iOS, web and the desktop dev shell are no-ops. Open (needs a Mac): an iOS
  privacy cover on `sceneWillResignActive` while protection is held, so the app-switcher snapshot never
  shows a venue or the roster, and a blur while `UIScreen.isCaptured`; a browser can't block
  screenshots. Venue text fields turn autocorrect off, so club names don't enter the keyboard's learned
  suggestions.
- **Location heartbeat:** the holder turns `LocationStateHolder.setCheckInHeartbeat` on whenever the
  session holds a check-in (pending or live) or the venue picker / confirmation is open (checking in
  needs a location from the last 10 minutes, which a member sitting still would never send), and off
  on check-out, decline, session end, quick exit and sign-out (one state choke point). The screen
  re-reads the session every 15 s while a check-in is held (solo too), so a server-side end clears
  the floater and the heartbeat. Switching it on sends at once when due. While on, a fix the usual rules would skip (same cell, under 250 m)
  is still sent once 5 minutes have passed since the last send, never sooner, without moving the
  movement anchor or refreshing the Grid; `ForegroundLocationFollower` re-queues the running watch's last
  fix on a 60 s tick (a failed send is retried on the next tick). Only while the foreground watch runs
  (Android while started, the web while the tab is visible and the permission already granted, iOS once
  the Swift watch exists): no new permission prompts, no background location. A backgrounded app or a
  hidden tab sends nothing, so the member goes stale after 10 minutes and is checked out after 30;
  that is accepted (failing toward stale, never re-asserting an old place). On Android, switching Location
  off while the app is in front stops the watch and forgets the last fix (`onProviderDisabled`), so the
  heartbeat never keeps asserting the club. Known small gaps: a refresh started before a check-out can
  briefly bring the check-in back until the next 15 s read; with Tonight closed the session isn't
  re-read, so the heartbeat runs until it is; sign-out doesn't check out on the server (the member goes
  stale within 10 minutes).
- **Pushes:** `tonight_check_in_proposed` / `tonight_check_in_declined` open Playing Tonight on Android
  (deep-link map); iOS and the web have no per-kind routing in shared code (the server's `target`
  decides).
- **Clearing:** quick exit, session end and sign-out drop the check-in, the roster and the venue list;
  the roster is dropped whenever the check-in is gone.

## Implementation Checklist

- [x] SEC-7 (2026-12-12, merged in #300):
  - Proposing or approving a together session takes the partner link `FOR SHARE`, link first, then the
    session row. It refuses `TONIGHT_NO_LINKED_PARTNER` once the link has ended.
  - A partner who already has a live or proposed session refuses `TONIGHT_PARTNER_ALREADY_ACTIVE` (409,
    "Your partner already has a Playing Tonight session."). The approver's own one is
    `TONIGHT_ALREADY_ACTIVE`.
  - Unlink and blocking your partner end together sessions in the severance statement.
  - A together partner's online dot (feed and venue roster) passes the Grid's presence gate: none when
    incognito, profile-hidden, hidden while travelling or quarantined, and none if no gate is wired.

- [x] Solo and linked-together Tonight modes are distinct. (PT-1: `tonight_sessions.mode` solo|together; solo goes live immediately, together starts `proposed`.)
- [x] Linked-together session requires both approvals. (T2: approved before a planned start it waits as `scheduled`.) (PT-1: `tonight_session_participants` owner auto-approved + partner pending; session flips to `active` only when all approved. Either participant can end; decline sets `declined` with no public signal.)
- [x] Session duration and expiry. (PT-1: default 2h window 1..24, `expires_at` reset from activation; `expireStale()` sweep + reads filter `expires_at > now`.)
- [x] Grid indicator on individual tiles. (PT-2: `GridCardDto.tonightActive` hydrated per page from active sessions; subtle gold moon badge at the tile top-start — never a couple card. `tonightAvailableOnly` filter unified onto active sessions.)
- [x] Feed uses session context without creating couple accounts. (PT-3 backend: `GET /v1/tonight/feed` — one row per live session anchored on the owner with the linked partner as a mini-avatar, never a couple card. Grid-style PostGIS discovery with the same owner eligibility gates + block/hidden split; map-only opt-out via `map_visible`; zone-only location. Client list UI lands in PT-4.)
- [x] Advanced Tonight filters: `POST /v1/tonight/feed/query` filters the feed by the session owner's own orientation, swap / room / experience and boundaries (same `LifestyleFilterSql` as Grid and Swipe). Lifestyle filters need age verification (`AGE_VERIFICATION_REQUIRED`); since founder decision 2 (2026-11-26) no plan is needed for any filter. Orientation and boundaries are not age-gated. The client Filters sheet drops a gated lifestyle filter and says why. Covered by `TonightFeedServiceIntegrationTest`, `PlayingTonightStateHolderTest`.
- [x] Real map with zone bubbles (T1, 2026-11-30, written, not yet built or run): V137 per-session `location_precision` (`zone` | `city`), `bubbles` + per-row `bubbleKey` on the feed (zone centres or city points, grouped from the feed's own rows, thumbnails capped at 3, owners hiding distance list-only); client MapLibre bubble map through the G3-F seam (`BubbleMapRenderer`: Android, web DOM markers, iOS optional `IosBubbleMapFactory`), tap narrows the list, Map/List toggle, precision choice in the start sheet, canvas fallback. Tests: `TonightFeedServiceIntegrationTest` (bubble cases), `TonightMapBubblesTest`, `TonightSessionServiceIntegrationTest` (precision), `TonightMapModelTest`, `StartTonightSheetTest`, `PlayingTonightScreenTest`. Privacy fix (review 2026-11-30): city rows measured from the city point (distance, order, membership), couples list-only if either partner hides distance or is incognito; ITs for both.
- [~] Venue check-in (T4). T4a directory and T4b check-in backend written (T4b server ITs green); T4c client written 2026-12-01, not yet built or run: entry row, venue picker with suggest and report closed, confirmation sheet, floater status and partner approval, "Here now" roster, venue share toggle, `ScreenSecurity` (Android `FLAG_SECURE`), 5-minute location heartbeat. Tests: `PlayingTonightCheckInStateHolderTest`, `LocationHeartbeatTest`, `VenueCheckInSheetsTest`, `CountingScreenSecurityTest`, `TonightTimeTest`. Open: gates, emulator and browser walk, iOS capture blur (Mac).
- [x] Zone map has no precise pins. (PT-4: Compose `PlayingTonightScreen` — abstract Canvas zone map with halos sized by session count and dots jittered within their coarse `zoneKey` bucket (never precise/street-level), a draggable bottom sheet with intent pills + session rows, and a live-session floater. Opened from a Grid-header moon button as a full-screen overlay; row/message taps open the individual's profile.)
- [~] Session interactions respect individual vs together context. (PT-5 shipped the client **start-session + linked-approval flow**: `StartTonightSheet` builds a solo/together proposal — solo goes live immediately, together starts `proposed`; the map floater shows the right state per viewer — owner "waiting", pending partner "Approve/Decline", or live "End". Row/message taps open the individual's profile. Remaining for PT-6: routing a "message session" thread to both partners only in the together/session context + not auto-sharing every interaction.)
- [x] Activity labels "via Playing Tonight" where appropriate. (PT-5/PT-6 — flirts sent from the Playing Tonight surface carry `metadata.source = "playing_tonight"` on the `activity_events` row (server-normalized: only `playing_tonight` is honored, anything else → null); the recipient's Activity feed renders a "via Playing Tonight" accent chip. Client threads the source via `ProfileDetailStateHolder.openFromTonight(...)`; normal grid/swipe opens stay null.)

### PT-6 — expiry sweep + monetization surfacing (shipped 2026-06-02)

`TonightSessionExpiryWorker` (mirrors `MediaCleanupWorker`) sweeps elapsed `proposed`/`active`
sessions to `expired` every 5 minutes (reads already filter `expires_at > now`, so this is
hygiene, not correctness); wired + started/closed in `ServerDependencies`/`Application`, covered
by an `expireStale` integration test. The client surfaces the free-tier weekly cap
(`TONIGHT_WEEKLY_LIMIT_REACHED` → friendly "Upgrade for unlimited sessions" banner;
ending/declining stay ungated). Server tier caps were already enforced in PT-1.

**Notifications shipped (2026-06-03):** `NotificationKind.TONIGHT_INVITE` (high-urgency, gated by
`partnerInvitesEnabled`) is emitted to the partner when a linked-together session is **proposed**;
`NotificationKind.TONIGHT_REMINDER` (gated by `activityEnabled`) is sent to every participant ~15
minutes before expiry. The reminder uses a `tonight_sessions.reminder_sent_at` latch claimed
atomically (`FOR UPDATE SKIP LOCKED`) so it fires at most once per session across worker ticks/
instances; the existing `TonightSessionExpiryWorker` runs the scan each tick. (V61 migration.)

**Proposal is one Requests row (AC-6, plan AC-9, founder Q2, 2026-12-12):** besides the push, a together
proposal writes one Activity row for the partner, `tonight_invite` ("asked you to play tonight together", CTA
"Open Tonight"), once per session (unique on recipient + `sessionId`, V193). It is never paywalled, badges as a
partner invite, and is served only while the proposal waits on the partner: approving, declining, ending, quick
exit, lapsing, an unlink or a block removes it. A failed Activity write never blocks the proposal (logged by
exception class only). The in-app banner covers the push while the app is in front.

**Link ends -> together session ends (2026-11-11):** `JdbcProfileLinkRepository.unlinkCurrent` ends any proposed or live together session between the two in the same statement, so an unlinked pair never stays on the public feed. Solo sessions are untouched.

**Partner responses reach the proposer (2026-11-11):** approving, declining or ending a linked-together session pushes the other partner (`TONIGHT_ACCEPTED` / `TONIGHT_DECLINED` neutral / `TONIGHT_ENDED`, gated by `partnerInvitesEnabled`), and the Playing Tonight screen re-checks its own session every 15 seconds while a together session depends on the partner, with a short notice when it changes. Tonight and Psync pushes now open their own screens on Android instead of Activity.

**Partner-offline pause/end shipped (2026-06-03):** linked-together (`mode='together'`,
`status='active'`) sessions are presence-reconciled each `TonightSessionExpiryWorker` tick.
Pause is modeled as a `tonight_sessions.paused_at` timestamp (V62) — NOT a new status — so
`current()`/`end` semantics are unchanged and only DISCOVERY hides paused sessions
(`AND ts.paused_at IS NULL` added to the feed WHERE + the grid hydration/rank `tonight` EXISTS
subqueries). `TonightSessionService.reconcilePresence()` resolves the online set once via
`PresenceService.onlineUserIds(...)` and per session: all-online + paused → resume (clear
`paused_at`); any-offline + running → pause (`paused_at=now`); any-offline + paused ≥ 5-minute
grace → end (`status='ended'`). Solo sessions are never touched; a null `presenceService` is a
no-op. Covered by reconcile + feed-hiding integration tests.

**Moderated session photo — server gate shipped (2026-06-03):** the feed only surfaces a
session's `photo_media_asset_id` when its media asset is `moderation_status='approved'` AND
`processing_status='ready'` AND not deleted (a subquery in the feed SQL nulls it otherwise), so a
pending/held/rejected/deleted photo is never shown and the session "continues without photo" (Edge
Cases).

**"via Playing Tonight" activity labels** shipped 2026-06-03 — flirts from the Playing Tonight
surface tag the `activity_events` row with `metadata.source = "playing_tonight"` and the recipient's
Activity feed shows a "via Playing Tonight" chip.

**Session-photo attach shipped (2026-06-03):** `StartTonightSheet` offers an optional "Session photo"
picker sourced from the viewer's **already-approved profile photos** (`PlayingTonightStateHolder`
loads them via `listMediaAlbum("profile")`, filtered to ready+approved). The chosen
`photoMediaAssetId` flows into `propose`; the feed surfaces it (the moderation gate is satisfied
since profile photos are approved) and the feed row prefers the session photo when present. Picking
an approved photo — vs a fresh upload that manual moderation would hold past the short session
window — makes it visible immediately; a fresh-upload variant is possible future work once
auto-moderation is enabled.

Playing Tonight is now feature-complete end-to-end: session model, grid indicator, feed, zone map,
start/approval UX, expiry, monetization surfacing, notifications (invite + reminder), partner-offline
pause/end, moderated-photo gate + attach, and "via Playing Tonight" activity labels.

### PT-1 — session backend (shipped 2026-06-02)

`V60__create_tonight_sessions.sql` + `com.pynapli.server.tonight` (`TonightSessionService`/
`JdbcTonightSessionRepository`/routes). Endpoints (bearer-authed): `POST /v1/tonight/sessions`
(propose), `GET /v1/me/tonight/session` (current), `POST /v1/tonight/sessions/{id}/approve`,
`POST /v1/tonight/sessions/{id}/decline`, `DELETE /v1/tonight/sessions/{id}` (end). Free tier
capped at 3 sessions / rolling 7 days (ending/declining never gated); approve/decline/end are
transactional with a `FOR UPDATE` session lock; location is never stored on the session (feed/
map derive zone live in later slices). Covered by `TonightSessionServiceIntegrationTest`.

- [~] Safety check-in + quick exit (T3, 2026-11-30): written, not yet built or run; see above.
- [~] Looking for, plan later tonight, verified only (T2, 2026-11-30, V139): written, not yet built or run; see "T2" above. Tests: `TonightFeedServiceIntegrationTest` (match default, Everyone, mutual, together = couple, hidden partner, linked viewer, verified-only incl. bubbles, Later rows, due scheduled, empty state), `TonightSessionServiceIntegrationTest` (startsAt validation, idempotent activation, together approval before start, no refund on cancel, quick exit, lookingFor, verified owner), `GridFilterDiscoveryTest` + `GridRankCacheKeyTest` (badge and filter), `PlayingTonightStateHolderTest`, `StartTonightSheetTest`.

- [~] Venue directory (T4a, 2026-11-30, V140): written, not yet built or run; see "Venue check-in (T4)". T4b check-in and T4c client UI next.
- [~] Venue check-in backend (T4b, 2026-11-30, V141): written, not yet built or run; see "T4b venue check-in". Tests: `TonightVenueCheckInIntegrationTest`, `TonightCheckInRoutesTest`, `SafetyCheckInIntegrationTest` (venue line). T4c client UI next.

## Do Not Implement

- Do not create couple grid cards.
- Do not auto-share all session interactions with partner.
- Do not expose precise location.
- Do not allow explicit session photos/notes.
- Do not paywall ending or declining.

