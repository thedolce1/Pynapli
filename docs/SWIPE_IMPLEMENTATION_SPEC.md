# Pynapli Swipe Implementation Spec

## Purpose

This document captures how Pynapli should implement its Tinder-inspired swipe system so it stays intentional, match-gated, monetizable, smooth, and distinct from the grid.

The swipe deck is not the grid. It is not a live nearby directory. It is a curated discovery and matching engine.

Core rule:

> Swipe is for intent. Grid is for now.

Psync, Pynapli's linked-partner synchronized swipe mode, builds on this swipe system. Its session-specific rules are defined in [PSYNC_SPEC.md](PSYNC_SPEC.md).

## Product Contract

Swipe answers:

> Who should I intentionally consider?

The swipe experience should feel:

- Curated
- Smooth
- Match-based
- Slightly scarce
- Game-like but not noisy
- Lower-spam than grid
- More deliberate than browsing

Users cannot freely message from swipe unless there is a mutual match, except for the note a Pineapple Like can carry.

## Non-Negotiable UX Rules

1. Swipe cards represent one autonomous user, not a couple account.
2. Linked partners appear only as a small linked-partner module/avatar.
3. Swipe messaging requires mutual match.
4. Message-before-match is a premium exception, not the norm.
5. Swipe filters are lighter than grid filters.
6. Swipe filters can be flexible unless marked as dealbreakers.
7. Swipe must remember pending actions and handle offline/poor-network states.
8. Likes, passes, rewinds, Pineapple Like notes, and matches must be server-authoritative.
9. Card motion must feel physical and immediate.
10. The swipe deck should never feel like a dense profile questionnaire.

## Swipe Card Design

Swipe cards can show more than grid cards, but should remain restrained.

Show:

- Photo carousel
- Name
- Age, with the person's own gender mark ("34 · W", S2-4b)
- Distance or city
- Online dot (live on the top cards, S2-7; see "Live presence on the deck")
- "Playing tonight" and "New" (S2-4b)
- "Visiting" (active travel) or "Visiting 3–5 Dec" (an announced trip into the viewer's area; S2-4b)
- Linked-partner mini avatar/module, if linked
- One short bio line
- "In common": up to 3 shared-tag chips and "+N", only when something is shared (S2-4b)

Do not show:

- Full preference walls
- Large tag clouds
- Full private album state
- Exhaustive lifestyle checklist
- Compatibility score as a primary element

The card should answer:

1. Am I interested enough to Like, Pass, or Super Like?
2. Are they broadly aligned with my intent?
3. Are they linked, and can I inspect that context?

Current MVP implementation:

- Server-side hydration in `JdbcSwipeRepository` reads `profiles.bio`. The profile photo LATERAL subquery now returns both the cover thumbnail and an ordered array of up to 5 ranked profile photo media asset IDs for the carousel.
- `SwipeDtoMapper` trims the bio, drops blanks, and caps at 120 characters (one-line "short" sized); `photoUrls` is mapped through `MediaAssetUrlResolver` and capped at `MAX_VISIBLE_PHOTOS = 5` (defense in depth alongside the SQL `rn <= 5`). The legacy `tags` list is no longer sent (no client read it; S2-4b).
- The Compose card renders the bio as a single ellipsised line in the bottom gradient. The exhaustive lifestyle checklist and large tag clouds called out in "Do not show" are avoided: the card shows only shared tags, at most three.
- **Identity and In common (S2-4b).** One per-viewer query, `hydrateSwipeCardIdentity` (`JdbcSwipeCardIdentitySql`), fills the deck page (pool-served or not), Psync decks and the rewound card; nothing per viewer enters the shared pool, so its key and codec are unchanged.
  - `gender`: the person's own key, one of the five (else null), as public as on the peek.
  - `fresh`: the Grid's Fresh rule (`GridActivitySql.fresh`).
  - `tonightActive`: the Grid tile's moon badge (`TonightBadgeSql`, now shared with the Grid hydration and the Grid filter): a live or due session on the map whose owner and member are Grid-visible, a verified-only one only for a photo-verified viewer. On a Psync card only when both partners are photo-verified, and re-checked on every deck read (`PsyncDeckCoordinator`, ANDed with the snapshot) so a pause or an end drops it at once. `fresh` stays the dealt snapshot.
  - `visitingFrom` / `visitingUntil`: the soonest announced planned trip (`announcedTripSoonSql`, shared with the Grid's Visiting soon) landing within 25 km of the viewer's own cell (never a browsed city), only from someone the Grid's Visiting soon could list (Grid-visible, not incognito, visible while travelling). A fixed radius so a dealt and a rewound card agree. Never on a Psync card (the rule reads one partner's area); active-travel "Visiting" is unchanged.
  - `lifestyleTags`, `experienceLevel`, `logisticsTags`, `intents`: exactly what the profile peek returns this viewer (never boundaries). The lifestyle age gate is on write (only an age-verified member can save lifestyle terms or an experience level); the peek has no read-side gate and neither does the card. Empty in a Psync card's stored snapshot (shared by both partners); since P-4 each Psync deck read fills the target's own tags (`PsyncDeckCoordinator`, PSYNC_SPEC "Deck rules (P-4)").
  - The client computes In common with the shared `inCommonTags` against the viewer's own saved tags (Profile Hub state, passed down through `SwipeScreen`), swinger-first: swap/room/other, experience, intents, logistics; unknown lifestyle tokens dropped as on the peek. The viewer's tags are cleaned as the server cleans the card's (trimmed, blanks dropped). Since P-4 the Psync screen passes each partner's own tags too, so In common on a Psync card is per viewer.
  - The footer's merged description reads Playing tonight, New, the age with the gender in words ("34, woman"), the visiting label and "In common, …" with "N more in common".
- The photo region is a `HorizontalPager` with `userScrollEnabled = false` so the pager's own horizontal drag never competes with the like/pass drag. Tap zones on the top card route by x-fraction: tap-left (< 30%) advances to the previous photo if available, tap-right (> 70%) advances to the next, and any other tap opens the profile sheet — matching the standard tap-edges-to-advance pattern. Slim page indicator bars are overlaid at the top of the card. Non-top cards render only the cover image (no pager).
- Image prefetch (`SwipeImagePrefetchPlanner`): the top card and the one under it preload their whole carousel (up to 5 photos each, `SWIPE_FULL_CAROUSEL_CARDS = 2`), so tapping through the next card is instant too; the rest of the 6-card prefetch window preloads only its cover plus the linked-partner thumbnail.
- Verified status is hydrated from `profiles.verified_at IS NOT NULL` (the same signal as the `verifiedOnly` discovery filter) and shown as a small accent check icon next to the displayed user's name in the bottom gradient. `verified_at` and `face_photo_verified_at` are both written when a reviewer approves a selfie photo verification (TRUST_AND_SAFETY_SPEC "Photo Verification"); `age_verified_at` is the separate age check.
- Couple verified: `coupleVerified = verified && linkedPartnerUserId != null && linkedPartnerVerified` (the visible partner's `verified_at`, from the deck hydration's partner lateral), as on the Grid.

## Linked Partner Display

Every swipe card represents exactly one user.

If a user is linked:

- Show a small linked-partner avatar/module.
- Tapping it opens a lightweight partner preview.
- The primary swipe action remains on the displayed user.

Partner preview can show:

- Linked with Jamie
- Partner profile photo
- Partner active state, if allowed
- View profile

Current MVP implementation:

- Tapping the linked-partner badge on the top swipe card opens a lightweight `LinkedPartnerPreviewDialog` showing "Linked with [partner]", partner photo (or avatar fallback), and a clarifying line that swipe stays on the displayed user.
- Partner active state is hydrated server-side from `PresenceService` (a single presence call covers both target and partner user IDs per page) and shown as a small green dot with "Active now" in the dialog when the partner is online. Since S2-7 it follows the Swipe surface's presence rule (the partner is shown online only when the Swipe deck could show the partner themselves: Swipe-visible, not incognito, not hidden while travelling, not quarantined), at deal time and live; the dialog reads the deck's current value, so it updates while open.
- "View profile" routes through the existing `ProfileDetailStateHolder.openLinkedPartner` flow with `ProfileDetailActionMode.Grid`, so the partner is shown without swipe-style action buttons.
- Partner distance is deliberately not shown in the preview (location privacy).

Do not merge linked users into a couple card.

A Like never asks "solo or with their partner?" (cut 2026-11-18). Couples who want to choose
together use Psync, and each person's discovery style says whether they are looking solo, together
or socially.

## Swipe Actions

Before match:

- Like
- Pass
- Super Like / Pineapple Like, with an optional note
- Rewind, if allowed
- View linked-partner preview
- Report
- Block

After mutual match:

- Chat
- Invite linked partner
- Request/grant private album
- Move to group chat
- Unmatch
- Block/report

## Match Model

Server-authoritative action model:

```kotlin
enum class SwipeActionType {
    LIKE,
    PASS,
    SUPER_LIKE, // optional noteText; Intro Notes merged into it 2026-11-17
    REWIND
}

data class SwipeActionRequest(
    val actionId: String,
    val actorUserId: String,
    val targetUserId: String,
    val actionType: SwipeActionType,
    val noteText: String?,
    val deckSessionId: String,
    val cardToken: String
)
```

Rules:

- A match is created when compatible Like/Super Like actions are mutual.
- Pass removes the target from the deck; a solo pass recycles after 30 days (see "Ranking (S2-3)").
- Rewind reverses only the most recent eligible local/server action.
- Block always overrides match/like state.
- Unmatch removes the active match and conversation access according to safety policy (see "Unmatch").

## Unmatch (S2-1, 2026-12-01)

Tinder-like. `POST /v1/swipe/unmatch` `{ targetUserId }` → `{ unmatched: true }`; `MATCH_NOT_FOUND`
(404) when the pair has no match; rate limited (`unmatch`, 60/h); no risk gate (leaving is a safety exit).

- Either person can unmatch, from the conversation's overflow menu ("Unmatch", confirmed through
  `PynapliConfirmDialog`). The menu item shows only when the server names the match counterpart on the
  conversation (`ConversationDto.matchedUserId`), so a Grid-only chat never offers it.
- Silent: no push, no system message, no Activity row for the other person. Their inbox simply loses
  the conversation on its next fetch.
- One transaction under the swipe pair lock (`JdbcSwipeUnmatchSql`): records the pair in
  `swipe_unmatches` (V143, canonical pair + who), deletes the `matches` row (its acknowledgements,
  celebrations and undelivered side effects cascade), keeps both live decisions (writing a pass for a
  side with none), hides the pair's `swipe_like` / `pineapple_like` / `intro_note` / `match` Activity rows
  both ways and drops their undelivered Likes You side effects.
- Afterwards the pair is never dealt to each other in Swipe or Psync (the live decisions), is out of
  each other's Likes You, can't rewind toward each other or like back, and never matches again (Swipe,
  like-back and Psync resolution all check `swipe_unmatches`): an un-rewindable pass both ways.
- The conversation is hidden and closed for both, mirroring a block (`MessagingConversationGuard`):
  not listed, not openable, no sends, and no new conversation between them (also from the Grid; the
  profile's `allowGridMessages` is false for them). Messages and participant rows stay server-side, so
  a message report still captures its text.
- The Grid is not affected: they still see each other there (no block, no hide).
- A report can still be filed afterwards (the profile is still reachable; reports never required a match).
- Idempotent: a repeat, or the other person unmatching first, answers `unmatched: true`.
- Psync together matches are two 1:1 matches (one per partner, each with its own conversation). An
  unmatch ends only the viewer's own pair; the partner's match with the same person stands. Psync
  resolution skips a together match when either partner is unmatched with the target.
- Pass recycling (S2-3, founder decision: passes expire after 30 days) must never recycle an unmatched
  pair.

## Pineapple Like note (Intro Notes merged, shipped 2026-11-17)

There is no separate Intro Note action or product. A Pineapple Like (`action = pineapple_like`)
optionally carries `noteText`:

- Trimmed; blank is no note; 140 characters max (`PineappleLikeNote.MAX_LENGTH`,
  `PINEAPPLE_LIKE_NOTE_TOO_LONG`). A note on any other action is `INVALID_SWIPE_ACTION`, and so is the
  retired `intro_note` action.
- One Pineapple Like unit is spent either way, in the record transaction under the pair lock.
  **Rewinding a Pineapple Like never refunds the unit.** RT-4 (red team R7, 2026-12-08) did this for a
  noted one (the note is delivered the moment it is recorded: the target's deck, Likes You and
  Activity show it at once); SEC-4 (#20, 2026-12-11) extends it to every Pineapple Like, because the
  noteless one's push and Activity row are delivered just the same, and a refund let one unit reach
  person after person (Tinder keeps a rewound Super Like spent too). A new note to the
  same person costs another Pineapple Like; there is no per-person note cooldown (KISS, founder
  2026-12-08: the spent unit is the deterrent, and the recipient has block and the note toggle). The
  rewind response carries `pineappleRefunded` (false for every Pineapple Like, null otherwise) and the
  app shows "Your Pineapple Like was already delivered, so it stays used."
  as the deck's inline notice, drawn as neutral information rather than an error (RT-4 review).
- It is a positive swipe: matches in both orders, can be liked back from Activity, counts in Psync.
- The recipient's `Allow notes with Pineapple Likes` toggle off refuses only the note
  (`PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED`, nothing spent). The client reopens the Pineapple Like sheet
  without the note field and offers `Send without note`.
- Client: the Pineapple Like button (and the up-arrow key on wide windows) opens the Pineapple Like
  sheet with an optional note field; sending plays the same swipe-up. The swipe-up gesture sends it
  without a note.
- Legacy `intro_note` rows were converted by V92.

## Super Like / Pineapple Like

Pynapli should have a high-intent Like equivalent.

Possible names:

- Pineapple Like
- Spark
- Super Like

Behavior:

- In the recipient's Activity (Flirts) it is listed in time order like any like, with its note; it is
  not lifted above newer rows (no Activity priority is built).
- **Front of the recipient's Swipe deck, openly (S2-3b, founder decision 2026-12-02, "what would Tinder
  do": the Super Like model).** The sender chose to be seen, so nothing
  hidden is revealed. Every plan sees it, Free included. Ordinary likes still never change the deck
  (see "Ranking (S2-3)"). (`SwipeDeckPineapple`, `JdbcSwipeDeckRankSql` `pineapple_likes`,
  `SwipeDeckPlacement`.)
  - Who: a live Pineapple Like on the viewer (not rewound or retired; one sent in Travel mode only while
    its trip is active or within 24 h after it ended, exactly as for a match), looked up only among the
    rank's own candidates, so the sender passes every eligibility rule and exclusion the deck applies
    (blocks both ways, hides, contact blocks, unmatches, already swiped, status and visibility, partner
    rules) and is on the viewer's own filters and radius (rung 0). A card the ladder relaxed in is never
    a Pineapple card. A Pineapple Like never brings in anyone the viewer would not otherwise be dealt.
    A Pineapple Like sent from a Psync session is still the sender's own Pineapple Like on the
    recipient, so it badges and opens the recipient's own deck too (intended: the sender chose to be
    seen).
  - Placement: the newest Pineapple cards open each page, at most three; any other Pineapple card keeps
    its natural place, still badged. A card that is both boosted and a Pineapple card counts as a
    Pineapple card; the one-in-four Boost slots continue for the rest of the page from the deck position.
    So a boosted Pineapple card in the front three does not use a boost slot, and two boosted cards can
    fall within four positions (one in front as a Pineapple card, the next in the first boost slot).
  - Paging: recomputed on every page from live data for the ids that page ranks (no Pineapple set is
    frozen on the session). A stored-order page re-ranks only the session's stored ids, so it sees no
    new sender until the next whole-radius rank: a Pineapple Like sent mid-session by someone outside the
    stored order shows from then on. The rank returns every strict Pineapple card however deep (the
    newest 100 among rung-0 candidates per rank, served by V147 `idx_swipe_actions_target_pineapple_likes`)
    and the session's stored natural order keeps them, so later stored-order pages re-rank them too;
    dealt cards are excluded as always, so nothing is dealt twice or skipped.
  - Past the stored window: a sender whose natural place is past the stored order's 200 ids is stored
    only for the Pineapple Like, flagged (`SwipeDeckNaturalEntry.pineappleOnly`). A stored-order page
    deals a flagged id only as one of its front Pineapple cards, and never counts it toward a full page.
    Rewound, retired, past its Travel tail or not among the newest three, it is held back until the next
    whole-radius rank places it in its natural band: dealt from the stored order it would land right
    after the window, ahead of nearer people the window left out, and unbadged that would say "someone
    Pineapple-liked you and took it back".
  - Rewound: the card loses its badge and front placement from the next page on (a card already dealt
    keeps what it showed), and is dealt in its natural place.
  - The card: a gold-star "Pineapple Like" pill (announced "Sent you a Pineapple Like") and the note
    under it (three lines, ellipsis); the profile sheet opened from the card says "Sent you a Pineapple
    Like", with the note in full when there is one.
    Notes stay subject to the recipient's "Allow notes with Pineapple Likes" at send. The note is never
    logged.
  - Psync decks (the couple's shared deck): no lookup, no badge, no front placement.
- Distinct visual treatment: the gold-star pill on the card (above).
- Any Pineapple Like can carry a note; the note itself has no plan gate (see "Pineapple Like note").
  Free has Pineapple Likes only from promo or purchased units.
- Included weekly: Social 1, Select 5 (MONETIZATION_SPEC "Included allowances", V117).
- Purchased units exist in `premium_inventory` and are spent after the included ones.
- An included unit expires at its period's end, unused (use it or lose it); no rollover, downgrade or lapse removes a purchased unit.

Do not make Super Likes unlimited. Scarcity is what gives them meaning.

## Rewind

Rewind should undo the most recent eligible swipe decision.

Rules:

- Paid feature for Social and Select.
- Can undo Like, Pass, or Super Like when technically safe.
- Cannot undo after a block/report.
- Cannot undo if the target has already matched and entered a resolved state where reversal would be confusing.
- Must be server-aware, not only local UI rollback.

Current MVP implementation:

- Social and Select users can server-rewind the latest eligible Like or Pass.
- The server soft-rewinds the previous action, keeps history, and issues a fresh deck session/card token for the restored card.
- Local queued swipes can be undone before sync.
- Rewinding a Pineapple Like never refunds the inventory row it consumed (RT-4 R7 for noted ones,
  SEC-4 #20 for all: delivered when recorded).
- **Bound (S2-1, 2026-12-01):** only the viewer's single most recent
  decision (by `created_at`, rewound or not) can come back: one step, as on Tinder. It must be under
  24 hours old, never a like delivered from Psync (`psync_session_id` set, it belongs to the "liked you
  together" pair), never one with a match, a report or an unmatch, and the person must still be
  eligible. Otherwise the answer is `rewound = false` with `code = NOTHING_TO_REWIND` (200), and nothing
  older is offered instead. The client says "Only your last swipe from the past 24 hours can be
  rewound." The same bound is re-checked under the pair lock when the rewind is written.

## Likes You

Likes You is an Activity/FOMO surface, but it affects swipe.

Behavior:

- Shows users who liked the current user before the current user swipes on them.
- Free users can see counts and blurred/limited previews.
- Premium users can open and act on all Likes You profiles.
- Swiping right on a Likes You profile creates an instant match if still valid.

Pynapli should place Likes You primarily in Activity, with entry points from Swipe.

Swipe entry points (S2-6b, 2026-12-04):

- **Likes You**: a heart at the end of the quick-chip row (gold, filled, with a badge while there are
  unseen likes; outlined otherwise). It switches to the Activity tab on Flirts, where swipe likes,
  Pineapple Likes and their notes land. The count is the summary's `likeCount` (unseen `swipe_like`,
  `pineapple_like`, `intro_note`), not the Activity tab badge, which also counts album requests and
  partner invites. Content description "Likes You" / "Likes You, N new likes".
- **Boost**: the Grid header's `GridBoostControl` (same composable and `BoostStateHolder`; bolt, or the
  countdown pill while a Boost runs; "Get a Boost" opens the store's Boost row), beside the heart.
- **Layout**: both sit at the end of the chip row, not in the header. On a 360 dp phone the header's
  title and three text actions (Psync, Travel, Filters) already fill the row, and the connected QA taps
  "Travel" and "Filters" by text, so they stay text. The chips scroll under the two icon buttons.

## Boost / Super Boost

Swipe Boost is visibility acceleration.

Boost:

- Places user higher in local swipe queues for a limited time.
- Duration: 60 minutes (founder decision 2026-11-27; `BoostPolicy.DURATION`, MONETIZATION_SPEC "Boost").
- Should be available as a la carte.
- Can be included monthly in higher subscriptions.

Super Boost:

- Stronger boost during high-activity windows.
- Should be limited to subscribers or high-trust users.
- Should be priced and capped carefully.

Rules:

- Boost must respect blocks, privacy, age, safety, and recipient filters.
- Boost should not show users to people who are incompatible by hard/dealbreaker filters.
- Boost should increase impressions, not guarantee matches.
- Boost results can be reported with honest metrics: profile views, likes, matches.

Current implementation (Swipe):

- A boosted person who passes every filter, block, hidden-profile, risk, visibility and privacy
  rule, has not already been swiped by the viewer, has not been dealt earlier in the deck session,
  and is inside the viewer's radius step is brought into the candidate set however far down the
  ordinary order they sit (the rank query returns its window plus the best boosted candidates in
  the whole step), and is placed near the top of the page.
- Cap: while any unboosted card is left, boosted cards go only in the first card of every four
  deck positions (0, 4, 8, ...; counted from the deck position since S2-3, so the cap also holds
  across pages and across the relaxed append), so a page holds at most one boosted card in four whether the Boost lifted
  them or they were near anyway (`SwipeDeckBoostPlacement`). Exception: once no unboosted card is
  left, the remaining boosted ones follow rather than leaving the deck short.
- Blocked people are excluded before ranking, so a blocked boosted person never takes a slot.
- One active Boost per person (V101 partial unique index behind the activation lock; activation
  expires the person's lapsed Boosts in the same transaction).

## Passport / Travel Mode

Pynapli should include a travel discovery mode.

Behavior:

- User can select one virtual city/location at a time.
- Swipe deck uses that city context.
- Likes sent from travel mode can remain deliverable for a limited window after leaving that city.
- Users should be visibly marked as traveling or "visiting" where appropriate.
- Some regions may require additional verification before using travel mode.

### Browse a city (G3-C, founder decision 2026-11-27, Grindr Explore parity)

Anyone (Free, Social, Select) can browse a destination's Grid and Swipe deck. What stays Select is
being there: appearing to people at the destination, and reaching them.

- **Browsing is viewer-only.** `POST /v1/location/browse` (same body as Travel mode: any point,
  usually a place from the search and then nudged on the map) runs the Travel switch checks
  (`TravelLocationService.validatedPlace`: risk restriction, name lengths, coordinate range), snaps the
  point to its 0.01-degree cell, labels it from the travel directory (nearest place within ~5 km, else
  "Near <place>" within ~50 km, else the client's own label), runs the region policy and age gate on
  the cell's real country (failing closed while any region rule is set and the country is unknown),
  and returns a sealed `browseToken` (AES-GCM, bound to the viewer, 12 h) with those labels. The
  client's coordinates and names never decide anything. It writes nothing: no `travel_locations` row,
  no change to the viewer's location, presence or visibility. Every plan may start 12 a day
  (`TRAVEL_BROWSE`, `TRAVEL_BROWSE_LIMITED`).
- **G3-F: a pin may go anywhere** (founder decision 2026-11-29). Until G3-F a browse centre had to be a
  directory place; now any point is accepted. What this does and doesn't protect (privacy review
  2026-11-29): the ~1 km cell is the floor of what browsing can reveal, not a guarantee against locating anyone: a browse centre is never finer than the cell every location is already read at, so browsing can't place anyone more precisely than their own cell, and the 12-a-day cap only limits how many centres one account samples. Several accounts, or patience, can still sample more cells; no answer is ever finer than cell to cell. The exact pin is never stored or echoed. Travel mode and planned trips
  keep two points (V133): others are matched and measured against the labelled city's point (or a
  coarse 0.05-degree cell), so a trip pin on a hotel is never the hotel's cell for locals, while the
  traveller's own centre is the pin's cell (GRID "Location privacy"). Labels come from the directory,
  so a venue the member searched for never becomes the label locals see ("Let people there see I'm
  coming").
- **G3-F picker flow (Grindr Explore parity).** Search (`POST /v1/places/search`, debounced) → results
  → the live map centred on the pick → drag the map or tap a spot (the pin stays in the middle and
  settles on its ~1 km cell, with a soft circle and "People see you within about a kilometre") →
  **Browse** (primary, any plan) / **Go now** (outlined) / **Plan dates** (Select; other plans get the
  existing paywall from the server's `ENTITLEMENT_REQUIRED`) / Back. The founder scenario: in Sudbury,
  in five days at a hotel beside a club in Etobicoke: type "Xclub Etobicoke" (the search skips the
  venue word and finds Etobicoke), nudge the pin onto the hotel, Plan dates, "Let people there see
  I'm coming". Without a map (no tile URL configured, an old browser, a screen reader) picking a
  result places the pin there and the same three choices work; the map is never required.
- **Place search is provider-neutral** (`PlaceSearchProvider`). The default
  (`DirectoryPlaceSearchProvider`) searches the GeoNames travel directory: postal codes as before;
  otherwise city-name prefixes, longest first, with leftover words matching the region or country
  ("london on"), leading non-place words skipped ("Xclub Etobicoke"), and one typo forgiven
  ("sudbry"); largest first. Suggestions carry their snapped point; an id-only provider (a future
  Photon or geocoder) is resolved with `POST /v1/places/resolve`. Only the typed text and a random
  per-search UUID session token may leave the server; the text is never logged. Blocked countries are
  left out. Limits: `PLACES_SEARCH` 600/h, `PLACES_SEARCH_DAILY` 2000/day, `PLACES_RESOLVE` 120/day.
  Clients fall back to `/v1/location/travel/search` if the endpoint fails.
- **The map** is MapLibre (Native on Android and iOS, GL JS on the web) over a Protomaps basemap
  archive on our own tile host (`PYNAPLI_MAP_TILES_URL`, `pmtiles://https://.../basemap.pmtiles`,
  label fonts in `fonts/` beside it), styled by `composeApp/.../files/map/pynapli-dark-style.json`
  (PynapliColors values). No API key and no third-party map service; the map never shows or requests
  the device's location. "© OpenStreetMap contributors · Protomaps" stays visible under it (ODbL).
  Shells provide it through `ProvideDestinationMapAccess`; unset URL = search-only.
- **Grid and Swipe take `browseToken`.** The viewer's centre (and only the viewer's) becomes the
  destination cell, ahead of a Travel point, in every viewer-centre CTE (`viewerCenterGeomSql`: Grid
  rank, cache key, Visiting soon, the deck rank, its cache key, linked candidates and the swipe action
  preconditions). Distances are cell to cell from that centre, as in Travel mode. A viewer with no
  location of their own still gets `LOCATION_REQUIRED`. The cell is in the Grid cursor scope and the
  deck scope (`|browse=`), so a browse cursor never continues nearby or another place; the shared rank
  window is keyed by the cell like anyone's. A stale or foreign token is `INVALID_BROWSE_TOKEN` and the
  client falls back to nearby. Psync decks never browse. Visiting soon is never browsed (founder
  decision 2026-11-27): while browsing it still lists trips into the viewer's own area.
- **Nobody at the destination sees the browser.** Nobody else's query can read a browse centre.
  Profile views from beyond the viewer's real reach are not recorded on any plan (no Viewed Me row, no
  push), so opening a destination profile never announces the browser.
- **Reaching people there stays Select** (`DestinationReachPolicy`, server-side). On Free and Social,
  starting a direct conversation, a Spark, an album request or a like of any kind (like, Pineapple
  Like) toward someone whose effective location (their Travel point while travelling, else home) is
  farther (cell to cell) than the actor's reach from where the actor really is (their own Travel point
  while in Travel mode, else home) is refused with `DESTINATION_SELECT_REQUIRED`
  (403). Only the effective point is judged, exactly as the Grid: the Grid never reveals a
  traveller's home, and judging the home as well would let anyone far from the Travel point bisect
  the home from these answers (re-review 2026-11-29). So a local whose neighbour is away in Travel
  mode needs a tie to reach them. Passes are always allowed. The rule reads where both people
  are, never a client marker, so it can't be dropped by a modified client. It never applies to a tie
  the actor can already see (`DestinationReachSql.visibleTie`, one SQL fragment shared by the rule and
  the Swipe deck's `beyondReach`): a direct conversation in the actor's inbox (one they opened, or one
  holding a message visible to them: replies, match threads), a match, an active profile link, or a
  Visiting soon trip they announced into the actor's area. Social's Travel preview still reaches
  people where it travels, because reach is measured from the Travel point. MC-3 (M8), decided: the chat
  tie is the pair's `direct_conversations` row, so when one of the pair leaves a 1:1 that grew into a group,
  the deleted mapping takes the tie with it, even though the group (and the leaver's old messages) stays in
  the stayer's inbox. The leaver walked out; with no match, link, trip or new 1:1, a far chat, Spark or album
  request toward them needs a destination again.
- **Privacy rule (reach-tie fix, 2026-12-02): a far action is never allowed because of something the
  actor can't see, except a mutual like that matches on the spot.** Before, anything the target sent
  the actor (`activity_events`: view, Spark, like, album request) and any like from them, even a
  rewound one, was a tie, so a Free member whose far chat, Spark or like was allowed learned that the
  person had viewed, Sparked or liked them: an oracle for the paid Viewed Me / Likes You / Activity
  reveal. Now none of those is a tie, and neither is an empty conversation the target opened (or one
  whose only messages moderation holds back), which the actor's inbox doesn't show. The one exception
  is the Swipe like and Pineapple Like (`decide(allowMutualLike = true)`, `SwipeSubmitAction`): a
  target beyond reach whose LIVE like on the actor would match this like (not rewound, inside the 24 h
  Travel tail, the pair not unmatched: the match rule itself, `SwipeLiveLikeSql`) answers
  `ALLOWED_IF_MATCH`, and the like is recorded with `requireMatch`: under the pair lock it either makes
  the match or rolls back (nothing recorded, no Pineapple Like spent) and is answered as any far like
  (`DESTINATION_SELECT_REQUIRED`, counted against the cap). The same holds for every other way that
  like can fail to match (no Pineapple Like to spend, an insert that does not land), and the "notes
  off" refusal runs before the reach decision, so no answer but the match differs between a far
  person who liked the viewer and one who did not. So an allowed far like always comes with
  the match that reveals the other like anyway ("try it, match if mutual", founder decision
  2026-12-02). Like-back from Activity never consults the rule: it records only against a live like and
  makes the match in the same transaction (`likeBackTransaction`), so it is the same exception by
  construction. Chat, Sparks, album requests and profile views never get it, so a far chat or Spark to
  someone who liked, viewed or Sparked a Free member is refused. Replying to a visible Activity item is
  not a tie either: Activity reveals a plan-limited, shifting window of items (Free: the latest viewer,
  blurred older items), and no reply path is bound to one revealed item (Sparks and chats take only a
  user id), so it could not be tied to exactly what the actor sees; accepted narrowing, a Free member
  needs Select to Spark back a far person whose Spark they can see.
- **Reach = max(100 km, the actor's home sparse radius)** (G3-G, founder 2026-11-30: "include 100km+
  for rural users"). The home sparse radius (`HomeSparseRadius` / `JdbcHomeSparseRadius`) is the step
  the Grid's sparse ladder reaches for the actor AT HOME with no filters: 100 km where at least 12
  people the actor's own Grid could show them live within 100 km of their home cell
  (`user_locations.own_geom`), else 250 km where they live within 250 km, else 500 km
  (GRID_IMPLEMENTATION_SPEC "Sparse widening ladder"). So anyone a rural member's own widened home
  Grid shows them, they may contact; a town or city member stays at 100 km, a member in Travel mode
  reaches 100 km from their Travel point (Social's preview, as before), and nobody on Free or Social
  reaches past 500 km without a tie (Explore stays the way to farther cities). The Visiting soon trip
  tie keeps its 100 km area. Privacy (independent review 2026-11-30 BLOCKED a cell-only count, which
  included people who blocked or hid from the actor: twelve sock accounts could watch the 100/250 km
  flip and bisect a blocker's cell; fixed):
  - **Per actor, exactly the actor's own Grid:** the count leaves out blocks either way, the actor's
    hides and people hiding from them (contact blocks), on top of the Grid's discoverability rule, so
    the step moves only on people the actor already sees in their own Grid. Cached per (actor, cell)
    for 5 minutes.
  - **Home only:** never a Travel pin or a browse centre.
  - **Aged accounts only:** accounts under 7 days old never count, so fresh socks can't tune a step.
    A "held this home cell for 7 days" rule was also asked for; nothing records when a member arrived
    in their current cell (V134 keeps only the 5-minute public-cell delay), so it is not applied.
  - It is always a radius step, never depends on the target, and the target is still judged only by
    cell-to-cell membership of their effective public point at that step, only when discoverable,
    with constant answers for hidden targets, the refusal cap and tie exemption as before.
  - **Cost:** two GiST nearest-first scans (people at home, people travelling) that stop at the first
    12 qualifying people, so a rural cell beside a metro reads a handful of index rows.
  - **Browse cap:** a browse token caps the Grid, its count and the Swipe deck at 100 km whatever
    radius the client sends; 250 and 500 km are for a member's own home area.
  - **Told up front:** a Free or Social home Grid that shows people beyond the viewer's reach (widened
    or a picked 250/500 km) carries `contactReachMeters`, and the strip adds "Messaging people
    farther than 100 km away needs Select". Swipe does the same since S2-2 (below).
  Tests: `DestinationReachSparseIntegrationTest` (a rural Free member Sparks someone 180 km and 420 km
  away who are in their widened Grid but not someone 700 km away; a city Free member can't Spark
  someone 180 km away; a twelfth visible neighbour flips 500 to 100 km while a twelfth who blocked the
  actor, whom the actor blocked or hid, who hides from the actor, or whose account is new, never does;
  twelve incognito neighbours change nothing; a Travel-mode actor reaches 100 km),
  `GridBrowseDestinationIntegrationTest` (a 500 km browse searches 100 km), `GridServiceTest`
  (`contactReachMeters`).
- **Not a location oracle** (privacy review 2026-11-27, BLOCK fixed). Moving one's own location is
  cheap, so the answer may say no more than the Grid already does. The distance is judged only for a
  target the Grid would show (live account, visible profile, not incognito, on the Grid or Swipe,
  visible while travelling when travelling, not quarantined or terminated); for anyone else, and for
  a target with no location, the answer is constant (reachable) whatever the distance, and the
  action meets its own rules as before. The check runs after each action's block, hide, risk and
  rate-limit checks, so a target refused for another reason is refused the same way near or far.
  Far attempts are capped at 30 an hour per actor (`DESTINATION_REFUSAL`). S2-2 (2026-12-02) changed
  what the cap limits: before, once it was used up every reach-gated action toward an untied target
  (near, far or hidden alike) answered `RATE_LIMITED`, so a Free member swiping a city browse was locked
  out of every like, near ones too, after about 30 swipes. Now only a target beyond reach counts and is
  capped (past 30 an hour it answers `RATE_LIMITED` instead of `DESTINATION_SELECT_REQUIRED`); a
  target within reach, a hidden one and a tie are always allowed. Privacy trade-off, for the
  adversarial review: past the cap, near (allowed) and far (`RATE_LIMITED`) can still be told apart,
  so the cap no longer hides distance; it bounds scripted far probing. The answer itself is never more
  than the Grid's radius-step membership, which the Grid shows freely and the Swipe deck now shows up
  front (`beyondReach`); a near answer is a real like or message, which creates a tie and ends the
  probe. Applies to every reach-gated action (chat, Spark, album request, like).
  Hiding distance (`show_distance = false`) is not treated specially: those people are still in the
  Grid's radius membership, which is the same radius step. An actor with no location of their own is
  beyond reach of everyone who has one, unless a tie exists (otherwise clearing one's location would
  reach anyone).
- **Why not scope by a browse token on the action:** the action routes take only a target id, so a
  token would be optional and bypassable. The distance rule was checked against existing flows: every
  surface a Free member could contact from showed only people within 100 km of where they are, except
  the tie cases above, which are exempt. Since G3-G that no longer holds everywhere: a member can see
  people beyond their reach after picking 250 or 500 km, when narrow filters make a city Grid climb
  the ladder, and on a thin home Swipe deck (which may now relax its radius to 500 km where it never
  dealt past 100 km; S2-2 decided relaxation stops at the home sparse radius, see below).
  Those cards behave like browsed ones: Select (or a tie) to start contact. Accepted narrowing: a Free member can no longer start a new
  chat with someone far away they reached outside discovery (an old favourite who moved, a shared
  profile link) unless one of the ties holds.
- Select keeps full Travel mode unchanged (being seen there, "Traveling here", planned trips, the
  24 h like window) and can also browse; Select is never refused by the reach rule.
- Tests: `GridBrowseDestinationIntegrationTest` (incl. Visiting soon), `SwipeBrowseDestinationIntegrationTest`,
  `DestinationReachIntegrationTest` (incl. an incognito target answering the same at 50 and 500 km, the
  far-only refusal cap that never blocks a near target (S2-2), an actor without a location, a traveller's home never
  changing the answer), `DestinationBrowseServiceTest`
  (the route, a dropped pin browsed at its own cell, "Near <place>", no directory place, failing
  closed under a region rule, the region policy on the labelled place, the 12-a-day cap, a
  risk-restricted account), `DestinationPlaceSearchServiceTest` (venue words, region words, typos,
  session tokens, blocked countries, id-only providers, limits, routes), `TravelLocationServiceTest`
  (stored at the cell centre); client `BrowseCityStateHolderTest`, `SwipeBrowseCityTest`,
  `DestinationMapPickerStateTest`.
- G3-F unverified (no build or device run in the slice): the Android MapView inside the sheet's
  scroll, the web DOM map tracking the sheet, and the iOS Swift side (iosApp/README.md "Destination
  map", needs a Mac).
- **Reach honesty on Swipe (S2-2, 2026-12-02).** Mirrors the Grid's
  G3-G line:
  - **The deck says the reach.** `SwipeDeckResponseDto.contactReachMeters` is the viewer's own reach
    from `DestinationReachPolicy.contactReachMetersFor` (the Grid's code path: Free and Social
    max(100 km, home sparse radius), 100 km in Travel mode; null on Select and on Psync decks, whose
    likes are not reach-gated). Each card carries `beyondReach`, decided by
    `DestinationReachPolicy.beyondReachAmong` with the like's rule (discoverable targets only, effective
    locations, the actor's real centre, never the browse cell) and the ties the viewer already knows (a
    conversation visible in their inbox, a match, a profile link, an announced trip), one batched query
    per page (`JdbcDestinationReachRepository.beyondAmong`, `unnest(uuid[])`). A conversation counts
    only under the inbox's visibility rule (the viewer opened it, or it holds a message visible to
    them): an empty one the target opened, or one whose only message moderation holds, would otherwise
    unlock the card and say "this person opened a chat with you" (review 2026-12-02). Since the
    reach-tie fix this is exactly the rule for chat, Sparks and album requests (the same SQL fragment).
    A far card whose person liked the viewer is still marked: a like to them is allowed only because it
    matches on the spot (the mutual-like exception above), so the mark never reveals who liked a Free
    member. Nothing about distance beyond what the card already shows; no refusal is counted.
  - **Before the swipe.** While the deck holds such cards the app shows "Liking people farther than
    100 km away needs Select" (the member's unit; "Liking people in <city> needs Select" in a browse),
    and each such card carries a small "Needs Select" pill.
  - **Try it, match if mutual (founder decision 2026-12-02).** On a beyond-reach card, Like (button,
    → key, swipe right), Pineapple Like (button, ↑ key, swipe up, the Pineapple sheet) and the profile
    sheet's Like ARE sent. If the target's like on the viewer is live, the like is recorded only with
    the match it makes (`ALLOWED_IF_MATCH`, `requireMatch`); a visible tie makes it a normal like.
    Matching is how mutual interest is learned, as on Tinder.
  - **Refusals.** Otherwise the server refuses (one code, `DESTINATION_SELECT_REQUIRED`, at home and
    in a browse; its message is place-neutral; `RATE_LIMITED` past the far-attempt cap). Reach is
    decided before the Pineapple Like spend, so a refused Pineapple Like costs nothing. The app
    re-stacks the card marked `beyondReach`, the upsell row says "Liking people this far away needs
    Select" at home or "Liking people in <city> needs Select" in a browse with "Get Select", and the
    card goes into `SwipeUiState.reachRefusedUserIds`: the next like on that card in this deck opens
    the plans at Select without a request (the card springs back), so one card never hammers the
    server. A fresh deck clears the set. `RATE_LIMITED` is read as the far cap only on a card marked
    `beyondReach` (the general swipe cap answers the same code; on such a card the upsell is a best
    guess). Pass stays free.
  - **Accepted residuals.** A like on a far card tells "they like me" apart from "untied" only by
    making the match, which reveals it anyway (matching is how mutual interest is learned, as on
    Tinder); views, Sparks and rewound likes no longer change any answer (reach-tie fix). Far attempts
    are capped at 30 an hour. Known pre-existing gap: when
    Redis is down the refusal cap's check throws, so a far attempt answers 500 instead of
    `DESTINATION_SELECT_REQUIRED` (near likes are unaffected).
  - **Relaxation stops at reach** (engineering call, decided 2026-12-01): a thin home deck of a Free or
    Social member relaxes its radius no farther than max(requested radius, contact reach), so it never
    deals people they can't like; a radius they picked beyond it stays (those cards are marked).
    Browse (100 km) and Travel decks relax as before; Select is unchanged.
  - **Rewind and like-back.** A rewound card carries `beyondReach`, so a rewound far pass upsells
    instead of a raw refusal. Like-back is never refused for reach: it never consults the rule, and
    records only against the target's live like with the match in the same transaction.
  - Tests: `SwipeReachHonestyIntegrationTest` (Free/Social/Select at the 250 km step, rural reach,
    browse, Travel, 31 far attempts never blocking a near like, relaxation stopping at reach, a rewound
    far card, a far liker's like-back, a like on a locked far card that liked the viewer recorded and
    matched, a refused far Pineapple Like spending nothing, a rewound like unlocking nothing, a
    `requireMatch` like rolling back with its unit), `DestinationReachIntegrationTest` (far-only cap, the
    batch agreeing with `requiresSelect` including on a far liker, a view, Spark, album request, Activity
    like, live like or rewound like never unlocking a far chat, Spark or album request, the live like
    giving only the Swipe like `ALLOWED_IF_MATCH`, visible ties (inbox thread, match, link, announced
    trip) unlocking, an empty thread the target opened not unlocking, a far conversation unlocking the
    card only when the actor can see it); client
    `SwipeReachHonestyTest` (a far like is sent; refusal upsells; a second like on the refused card
    sends nothing; the far cap on a marked card upsells instead of retrying), `SwipeCardGestureTest`
    (a marked card leaves; a refused card snaps back), `SwipeBrowseCityTest`.
- Known gaps: rewinding a pass made on a destination card re-deals it only if it is still in reach of
  the viewer's real centre; opening Message on a destination profile lands in the conversation screen
  with the server's Select message (the profile's Spark, album request and first-message composer
  show the "Message people in <place> with Select" upgrade instead).

Recommended TTL:

- Likes sent while traveling remain visible for up to 24 hours after switching location. (This was once described as mirroring Tinder's Passport behavior; that could not be confirmed as of 2026-11-18, so treat it as Pynapli's own rule.)

## Discovery Settings

Swipe filters should be lighter than grid filters.

Base settings:

- Age range
- Distance
- Gender/orientation preferences
- Singles / linked people / everyone
- Dating solo / together / social
- Verified only
- Has photos
- Travel location

### Dealbreakers

Borrow Tinder's dealbreaker pattern.

Each major preference can be:

- Flexible
- Dealbreaker

Recommended dealbreakers:

- Age
- Distance
- Verified status
- Looking solo/together
- Open to singles
- Open to linked partners
- Social/events only

If flexible, the deck can expand slightly when recommendations are low. If dealbreaker, the deck must respect it.

## Recommendation Pipeline

Swipe recommendations should be a ranked deck, not pure distance order.

Pipeline:

```text
authenticated user
-> privacy/block/safety exclusions
-> discovery visibility settings
-> hard dealbreakers
-> candidate generation
-> ranking
-> diversity controls
-> deck session
-> card DTOs
```

Candidate generation inputs:

- Location radius or Passport location
- Age
- orientation/gender preferences
- solo/together/social intent
- linked-partner context
- verified status
- activity recency
- prior actions (a solo pass expires after 30 days; likes, unmatches, blocks and reports never expire)
- blocks/reports/hides

Ranking inputs, as built (S2-3; details in "Ranking (S2-3)"):

- Relaxation rung (in-filter people first)
- Activity and profile quality, as the Grid's tiers: boosted, active with an approved public photo,
  dormant or photo-less
- Verification, only with "Prefer verified" (photo-verified, couple-verified)
- Distance, as the public distance band the card shows
- A keyed per-viewer daily tiebreak (`SwipeRankingKey`, `SwipeDeckRotation`)
- Boost slots (at most one boosted card in four). Likes do not affect the order, for any plan (S2-3
  review, founder decision 2026-12-02); a Pineapple Like's disclosed front placement (S2-3b) is
  placement, not a rank key.
- Mutual intent is a filter, not a rank key ("Matches you", S2-4a).

Not built (no rank key reads them): response or like-back likelihood, shared interests or events,
good standing beyond the risk-tier exclusion, linked-partner clarity.

Ranking should avoid:

- Infinite repetition of the same profile
- Showing passed users too soon
- Over-delivering boosted profiles at the expense of relevance
- Punishing free users so hard the deck feels dead
- Rewarding spammy behavior

### Ranking (S2-3, 2026-12-02; review fixes 2026-12-02)

What the deck does (`JdbcSwipeDeckRankSql`, `SwipeDeckPlacement`, `SwipeDeckRelaxation`,
`SwipeDeckQueryAction`, `SwipeDeckNaturalOrder`):

- **Order.** Relaxation rung, then rank tier, then soft score, then the public distance band, then a
  keyed tiebreak, then the id. Every key before the tiebreak is something the card shows, so within one
  visible group the order carries no information.
  - Rung: 0 for the viewer's own filters, then the ladder rung a relaxed card first passes (see "Default
    Deck / Never-Empty"). Relaxed cards say "Outside your filters".
  - Tiers are the Grid's (`GridActivitySql`, so the two surfaces agree): 0 boosted, 1 active with an
    approved public photo, 2 dormant (no activity in 30 days) or photo-less.
  - Soft score: with "Prefer verified" on, +1 for a photo-verified person and +1 more when they are
    couple-verified for this viewer (exactly the couple badge, `CoupleVerifiedFilterSql`).
  - Band: exactly the band the card's distance label shows (`pynapli_public_distance_m`: one "1 km"
    band under 2 km, whole km to 10 km, then 5, 10, 25 and 50 km steps). Someone who hides distance is
    placed by the band of a pseudo-random bucket (L-08) seeded from the viewer's cell with the
    server-only key (`SwipeRankingKey.hmacHex("hidden:<cell>")`), so the placement can't be recomputed.
  - The tiebreak is an HMAC (server-only key, `SwipeRankingKey`) of the viewer and UTC day
    (`SwipeDeckRotation`) with the candidate id, so two viewers in one cell see different orders among
    equals and a returning viewer gets a fresh order each day. The day is the deck session's, so pages
    of one deck keep one order across midnight. A Psync deck seeds from the smaller partner id.
- **Boost.** Unchanged: at most one boosted card in every four (see "Boost / Super Boost"). The slots
  count from the card's deck position, so the cap holds across pages and across the relaxed rungs.
- **Likes do not affect deck order, for any plan (S2-3 review, founder decision 2026-12-02).** Likes
  You is a paid list, so the deck must never let a Free member work out who liked them. An earlier
  draft lifted likers onto the page at keyed "liker slots"; an independent review showed that two
  sessions on one day could be diffed to enumerate the likers (the slots were absolute deck positions
  while regular cards shift as the viewer swipes, and a "once a day" rule made the next liker take the
  slot on reload). It was removed, not hardened. Now:
  - **Invariant.** Every card's sort key (rung, tier, soft score, band, keyed tiebreak, id) is a function
    of the viewer, the rotation day, the deck's own request (filters, "Prefer verified", the cell and the
    radius, which sets the hidden pseudo-band span) and that one candidate only. It does not depend on
    likes, other cards, deal history, page size, swipes or the session. So any two unboosted cards are in the same
    relative order in every session that day (page size 5 or 10, a fresh session, after swiping the
    front of the deck, a stored-order later page or a fresh rank), and a member who liked the viewer is
    placed exactly where they would be had they not (a Pineapple Like is the disclosed exception below). (A candidate's own
    visible attributes can still change during the day, such as a new photo, a verification or a Boost,
    and move that card; that is about the card, not about who liked whom.)
  - The only cards placed by position are boosted ones (Boost slots, a paid, public product); they never
    reorder the unboosted cards around them (`SwipeDeckPlacement`).
  - An ordinary liker's card is exactly like any other card (no field, no badge) and passes every filter,
    block, hide, contact block, unmatch and radius rule. Nothing about ordinary likes is read by the rank
    at all (it reads only live Pineapple Likes, S2-3b).
  - Residual: none from the order. What a Free member learns about likes is only what the app shows on
    purpose elsewhere (Activity's blurred items, a match on a mutual like).
  - **The disclosed exception (S2-3b).** A Pineapple Like puts its sender at the front of the page with
    a visible Pineapple badge and note (see "Super Like / Pineapple Like"). The sort keys are untouched
    (the Pineapple columns are never an order key), so the invariant above still holds for every card
    that is not a Pineapple card, and for ordinary likes without exception: a plain like reads nothing,
    moves nothing and marks nothing (`SwipeRankingIntegrationTest` "no signal" now seeds ordinary likes
    only and asserts no card is marked). What a Pineapple card's front placement tells the viewer is
    exactly what its badge says.
- **Pass recycling (founder decision 2026-12-01).** A solo pass older than 30 days no longer excludes
  the person (`SwipePassRecycling`); they can be dealt again, ranked like anyone else.
  - Never recycled: likes and Pineapple Likes, Psync-delivered decisions, and any pair with an unmatch,
    a block either way or a safety report either way.
  - The 30 days run from the live pass, so a rewound and re-made pass starts again.
  - The same rule is applied by the rank, the swiped check and the action eligibility checks. Recording
    a new decision on such a person retires the expired pass under the pair lock: `rewound_at` set and
    `retired_reason = 'pass_expired'` (V146), so the data export says "expired after 30 days", not
    "rewound". A pass replaced by a like-back from Activity is marked `replaced_by_like_back` the same way.
    Passes retired before V146 keep `retired_reason` NULL and so still export as "rewound". V146 adds its
    check `NOT VALID` and then validates it. S2-4c review (V152, same pattern): a real gender change
    retires the member's unanswered likes and Pineapple Likes as `gender_changed` (no refund; the data
    export says "withdrawn when you changed your gender"); their Likes You rows are hidden, undelivered
    `swipe_interest` side effects are dropped, and `JdbcMatchSideEffectLiveness` skips a claimed one
    whose like was retired that way (PROFILE_SETTINGS_SPEC "Gender change lock"). The change first
    cancels the member's live Psync sessions (as account deletion does), so likes swiped there are never
    delivered either.
  - Rewind is unchanged (24 hours, latest decision). Psync decks still exclude every live decision of
    either partner.
- **Rank caching: the deck session's stored order.** The order and scores are per viewer and day, so
  the old shared cell-keyed rank cache was bypassed (and was deleted in S2-5, which shares the
  viewer-free part of the rank instead: "Shared candidate pool (S2-5)" below). Page 1 of a deck
  session ranks the whole radius once and stores its natural order on the session
  (`swipe_deck_sessions.natural_order`, V145: up to 200 unboosted ids plus the boosted, the cell it was
  ranked from stored keyed as `SwipeRankingKey.hmacHex("cell:<cell>")` so the JSON never holds a
  location, and whether the list is complete). Later pages re-rank only the ids still left (a forced-id
  rank: every eligibility rule and filter runs again for them, as do the swiped check, blocks both ways,
  hides, contact blocks, unmatches and the session's dealt cards, and the cards carry fresh data). The
  order is deterministic per viewer and day, so a re-rank of the stored ids gives them the relative order
  a fresh rank would. The whole radius is ranked again only when the
  list runs short of a page, the viewer's cell changed, or the strict list ran thin (so the ladder can
  relax). Per viewer only, never shared; pruned with its session (`SwipeDeckPruneWorker`). The Swipe
  load test (`scripts/swipe-api-load-test.ps1`) must be rerun before this ships.
- **The Grid** shares the V95 placement functions with a public seed (the cell). That is fine there:
  likes touch neither order, so the Grid's has nothing to hide beyond what L-08 already covers.
- **Relaxation.** See "Default Deck / Never-Empty".
- Tests: `SwipeRankingIntegrationTest` (tiers, rotation, pairwise invariance of every unboosted pair
  across page sizes, sessions, swipes and stored-order pages on a mixed deck with hidden-distance members
  and a "Prefer verified" split, no signal: the same data with and without likes deals the identical
  deck, liker card equality, a mixed-deck walk that visible keys never go backwards, rung order, pass
  recycling with blocks either way and reports either way, ladder marks, Boost cap),
  `SwipeDeckPlacementTest`, `SwipeServiceTest` (ladder), client `SwipeOutsideFiltersTagTest`.
  S2-3b: `SwipePineappleFrontIntegrationTest` (newest three first, the rest badged in natural order, no
  card twice or skipped across stored-order pages; senders outside the filters or radius, blocked
  either way, hidden, unmatched or already swiped never dealt; a rewound one unbadged and in place;
  a liker past the 200-id stored window fronted, badged, on a later page; deep likers rewound
  mid-session never dealt ahead of a nearer card; a Travel-mode Pineapple Like placed within the 24 h
  tail and not after it; Psync unaffected), `SwipeDeckPineapplePlacementTest`,
  `SwipeDeckNaturalOrderTest`, client `SwipePineappleBadgeTest`, `ProfileDetailPineappleLikeTest`.

### Mutual match (S2-4a, 2026-12-03; shipped #265)

Founder decision (2026-12-03): Swipe deals "Matches you" by default, with an "Everyone" toggle, and a
member's "Who can like me" is always enforced. Code: `SwipeMutualMatch` / `SwipeMutualMatchSql`,
`MemberKindSql`, V149.

- **Member kinds** reuse Playing Tonight's (`TonightMemberKinds`: `couple`, `single_woman`,
  `single_man`, `single_other`), always derived by the server, never sent by a client:
  - the **viewer**: `couple` when they have an active link (either direction) to an active, undeleted
    partner, else their gender's kinds (`MemberKindSql.ownKinds`); no gender (only a member who has not
    yet answered the S2-4c "Pick your gender" screen) or a legacy key: no kind.
    A Psync deck's viewer is the couple. Used for the target's side of "Matches you".
  - the **viewer as a liker** (every "Who can like me" check: deck, like, Pineapple Like, rewind): a
    linked member counts as `couple` toward a target **only when their partner is shown to that target**,
    the same partner-mini gate with the roles reversed (owner = the liker, viewer = the target:
    `SwipeMutualMatchSql.partnerShownToTargetSql` over `LinkedPartnerFilterSql.visiblePartnerExists` /
    `CoupleVerifiedFilterSql.partnerShownToViewer`, not a copy: partner status, visibility, incognito and
    risk tier, blocks between the target and the partner, the target hiding the partner, the liker's
    `partner_visibility` against the target (verified only, matches only, hidden)). Otherwise they count
    as their gender's kinds. So a target's "Who can like me" can never tell them that a liker has a
    partner the liker's card hides. **Contact blocks are deliberately not read for this gate** (decided
    2026-12-03): reading the partner's contact blocks would let a couple confirm whose address a block
    names by watching which kind-restricted profiles the member is dealt, breaking the contact-block
    rule that nothing the blocker observes depends on a block. Accepted residual: a target the partner
    contact-blocks, who admits couples but not the liker's gender, can receive the liker's like and infer
    a partner they cannot see (never who). The same residual holds, more weakly, for an ordinary block or
    hide between the target and the partner (the gate reads them as the partner-mini does), which the
    liker could notice only by already knowing the target's rule. Psync: when both partners like a
    target they count as `couple` (the delivered likes name each other). A like one partner makes alone is
    never delivered (founder decision F1, PSYNC_SPEC "Resolution and notifications (P-3)").
  - a **target**, as this viewer may know them: `couple` only when their partner is shown to this
    viewer (`LinkedPartnerFilterSql.visiblePartnerExists`, the gate behind the partner mini), else their
    gender's kinds. So matching never reveals a partner hidden from the viewer.
- **"Looking for"** (`profiles.looking_for text[]`, profile editor, chips Anyone / Couples / Single women /
  Single men / Trans & non-binary; empty = anyone). **"Who can like me"** (`discovery_settings.likes_from
  text[]`, ProfileHub Privacy, same chips; empty = anyone). Both are returned only on the member's own
  `MeDto`, never on `PublicProfileDto`, `SwipeCardDto` or any other member's payload, and never logged.
- **"Who can like me"**, always (every plan, "Matches you" or "Everyone", solo and Psync, never relaxed):
  - Deck: a target whose `likes_from` is non-empty and shares no kind with the viewer's liker kinds (as
    that target may know them, above) is never dealt.
  - Like and Pineapple Like (`POST /v1/swipe/actions`): refused with `INVALID_SWIPE_TARGET`, the same
    answer as any ineligible target, before notes, inventory and reach are looked at (nothing spent). A
    pass is always allowed. The check reads the liker's kinds live, by exactly the deck's rule, so a
    stale card never answers differently from the deck. **No like-back exemption**: a target who already
    likes the viewer is refused the same way (with one, the later answers, Pineapple inventory and note
    refusal, would tell the viewer for free whether that person liked them). Answering a like from
    someone whose rule excludes you is only possible from Likes You (like-back).
  - Like-back (`POST /v1/swipe/like-back`): needs the target's live like on the viewer and never reads
    "Who can like me" (the person acted first); unchanged. With `pairSessionId` it answers a Psync couple's
    card (P-3b R1, PSYNC_SPEC "Liking back a couple (P-3b)").
  - Rewind never re-deals someone the deck would not deal: a pass, a like or a Pineapple Like toward
    someone whose rule no longer admits the viewer has nothing to rewind (`NOTHING_TO_REWIND`), whether or
    not that person likes the viewer.
  - Psync: a partner's like on a target that does not admit that partner's own kinds is not delivered
    and makes no match, unless the target already likes that partner: that is a match path (the shared like
    becomes an ordinary or together match), not an exemption to probe with. The Psync deck itself deals only
    targets that admit `couple`.
  - Accepted: likes already received are not withdrawn when someone narrows "Who can like me" (they
    stay in Likes You and can match by like-back).
  - Accepted, documented residual: the rule is the founder's "Who can like me" by kind, so a member who
    changes their own kinds can infer another member's "Who can like me" and "Looking for" kinds from
    what they are dealt and which likes are refused. Inherent to the rule; not a partner or like leak.
    Since S2-4c (2026-12-03) cycling one's **own gender** is bounded by the gender lock: one in-app
    change after the first set, then only through support (`GENDER_CHANGE_LOCKED`, every change in
    `profile_gender_changes`; PROFILE_SETTINGS_SPEC), so a member gets at most two gender views of
    anyone. **Linking and unlinking** still cycles `couple` against the gender kinds and is not bounded
    by this slice (it remains the residual).
  - **Self-describe / no gender (S2-4c, founder decision 2026-12-03, shipped #266):**
    both are gone. Gender is required, one of five; V150 cleared legacy `self_describe`, and members
    without a gender get the "Pick your gender" screen before the main app. Until they answer it (or on
    a client from before S2-4c) such a member still has no kind, and any non-empty `likes_from` or
    `looking_for` excludes them; discovery visibility is otherwise unchanged. A stale saved or sent
    `self_describe` gender filter value is dropped silently.
- **"Matches you"** (`SwipeDeckRequestDto.showEveryone = false`, the default): the target's
  `looking_for` is empty or meets the viewer's kinds, AND the viewer's `looking_for` is empty or meets the
  target's kinds. A hard filter: never relaxed, never `outsideYourFilters`, and not on the relaxation
  ladder. "Everyone" (`showEveryone = true`) drops it. `showEveryone` is part of the deck scope hash
  (appended only when true), so a cursor never crosses the toggle. Psync decks are always "Everyone"
  (their own filters say who the couple wants).
- **Empty state**: when a solo "Matches you" first page comes back empty, the server ranks once more as
  "Everyone" (a few cards, `EVERYONE_PROBE_LIMIT` = 5, so the blocked / hidden backstop can't zero it;
  same filters and ladder, blocks and hides applied) and sets `SwipeDeckResponseDto.everyoneWouldShowMore`.
  The client then says "Nobody here is looking for someone like you yet" (never "nearby": the deck may be
  Travel or a browsed city) with a "Show everyone" button, which switches the deck to "Everyone".
- **Client**: a "Show: Matches you / Everyone" control at the top of the Swipe filter sheet
  (`SwipeFilters.showEveryone`; a deck mode, not counted as an active filter, kept across the quick
  presets, saved with filter presets, NOT reset by "Clear all" (`SwipeStateHolder.clearFilters`); hidden on Psync's filter sheet, since a Psync
  deck is always "Everyone"). The Psync deck scope hash is unchanged.
- **Shared pool**: see the S2-4a rows of the classification table under "Shared candidate pool (S2-5)".
- Tests: `SwipeMutualMatchIntegrationTest` (incl. the no-oracle like test, rewind parity, the liker-side
  partner gate in both deck modes, on a like and in `selectFromSwipePool`), the S2-4a case of
  `PsyncSessionServiceIntegrationTest`, `MutualMatchProfileFieldsTest`, the S2-4a case of
  `SwipeCandidatePoolIntegrationTest`, `SwipeCandidatePoolTest`, `SwipeDeckTokenCodecTest`,
  `SwipeServiceTest`, `MutualMatchDtosTest`; client `SwipeFiltersTest`, `SwipeStateHolderTest`,
  `SwipeEmptyDeckCopyTest`, `SwipeShowEveryoneEmptyStateTest`, `ProfileHubDraftMappingTest`.

### Shared candidate pool (S2-5, 2026-12-03)

Why: since S2-3 every deck order is per viewer, so the old cross-viewer window cache could not serve it,
and at 100 concurrent viewers in one dense cell (5,000 candidates) decks were about 3x slower than with
the old shared cache. One dense rank measured about 230 ms: the radius scan (~55 ms) and the
eligibility joins (~45 ms) are the same for everyone in the cell; the per-candidate "already swiped"
probe (~70 ms) and the keyed sort (15-35 ms) are per viewer.

What (`SwipeCandidatePool`, `JdbcSwipeCandidatePoolSql`, `JdbcSwipeDeckQueryActions.rankFromPool`):

- **The pool** is, for one key, every candidate the uncached rank would consider (every rung of the
  key's ladder, not a window) with only viewer-free keys: id, rung (`relax_level`), rank tier, the
  verified half of the "Prefer verified" score, the public distance band (hidden distance: the band of
  the keyed pseudo-bucket of the cell), boosted, and "couple candidate" (verified with an active link to
  a verified partner: a viewer-free superset of the couple badge). No tiebreak, no swipes, no blocks, no
  Pineapple Likes, nothing seeded per viewer. The loader takes only the key, so no viewer input can
  reach the shared value; its SQL is the rank's own text (`deckCandidateJoinsSql`,
  `deckCandidateEligibilitySql`, `RelaxLevels` without the partner gate, the Grid tiers).
- **Per viewer, after the pool**, ONE statement (`selectFromSwipePool`) unnests the pool, anti-joins
  self, the viewer's live decisions (one scan, the rank's own `viewer_swiped`, pass recycling included:
  the unmatch, block and report probes run only for an old pass that meets a pool row, never across a
  heavy swiper's whole history) and the deck's exclusion set (hash anti-join), adds the couple half of "Prefer verified" by running
  the badge predicate for this viewer on couple candidates only, orders by (rung, tier, soft score
  desc, band, `pynapli_order_tiebreak(viewer seed, id)`, id) exactly as the uncached rank, and returns
  the first 250 unboosted and 250 boosted ids (the 200-id order window plus a 50-row margin) and the
  viewer's live Pineapple senders among the surviving rung-0 rows (the rank's own lookup and bound).
  Those ids are then re-ranked through the ordinary forced-id rank (`candidateUserIds`), so every rule
  runs again on live data and the stored natural order (V145), the Boost slots and the Pineapple
  placement (S2-3b) come out exactly as from an uncached rank. A profile hidden, deleted or banned, a
  block or a swipe within the TTL never ships. If the re-rank drops more rows than the margin covers
  while an order was longer than the window, the deck ranks uncached (counted over the whole selection,
  so a deep Pineapple sender never fills a dropped ordinary slot and stays Pineapple-only). Whether the stored order is
  complete comes from the pool order's own counts, so a dropped row never ends a deck early.
- **The uncached rank** also reads the viewer's live decisions once (`viewer_swiped`, a hash anti-join)
  instead of a correlated probe per candidate; same rows.
- **Staleness:** within the TTL a pool can miss someone who became eligible after it was read, and
  ranks by keys read then (a new Boost, a photo, a verification); the shipped cards' data and
  eligibility are always live.

Classification of every viewer-derived input of the rank:

| Input | Where it acts | Class |
|---|---|---|
| Viewer's effective cell (home, active Travel point, or browsed city) | radius scan, distances, bands, hidden pseudo-band seed | KEY (cell, hundredths of a degree, snapped by `pynapli_location_cell` exactly as the rank) |
| Snapped radius step | radius membership, hidden pseudo-band span | KEY |
| Filters (age, verified / face / age-verified only, styles, intents, lifestyle groups, boundaries, logistics, genders, orientations, has photos, has private album, "Prefer verified") | eligibility, rung, verified score | KEY (`swipePoolFilterKey`: every `DiscoveryFilters` field, sets sorted) |
| Relaxation ladder (each rung's filters and snapped radius; the radius rung is capped by the viewer's reach, which differs by plan and Travel, and the dealbreakers shape it) | `relax_level` | KEY |
| Viewer attributes read by a target's visibility rule | none in the deck SQL: no who-can-see-me, gender/orientation compatibility or viewer-age rule reads the viewer; the only viewer attributes are inside the partner gate below | n/a |
| Couple half of "Prefer verified" (partner shown to this viewer: blocks, hides, contact blocks, the owner's partner visibility vs the viewer's verification and matches) | soft score | POST-FILTER (per viewer in the pool order, on couple candidates only) |
| "Linked" / Singles, "Verified couples only", partner filters, "No single men" (the per-viewer partner gate) | eligibility | BYPASS (`isSwipePoolEligible`; same rule as `isRankCacheEligible`) |
| Self | eligibility | POST-FILTER |
| Live decisions, pass recycling (30-day pass, never with an unmatch, block or report) | eligibility | POST-FILTER (one scan) |
| Dealt in this session, blocks both ways, hides, contact blocks, unmatches | eligibility | POST-FILTER (exclusion set) |
| Keyed daily tiebreak (viewer, day) | order | POST-FILTER (per viewer order) |
| Pineapple Likes on the viewer (S2-3b) | badge, note, front placement | POST-FILTER (looked up per viewer; never in the pool) |
| S2-4a viewer kinds (`couple` or gender kinds), liker kinds (gender kinds; `couple` on Psync), whether the viewer is linked, the viewer's "Looking for", "Matches you / Everyone" | "Who can like me" (exact for an unlinked viewer; for a linked one the superset "admits their gender kinds or couples"), the target's side of "Matches you", the single-kind half of the viewer's side | KEY (`mm=` part of the canonical key: sorted kinds, sorted looking-for, blanked under Everyone, the switch, sorted liker kinds, the linked bit; four kinds, so few distinct pools) |
| S2-4a whether a linked VIEWER counts as `couple` toward a candidate (the viewer's partner shown to that candidate) | "Who can like me" for a linked viewer | POST-FILTER (the pool keeps viewer-free `admits_single` / `admits_couple` per row; `selectFromSwipePool` runs the reversed partner gate per viewer, with the viewer's partner's contact-block set, only for a linked viewer and a row whose two answers differ; the forced-id re-rank applies the exact rule, `exactLikesFromSql`, on live data) |
| S2-4a whether a linked target counts as `couple` for this viewer (partner shown to them) | the couple half of the viewer's side of "Matches you" | POST-FILTER (the pool keeps the viewer-free superset `linked` = any active link, and `single_match`; `selectFromSwipePool` runs the partner gate per viewer only for a linked row whose two answers differ; the forced-id re-rank applies the exact rule on live data) |
| Psync co-viewer (both partners' partner gate, the couple seed) | everything | BYPASS |
| Forced-id ranks (later pages from the stored order, linked-only decks) | candidate set | BYPASS (already bounded) |
| Lifestyle tags need an age-verified viewer | request gate before the rank | n/a (not in SQL) |

Travel and browse: the Grid bypasses its window for a Travel viewer; Swipe keys by the effective cell
instead, because every distance, band and seed of the rank is a function of that cell alone (a Travel
viewer and a resident of the same cell rank identically), and the reach-dependent ladder is part of the
key.

Size, TTL and Redis:

- **Size cap:** `PYNAPLI_SWIPE_POOL_MAX_ROWS` (default 20,000, 1,000 to 100,000). A larger pool is not
  kept: an oversize marker is cached for the TTL and that key ranks uncached.
- **TTL:** `PYNAPLI_SWIPE_POOL_CACHE_TTL_MS` (default 15,000, 0 to 120,000; 0 = off, the kill switch). A
  pool expires TTL after it was read from the database, wherever it is held.
- **Redis** (production, wired when Redis is present): key `swipe:pool:v3:<40 hex>` (v2 since S2-4a:
  the key gained the `mm=` part and rows gained the `linked` / `single_match` flags, codec version 2;
  v3 since the S2-4a review: the key gained the liker kinds and linked bit and rows the `admits_single` /
  `admits_couple` flags, codec version 3; row size unchanged; an older blob is refused and falls open to
  the database), the HMAC
  (`SwipeRankingKey`) of the canonical key, so no cell or filter is readable in key names; value a
  binary codec in Base64 (`SwipePoolCodec`: 14-byte header, 24 bytes a row; about 160 KB for 5,000
  candidates, 640 KB at the 20,000 cap), on its own Lettuce connection so large values never queue
  presence or nonce commands; a read waits at most 200 ms and a write is not waited for; a decoded
  per-instance copy in front (bounded, single-flight per instance, a waiter loads itself after 2 s; best
  effort across instances); any Redis error, timeout or a blob that does not decode falls open to the
  database. Without Redis an in-memory pool per instance is used.
- **Metrics:** request profile counters `swipe.pool.hit`, `.miss`, `.bypass`, `.oversize`, `.fallback`
  and spans `swipe.deck.repo.pool`, `swipe.deck.repo.poolOrder`.
- Tests: `SwipeCandidatePoolIntegrationTest` (cross-viewer equivalence both ways with different blocks,
  hides, swipes, unmatches, Pineapple Likes and partner visibility, card for card against the uncached
  deck, and no Pineapple badge crossing viewers; a dense cell of 320 candidates, past the 250-id fetch,
  so the pool statement's own order decides the window, with a deep Pineapple sender; staleness; Psync bypass; Travel keyed by the travel
  cell; oversize; Redis fail-open and two replicas sharing a pool; two ladders, two pools; a viewer who
  passed on a third of a 500-candidate cell never falls back to an uncached rank, and pass recycling
  holds), every shared-pool run asserting the pool actually served a deck,
  `SwipeCandidatePoolTest` (codec, key canonicalisation, eligibility, in-memory TTL, bound and
  single-flight), and every case of `SwipeRankingIntegrationTest` and `SwipePineappleFrontIntegrationTest`
  now runs twice, uncached and through one shared pool. Filter key sets are percent-escaped
  (`keyJoin`), so two filter sets never share a key.
- **Measured** (2026-12-03, `scripts/swipe-api-load-test.ps1`, 100 concurrent viewers, 5,000 candidates
  in one cell, one dev machine running API, Postgres and Redis; two alternating pairs against the
  S2-3b build, i.e. main before this slice): rank p50 1,089-1,139 ms -> 408-433 ms on a first deck,
  1,983-2,061 -> 460-485 ms with relaxed filters, 1,676-1,690 -> 493-499 ms with Boost; whole first-deck
  request p50 about 3.0 s -> 1.7 s, zero errors. Still above the pre-S2-3 shared window cache (first
  deck p50 about 1.3 s): the per-viewer pool statement is about 30 ms alone (EXPLAIN, a viewer with
  4,000 old passes: one hash anti-join, recycling probes only on matched rows) but 260 ms under this
  contention. Next lever, if production numbers need it: order the pool in Kotlin.

## Default Deck / Never-Empty

A fresh deck never feels dead because filters were left at defaults or the area is sparse:

1. **Default = all nearby, ranked.** With no filters, only non-negotiable exclusions apply
   (privacy/block/safety, visibility, prior actions; a solo pass expires after 30 days). Empty filter sets add no predicate.
2. **Relaxation when the pool runs low** (`SwipeDeckRelaxation`, S2-3). Below the low-water mark
   (`(limit/3).coerceAtLeast(3)`) the server walks a fixed ladder, one rung at a time, each rung
   cumulative and skipped when it changes nothing, and stops as soon as the page is full:
   1. age range widened by 3 years each side (never below 18 or above 99);
   2. widened by 6 years each side (age never drops entirely);
   3. looking-for: intents and solo / together / social styles;
   4. lifestyle: swap / room / experience groups and other lifestyle tags, boundaries, logistics;
   5. "Verified only" (and face / age verified) and Who (Linked / Singles);
   6. the radius doubled, rounded up to its step and capped (S2-2: a Free or Social viewer at home
      relaxes no farther than their contact reach; a browsed city no farther than 100 km).
   The ladder is ONE rank (S2-3 review): it filters by the widest rung, gives each person
   `relax_level`, the first rung they pass, and orders by it first, so every card of an earlier rung
   comes before any card of a later one. Every relaxed card carries `outsideYourFilters: true` and the
   app shows a small "Outside your filters" tag on it. The page is laid out once from its deck position
   (`SwipeDeckPlacement`), so the Boost cap holds across the rungs, and a boosted card from a rung
   never jumps an in-filter card.

A locked filter (dealbreaker) never relaxes at any rung, and neither do identity filters (gender,
orientation): a relaxed deck must never show people the viewer explicitly excluded. Never relaxed,
locked or not: "Verified couples only" (a trust filter, founder decision 2026-11-18), the partner
filters and "No single men", "Has photos" and "Has private album". A deck that stays small after
relaxation shows the empty-state copy rather than a silent blank. This mirrors the Grid's
widen-on-empty fallback.

## Deck Session

Swipe should operate on a server-generated deck session.

Example:

```kotlin
data class SwipeDeckResponse(
    val deckSessionId: String,
    val cards: List<SwipeCardDto>,
    val nextCursor: String?,
    val generatedAt: Instant
)

data class SwipeCardDto(
    val cardToken: String,
    val userId: String,
    val displayName: String,
    val age: Int,
    val distanceLabel: String?,
    val photoUrls: List<String>,
    val linkedPartner: LinkedPartnerPreviewDto?,
    val shortBio: String?,
    val tags: List<String>,
    val verified: Boolean,
    val online: Boolean
)
```

The card DTO carries `online` (and the partner mini's `online`), populated at deal time from the presence service through the Swipe presence gate (S2-7, below); the Compose card surfaces it as a small dot next to the displayed name (matching the Grid card's visual language).

### Live presence on the deck (S2-7, 2026-12-05)

SEC-5 (2026-12-11): watch changes are coalesced (one dealt-cards lookup a second per socket) and spend
`PRESENCE_SUBSCRIBE`; a deck deal spends `SWIPE_DECK_QUERY` (720/hour, like `GRID_QUERY`). Radius membership
of someone who hides distance is judged from their 0.05-degree block, as on the Grid.

The Grid's live dots (G3-A) on Swipe: the dots on the top cards follow people coming online and going
offline while the deck is on screen.

- **Surface.** `/v1/presence/stream` subscribe frames carry `surface` (`PresenceStreamSubscribeDto`):
  missing is the Grid (unchanged for older clients), `"swipe"` the Swipe deck, anything else is ignored.
  Each socket watches one surface; each frame replaces the socket's whole watch.
- **Swipe eligibility.** A member is live on Swipe only while the Swipe deck could show them:
  active, not deleted, profile visible, `swipe_visible`, not incognito, not hidden while travelling,
  not quarantined or terminated (`JdbcPresenceVisibility(surfaces = {SWIPE})`, the same predicate as the
  Grid's with `swipe_visible` for `grid_visible`). So a Swipe-only member (Grid off) has a live dot on
  Swipe and never through the Grid surface, and a Grid-only member none on Swipe.
- **Dealt cards only (S2-7 review).** A Swipe watch follows live only ids dealt to this viewer in the
  last 24 hours, as a card's owner or as the partner whose mini was on it (`swipe_deck_cards`
  `target_user_id` / `shown_partner_user_id`, `JdbcRecentlyDealtLookup.recentlyDealtAmong`, one batched
  read when a frame changes the watch, kept with the socket's watch), and never an unmatched pair
  (second review, `swipe_unmatches` either way): not a card's owner the viewer unmatched or was
  unmatched by, nor the partner mini on that card, nor a shown partner the viewer unmatched. (The
  single `wasRecentlyDealt`, Viewed Me from Swipe, keeps unmatched pairs: it only ever removes a view.)
- **Re-read on a long-lived socket (second review).** The answer is stamped when read and read again
  once older than 5 minutes (`SWIPE_PRESENCE_WATCH_REFRESH_MILLIS`): before the socket forwards its next
  transition, and when its snapshot worker runs (so a repeated identical frame picks up a card dealt
  since). So a card stops being live at most 5 minutes after its 24 hours or an unmatch, for at most one
  indexed query per Swipe socket per 5 minutes, none per delta (the stamp moves on a failed read too,
  which leaves nothing live). An id that leaves the live set is re-answered with the identical
  "offline" snapshot frame (so its dot doesn't stay "online"; it says nothing new: the card was dealt to
  this viewer and the frame is the one any ineligible id gets), and one that joins gets its current
  state. The route takes a `clock` and the bound, so tests move time instead of sleeping. 24 hours is the card-token acceptance window
  and the rewind bound, so every card the app can still show or act on is covered; a rewind writes a
  fresh dealt row, so a rewound card is covered too; the pruner keeps rows two days past that. Any other
  id gets the identical "offline" snapshot frame and no transitions, exactly like an ineligible member;
  no lookup or a failed one leaves nothing live. Without this a Swipe watch could follow any member id at
  any distance, including someone who turned the Grid off. Since P-4 (2026-12-06)
  the watch scope also covers the viewer's live Psync deck: ids not dealt solo are looked up in
  `PsyncPresenceWatchLookup.liveDeckAmong` (composed in `ServerDependencies.swipePresenceWatchScope`), which
  answers a card's owner, or the partner mini shown on a valid owner card, from an active or paused Psync
  session the viewer is a partner in, dealt in the last 24 hours, still valid for the couple (the deck's
  own drop check for the viewer and their co-partner: blocks, hides, reports, eligibility, "Hide from
  people you know"), not unmatched with the viewer and not hiding from them. Nothing else: an ended
  session's deck, someone else's session and solo-only rules are unchanged. Kept separate from
  `JdbcRecentlyDealtLookup`, which Viewed Me from Swipe also reads.
- **Emission.** Each transition is gated once, at emission: one read of the surfaces the member could be
  shown on (`JdbcPresenceSurfaceEligibility`, in `PresenceService` and `PresenceOfflineScanner`),
  carried with it through the broadcaster and the Redis relay (`PresenceTransition`, topic
  `presence.v2`; nothing emitted when no surface could show them). Each socket forwards only
  transitions flagged for its own surface (no eligibility query per delta per socket; an unflagged
  relayed payload fails to decode and is dropped), after the existing blocks-either-way and "Hide from
  people you know" filters. Clients receive the unchanged `PresenceDeltaDto`.
- **Snapshot.** Ids entering a Swipe watch get the same snapshot as the Grid's: every non-eligible id
  (incognito, hidden, off Swipe, never dealt, blocked, hiding) answers the identical "offline" frame,
  `lastActiveAt` is the answer minute, never real activity; at most one snapshot a second per socket.
  Switching a socket's surface answers its ids again under the new surface's rules.
- **Cap.** A Swipe watch holds at most 12 ids (`MAX_SWIPE_PRESENCE_SUBSCRIPTION`); the Grid's stays 200.
  An account may hold 10 presence sockets per replica (`MAX_PRESENCE_STREAMS_PER_USER`; the other
  streams 5), since the Grid and the Swipe deck each open one on the same path, and at most 5 watching
  each surface (`MAX_PRESENCE_STREAMS_PER_SURFACE`, second review), so the higher total never lets one
  account watch more Grid ids than before S2-7 (5 x 200). A socket counts against a surface from its
  first subscribe frame (it watches nothing before, so a Swipe socket opening never evicts a Grid one),
  moves with a surface switch, and the oldest socket of that surface closes over the cap.
- **Losing eligibility while online.** A discovery-settings write that turns `grid_visible`,
  `swipe_visible` or `visible_while_traveling` off sends, for each surface lost while the member is
  online, one ordinary "went offline" flagged for that surface only, after the offline scanner's random
  0-60 s delay (`PresenceEligibilityLossNotifier`). Account deletion likewise (second review): the
  surfaces the member is live on are read before the deletion (afterwards they are on none and the
  route ends their presence), and each gets the same delayed "offline". A member with any active
  "Hide from people you know" rule gets no deletion "offline" at all: the deletion releases those rules
  first, so the stream could no longer hold the frame back from the people they hid from (third
  review). A failed presence snapshot is retried by the socket on its own after 30 s, so a card that
  left the Swipe watch does not keep an "online" dot. Residual: turning incognito on, a quarantine, hiding
  the profile or a trip starting are not hooked; a watcher keeps the stale "online" dot until that card
  is snapshotted again (it re-enters the window, the socket reopens, or the page is refetched).
- **Residual: comparing surfaces.** A Grid socket and a Swipe socket asked about the same id can tell
  `grid_visible` from `swipe_visible`: for someone dealt to the viewer, "online" on Swipe with "offline"
  on the Grid shows they turned the Grid off. Since the review this is limited to cards dealt to the
  viewer in the last 24 hours (that the person is on Swipe is already known from the deal); for anyone
  else the Swipe socket only ever answers "offline".
- **Residual: lookup cost.** The dealt lookup runs once per subscribe frame that changes the watch (a
  repeat of the same watch reuses it until it is 5 minutes old); a client flooding different frames
  costs one indexed query per frame on its own socket, sequentially. Not throttled further.
- **Residual: quiet sockets.** The re-read is lazy: a Swipe socket that receives no transition and no
  frame keeps its last answer (nothing is forwarded on it meanwhile, so nothing leaks); a dropped id's
  "offline" arrives with the next transition or frame. Without a snapshot service nothing is re-answered
  (production always has one). Grid sockets are never re-read (every Grid-eligible id is watchable).
- **Rollout.** Deploy the server before clients ship `surface`: an older server ignores the unknown key
  (`ignoreUnknownKeys`) and would treat a Swipe watch as a Grid watch. During a rolling deploy presence
  transitions don't relay between old and new replicas (the new relay topic); deltas are convenience and
  every client resnapshots on reconnect.
- **Deal time agrees.** Dealt, rewound and Psync cards compute `online` and the partner mini's `online`
  through the same Swipe gate (`onlineSwipeUserIdsFor`), so a partner who is hidden while travelling or
  off Swipe never shows online (before S2-7 the partner mini's dot was the raw Redis answer).
- **Client.** `SwipePresenceStreamCoordinator` (started with the other realtime coordinators in
  `PynapliCommonGraph.startRealtime`, so Android, iOS, web and desktop) watches the top card and the next
  two plus their linked partners (`swipePresenceWindowIds`, at most six ids), resubscribes as the deck
  advances, and flips the owner's and the partner mini's dot in place (`SwipeStateHolder.applyPresenceDelta`).
  Its own socket: open only while the Swipe screen is composed (`SwipeStateHolder.setOnScreen`) and the
  app is visible, closed otherwise; the Grid's socket keeps its own window whatever tab shows.
- **Psync cards** (P-4): live like Swipe. `PsyncPresenceStreamCoordinator` opens its own Swipe-surface
  socket while the Psync deck is live (`PsyncStateHolder.presenceWatchedUserIds`: the same
  `swipePresenceWindowIds` window over the remaining cards, empty otherwise, which closes it) and the app
  is visible, and flips dots in place (`PsyncStateHolder.applyPresenceDelta`). Deal-time dots still go
  through the Swipe gate. Proof: `PsyncDeckRulesP4IntegrationTest`, `PsyncStateHolderTest`.
- **Not applied:** "Who can like me" (`likes_from`) is a dealing rule, not a visibility rule, and is not
  read by the presence gate (the Grid never reads it either).
- Tests: `PresenceSwipeSurfaceIntegrationTest` (surfaces, dealt-only Swipe watch, one socket switching
  Grid to Swipe to Grid; second review: unmatched pairs, a card aged past 24 h or unmatched on a live
  socket, the same frame resent after a new deal, once-per-bound and failed re-reads),
  `PresenceStreamRouteTest` (surface flags, presence socket caps, an unflagged payload through the real
  relay decoder), `PresenceEligibilityLossNotifierTest`, `ProfileServiceTest` (surfaces read before the
  settings write), `AccountLifecycleServiceTest` (deletion while online), `SwipeDealtPresenceTest`, `PsyncSessionServiceIntegrationTest`
  (Psync dots through the gate), `SwipePresenceTest`, `PresenceStreamClientTest`.

Why deck sessions matter:

- Prevent duplicate cards.
- Support rewind.
- Support offline action queueing.
- Give backend fraud/rate-limit context.
- Make recommendations reproducible enough for debugging.

## Action Queue And Offline Handling

Swipe actions should feel instant even on poor networks.

Client behavior:

- Optimistically animate card away.
- Queue action locally.
- Send action to server with a stable client-generated action ID.
- Resolve match state when server responds.
- If failure is recoverable, retry.
- If action is rejected, show subtle correction and restore or skip as appropriate.

Rules:

- Server remains authoritative.
- Action IDs are idempotency keys; retrying the same action ID with the same payload must not consume inventory or create duplicate side effects.
- Reusing an action ID with different target/action/note payload must be rejected.
- Rewind must account for queued actions.
- Do not allow unlimited offline swiping without server sync.
- Cap local unsynced actions.

Current MVP implementation:

- Pending swipe actions use stable action IDs and a 10-action cap.
- Android and iOS persist pending actions through SQLDelight `app_meta`, scoped by viewer user ID.
- Web and desktop persist them too (S2-6b): one
  `KeyValueSwipeActionQueueStore` over any string store, the same owner-keyed JSON payload on every
  platform. Web uses `sessionStorage` under the mobile key (`swipe.pending.actions.v1:<owner>`), like
  the Grid's card cache: a swipe made offline survives a reload, closing the tab forgets it, and the
  swiped person's name and photo URL never linger on a shared computer (never `localStorage`). Desktop
  (dev-only shell) uses `DesktopStorage` files under a filename-safe key (`swipe-pending-actions-v1_<owner>`;
  Windows refuses `:` in a file name). A corrupted payload is deleted and reads as an empty queue, never
  a crash.
- Restored pending targets are filtered out of a freshly loaded deck until Ktor accepts or rejects the queued action.
- iPhone process-death device QA remains open.

## Filter Persistence And Quick Chips (S2-6b, 2026-12-04)

- **Persistence**, mirroring the Grid's `GridFilterStore`: `SwipeFilterStore` keeps the solo deck's
  filters and the "Matches you / Everyone" mode on the device, in the saved-preset shape
  (`SwipeDeckRequestDto` without cursor or browse token). `AccountBoundSwipeFilterStore` writes the
  owner's id with them and restores them only for that account; a foreign, ownerless or corrupt blob
  reads as nothing saved and is deleted; a save with nobody signed in keeps nothing. Storage: `app_meta`
  key `swipe_filters_v1` on Android and iOS, `localStorage` `pynapli.swipe.filters.v1` on web, a
  `swipe-filters-v1` file on desktop. `SwipeStateHolder` restores them once, before the first deck
  query (a choice made first wins), and saves on every apply, Clear all, chip tap and deck-mode change;
  a lifestyle tag stripped by the age gate is saved stripped, so a cold start does not ask again.
  Sign-out clears them in memory and on the device (`clearFiltersForSignOut`, from the app's sign-out
  effect beside the Grid's). Psync filters are not stored.
- **Quick chips** are toggles layered on the member's own filters, not presets that replace them; their
  active states are derived from the filters (no stored "active chip"), and the "Filters (N)" count is
  the filters' own `activeCount`:
  - **Linked** toggles `linked`, keeping everything else (off also drops the Linked lock).
  - **Age** is on while an age range is set; tapping it then clears the range (and the Age lock). With no
    range set it opens the filter sheet scrolled to its Age section instead of guessing a range (the old
    fixed 30-55 suited nobody, and the member's own age is not a good centre for swingers).
  - **For You** is on while neither Linked nor Age is; tapping it clears those two and keeps the rest.
- One pure function decides a tap (`SwipeFilters.chipTap`). Tests: `SwipeFilterStoreTest`,
  `SwipeFilterPersistenceAndChipsTest`.

## Compose Swipe Implementation

`SwipeStateHolder` exposes `StateFlow` deck state; `SwipeCardStack` uses `pointerInput` drag detection
and `Animatable` offset/rotation (custom gestures, not `anchoredDraggable`).

- Render only the top card (interactive), the next card (scales and fades up with the top card's
  drag progress) and a third (image preloaded). Never render the whole deck. Key cards by person
  (`userId`) so a promoted card keeps its state and loaded photo.
- Top card (`SwipeCard`, `SwipePhysics`): follows the finger on both axes; rotation is proportional
  to horizontal drag around a pivot set by where it was grabbed (top half pivots at the bottom,
  bottom half at the top, so they turn opposite ways). Release: a fast short flick commits, a slow
  drag past the threshold (28% width, 18% height up) commits, anything else settles on a spring. A
  committed card exits along its fling direction at its fling speed (never against the decision).
  LIKE / NOPE / PINEAPPLE stamps fade in with the drag. Buttons and arrow keys play the same exit;
  Rewind brings a card back in from the side it left (`SwipeExitMemory`). Per-frame values are read
  only in `graphicsLayer`.
- Swiping up past the threshold opens the Pineapple Like sheet (optional note; spends one only on
  Send), whose Send plays the upward exit. It never spends inventory on a gesture alone.
- Haptics (`PynapliHaptics`, expect/actual): a light tick when the drag crosses a threshold in
  either direction, a firmer one on commit, a distinct pattern on a match. Android View haptics
  (follows the system touch-feedback setting), `navigator.vibrate` on the web where present, Compose
  haptics on iOS, none on the desktop dev shell.
- Photos: tap the left / right half to step through photos instantly (segmented bars at the top);
  tap the bottom info area or the expand button to open the shared profile sheet. Tags show only in
  the expanded profile.
- Keyboard on wide panes: left pass, right like, up Pineapple Like, Space / Enter open the profile.
- Empty deck (S2-6b): at most three buttons, from `emptyDeckActions`: "Show everyone" when offered,
  else "Widen filters / Widen your search" (primary); then "Try Travel mode"; then "Browse the Grid"
  (switches to the Grid tab). "Widen" comes back as the third button only when "Show everyone" leads and
  there is no Grid to offer (the header's Filters still widens). Under them, text links: "Check again",
  and "Use a Boost" (opens the Boost sheet) only while a Boost is ready to spend and none is running.
  Offline says saved swipes send on reconnect; the first load is a card-shaped placeholder.
- On wide panes the deck is a centered stage with arrow-key shortcuts (see
  [WEB_PWA_GAMEPLAN.md](WEB_PWA_GAMEPLAN.md)).

## Image Loading

Swipe is photo-heavy, so preloading matters.

Rules:

- Preload all photos (up to 5) for the top two cards.
- Preload the first photo and the partner thumbnail for the rest of a 6-card window.
- Card-sized images: the `v1-card-1080` rendition (below), not a thumbnail.
- The original is used only until a photo's card rendition is ready.

Card photos are the server-made `v1-card-1080` rendition when ready (1080 px long side, JPEG q0.82,
EXIF stripped), else the original, each with its stable cache key (`"<assetId>:v1-card-1080"` or
`"<assetId>:orig"`); the prefetch planner and the card use the DTO's keys as they are (S2-5b,
GRID_IMPLEMENTATION_SPEC "Card rendition").
- Keep image aspect ratios stable to avoid layout shift.
- Preserve photo carousel index per card while active.

## Match Creation UX

When a mutual match occurs:

- Both people get the full-screen "It's a match" moment (`MatchCelebrationScreen`, app-wide, not a
  sheet): both photos, gold title, "Send a message", "Keep swiping", success haptic; it swallows
  input so the deck underneath cannot move; Esc / back close it. Sheets render in their own window,
  so it waits (unseen, no haptic) while the chat sheet or a profile peek is open, and the wide-pane
  Swipe stage takes keyboard focus back when it closes.
- Exactly once per person per match across devices: the server records who has seen it
  (`match_celebrations`, V108; existing matches backfilled as seen). The swiper gets it from the
  swipe response; the other person from `GET /v1/matches/celebrations` on sign-in, on foreground,
  on the activity socket's `match` delta and after a reconnect. The client marks it seen with the
  idempotent `POST /v1/matches/celebrations/seen` once it is on screen.
- A Psync together match (two canonical matches for the target) is one moment with the pair
  presentation ("Maya & Alex"). Each partner's own moment is individual.
- Match alerts off: the moment is marked seen without showing. Discreet notification detail keeps
  names off it. The in-app activity banner does not repeat a match.
- If linked-partner context applies, offer Invite Partner later, not immediately unless user intent makes it natural.

Do not automatically add linked partners to match chats.

## Activity Integration

Swipe should feed Activity:

- Someone liked you
- Someone Super/Pineapple Liked you
- Someone sent a Pineapple Like with a note (the note shows on the like)
- You matched

Activity handles FOMO. Swipe should stay focused on decisions.

Current implementation note:

- Server-authoritative Swipe actions now emit Activity rows for normal Likes, Pineapple Likes (with their optional note), and mutual matches after action validation/recording succeeds.
- Match Activity is written for both matched users.
- Idempotent Swipe action retries do not create duplicate Activity rows.
- These Activity rows, the match conversation and the match push are crash-safe: see "Match side
  effects".

## Match side effects

A Swipe action, a like-back from Activity or a Psync completion that records a like or makes a
match owes follow-up work: the like in the target's Likes You, the match Activity row for both
people, the actor's match conversation in Messages, and the match push to the target.

- That work is written to `match_side_effect_outbox` (V100) in the SAME transaction as the like or
  match, so a crash between the commit and the work can never lose it.
- Fast path: the request delivers the rows straight after commit and marks them delivered; users
  see no added latency. A failure there is logged and left in the outbox; it never fails the
  request.
- Each new row is leased to the committing request for 60 seconds. `MatchSideEffectDrainWorker`
  (every 30 s, one replica at a time under `PostgresJobLock`) delivers rows whose lease has passed,
  claiming them with a lease of its own, backing off exponentially on failure (30 s doubling to an
  hour) and giving up after 12 attempts (the row stays with its error class for an operator).
  Delivered rows are pruned after 7 days.
- Every delivery step is idempotent (Activity rows are unique per pair and type, the conversation
  is get-or-create, the push carries an idempotency key), so the fast path and the drainer never
  duplicate. An unmatch deletes the match and any undelivered announcement with it.
- A MATCH effect opens the match conversation (or the P-8 Psync couple group) before it writes the
  match Activity row, so an Activity row never exists ahead of the conversation it may name.
- Opening the match conversation now reports failures (it used to swallow them) so the outbox can
  retry it. The push is still best effort: the notification service logs and drops its own write
  errors, so the outbox cannot retry a lost push.
- Proofs: `MatchSideEffectOutboxIntegrationTest` (crash before delivery, drainer delivers exactly one
  of each; fast path plus drainer never duplicates; like-back), and the Psync crash case in
  `PsyncSessionServiceIntegrationTest`.
- S2-6a like push: delivering a like's Likes You row (Swipe or Psync) also enqueues a LIKE or
  PINEAPPLE_LIKE push to the target, only when the Activity row's gate passed (no block, unmatch or
  risk hold). Skipped when the like made a match (a MATCH effect in the same batch; the drainer finds
  the match row) and re-checked at delivery by `MatchSideEffectLiveness.isLikePushLive`: the like still
  live (not rewound or retired), no match, never unmatched, no block either way, both accounts active
  and outside the quarantine / terminate tiers, the liker's profile visible; the same check runs again
  when the push is sent (`JdbcLikePushDispatchLiveness`, S2-6a review), so a push held for quiet hours
  is dropped if its like no longer holds. Throttles, copy and payload: NOTIFICATIONS_SPEC "Like pushes".
  Proofs: `SwipeLikePushIntegrationTest`, `MatchSideEffectLikePushTest`, `LikePushDispatchLivenessIntegrationTest`.

## Subscription Gating

Tiers are Free, Social and Select. The product rules (like cap, Rewind, Travel, Likes You reveal,
Pineapple Likes and Boost allowances) live in [MONETIZATION_SPEC.md](MONETIZATION_SPEC.md). In code
they are spread out: the like cap (`swipeLikeLimit`), Grid depth and Psync limits are on
`EntitlementPolicy` (`subscriptions/SubscriptionPolicy.kt`); Rewind is gated in `SwipeRewindAction`;
reach (Select) in `location/DestinationReachPolicy`; Pineapple Like and Boost allowances in the
included-allowance code (V117) and `premium_inventory`. Swipe never gates block/report, basic intent
clarity, or safety. The free tier is not "ad-supported": the ad slot and "No ads" perk were removed.

### Like cap (S2-6a, founder decision 2026-12-01; suites green, emulator QA passed)

- Free: 50 likes per 12 hours from the first counted like (MONETIZATION_SPEC "Free like cap");
  `EntitlementPolicy.swipeLikeLimit` (null = unlimited on Social and Select) and
  `EntitlementPolicy.SWIPE_LIKE_WINDOW`, read from the cached entitlement like the other limits.
- Storage: `swipe_like_windows(user_id PK, window_started_at, used)` (V156). The like is counted by a
  conditional upsert (`consumeSwipeLike`, `SwipeLikeCap.kt`) inside `recordSwipeActionTransaction`,
  right after the swipe row is inserted and before the match check: the actor's row lock serializes
  two likes racing at 49 (exactly one lands), an expired window restarts at this like, and any rollback
  (no match on a reach-conditional like, a lost race, an error) undoes the count. A replay of an
  `actionId` returns before the insert and counts nothing.
- What counts: `action = like` through `POST /v1/swipe/actions`; a like-back from Likes You
  (`POST /v1/swipe/like-back`, S2-6a review). Passes, Pineapple Likes, refused likes and Psync likes never
  count. Rewind refunds nothing.
- Like-back (S2-6a review): the cap is checked first in `SwipeService.likeBack`, before the block,
  hiding, reveal and liveness checks, so at 0 the answer is `OUT_OF_LIKES` whatever the target did.
  `likeBackTransaction` then counts the like under the pair lock BEFORE looking at the target's like (a
  rollback undoes it when there is nothing to like back), so even a race at the last like answers the
  same for a liker and a non-liker; a like-back whose like already stands counts nothing. A like-back
  on someone already matched (not unmatched) returns that match before the cap: no charge, no new
  announcement (P-3b), so an old client answering a couple's card with two calls is charged once when
  the member is together-open (the first call matched both); when not, the second call is a new
  like-back and is charged too. A couple's card (`pairSessionId`, P-3b R1) counts ONE like for the whole
  card, only when some answerable partner is not already matched or liked; the partners are read before
  the count (the cap was already checked at 0 before anything about them).
- Like-back reveal (S2-6a review): on a plan with a capped Likes You reveal (Free 1, Social 10) the
  liker must be among the rows the viewer's Activity feed reveals (`likeBackRevealsLiker`: the Flirts
  tab read through `ActivityService.listActivity`, the newest `activityRevealLimit` rows, after its
  block, contact-block and risk filters, a "liked you together" row revealing both partners). AC-2: a
  like the viewer dismissed keeps its slot and is not listed, so dismissing never makes the next liker
  answerable (ACTIVITY_SPEC "What the reveal cap applies to").
  Anyone else answers `LIKE_BACK_NOT_AVAILABLE`, the answer for someone who never liked the viewer, so
  the endpoint is no back door into the paid reveal. Select reveals everyone. Fails closed without an
  Activity feed to read. Accepted: the reveal is by position, so a liker pushed out of the revealed rows
  by a newer like between the viewer's read and their tap is refused too.
- Psync couple's likes (P-3b R2): a Swipe like or an individual like-back that matches one partner whose
  live like came from a Psync session in which the other partner also has a live like, by a member who is
  together-open, matches the other partner too in the same transaction (both Swipe pair locks, sorted),
  writes the together row, and announces the partner; that match costs no further like. Not together-open:
  only the person answered is matched and the partner's like stays in Likes You. Skipped when the member
  has a live pass on the partner, or the partner is blocked, hidden, reported, unmatched or their like
  lapsed. The response carries the partner's match as `pairMatch`. Proof: `PsyncLikeBackIntegrationTest`.
- Psync (P-3, founder decision F1): `resolveMatches` delivers only likes both partners made, and never
  counts them. A like one partner made alone is not delivered at all: no `swipe_actions` row, no Likes
  You row, no push, no match, nothing counted. (Until P-3 a lone like was delivered and counted from that
  partner's window; `deliverLonePsyncLike` and `complete(likeCapFor)` were removed.)
- Refusal: `OUT_OF_LIKES`, HTTP 409 (not 429: clients treat 429 as "retry later"), with no details:
  founder rule 2026-12-04, nothing the server sends says when or how soon the likes refill. Checked from the viewer's own window straight after
  the deck's own eligibility check (S2-6a review), before every answer that depends on what the target
  allows ("Who can like me", hiding, notes) and before the reach decision, so at 0 nothing about the
  target can be probed and a far person who liked the viewer and one who didn't get the same refusal.
  If a racing like takes the last one between that check and the
  record, a reach-conditional (ALLOWED_IF_MATCH) like answers `DESTINATION_SELECT_REQUIRED`, as any far
  like would, so even the race says nothing about who liked whom.
- DTOs: `SwipeDeckResponseDto` and `SwipeActionResponseDto` (the swipe and like-back answers) carry
  `likesRemaining` only (null: unlimited, a Psync deck, or an older server). Every action answer on a
  capped plan carries it (also for passes and replays), and so does every deck page, so the app knows
  it is at 0 without a refusal and learns when likes are back. It is never shown as a number. No reset
  time exists in any DTO or error body (`likesResetAt` was removed before release; the ITs assert the
  serialized deck, swipe and like-back answers and the `OUT_OF_LIKES` body name no reset or refill time).
- Window boundary: a window started at T is used up until T + 12 h exactly; at T + 12 h the next like
  starts a new window (the consume and the allowance both treat `started <= now - 12 h` as expired).
- App: the "You're out of likes" sheet (`SwipeOutOfLikesSheet.kt`, PynapliSheet) says only "Your likes
  refill soon. Check back in a little while, or get unlimited likes now.", with "Get unlimited likes"
  (the plans sheet) and "Keep browsing". No time, countdown or number, and no client timer.
- App lock (hold and check): the app is locked while the last `likesRemaining` it heard is 0
  (`SwipeUiState.plainLikeLocked`). A plain like then (drag, button or key) springs the card back and
  opens the sheet at once, and `SwipeStateHolder.holdLikeWhenOutOfLikes` sends that same like to the
  server once, outside the offline queue, one check at a time. Accepted (the server's window has
  reset): the like has landed, so the card leaves the deck, the sheet closes and the reported allowance
  unlocks. `OUT_OF_LIKES`: nothing changes. Offline or a server error: nothing changes and nothing is
  retried; the next attempt checks again. Any other refusal drops the lock, so the next like takes the
  normal path. Any deck page or swipe answer (a pass too) reporting likes left also unlocks. So the
  member is never stuck after a reset, and the device never decides on its own.
- An `OUT_OF_LIKES` refusal on a queued like is never retried: every queued plain like leaves the
  offline queue and its card comes back on top, while queued passes and Pineapple Likes keep flushing.
  Pass and the Pineapple Like stay available at 0. No running counter on the card.
- Tests: `SwipeLikeCapIntegrationTest`, `SwipeLikeCapReviewIntegrationTest`, `OutOfLikesErrorBodyTest`,
  `SwipeLikeCapTest`, `SwipeOutOfLikesSheetTest`, `SwipeLikeLockGestureTest`.

## Safety And Consent

Swipe safety rules:

- Block/report must be available from every card.
- Age verification can gate chat or Pineapple Like notes.
- Verified-only chat mode should be supported.
- Contact blocking should be considered for launch or early roadmap.
- Discovery off should stop showing the profile to new swipe users while preserving existing matches/chats.
- Users should control whether they appear in swipe, grid, or both.

Pynapli-specific:

- Users should choose whether they are discoverable for solo, together, or social intent.
- Linked partner visibility is user-controlled.
- Partner chat invite always requires explicit acceptance.
- Private album access is never implied by a swipe match.

## Performance Targets

Initial deck:

- First card visible quickly after app shell.
- Fetch 10-20 cards per deck page.
- Render only 2-3 cards.
- Preload images for next cards.

Gesture:

- 60fps target on modern devices.
- No network call should block card fly-out animation.
- Action submit happens after or parallel to animation.

Network:

- Optimistic action queue.
- Server authoritative reconciliation.
- Cap unsynced actions.

Load proof: `scripts/swipe-api-load-test.ps1` (run history in git).

### Stale deck sessions (S2-1, 2026-12-01)

An idle or offline user never gets stuck and never silently loses a queued swipe.

- A deck session still lasts 30 minutes for dealing and paging (its cursor is refused after that with
  `STALE_SWIPE_DECK_SESSION`). A swipe on one of its cards is accepted for
  `SwipeDeckTokenCodec.ACTION_ACCEPTANCE_WINDOW` (24 hours) after the deal: the HMAC signature and every
  binding (viewer, target, scope, session link) must still hold, the dealt card row must exist and be
  unused, and the target's eligibility is re-run at that moment (blocks both ways, hides, contact
  blocks, status / deleted, visibility, risk tier, already acted, unmatch, radius). Forged or
  mismatched tokens are refused exactly as before. Past 24 hours the answer is `STALE_SWIPE_DECK_SESSION`.
- Client (`SwipeStateHolder`): a stale cursor re-deals a fresh deck automatically; returning to the
  app with a deck dealt 25+ minutes ago marks it stale so the screen re-deals (wall clock, so device
  sleep counts). Queued swipes survive both and replay with their original tokens. Each card is swiped
  with the deck session it was dealt in (a rewound card has its own session).
- Only a swipe the server can no longer accept is dropped (`STALE_SWIPE_DECK_SESSION`,
  `INVALID_SWIPE_DECK_SESSION`, `INVALID_SWIPE_CARD_TOKEN`, `INVALID_SWIPE_TARGET`; an ended browse token
  goes back to the nearby deck). Its card is not put back, the rest of the queue keeps going, the deck is
  re-dealt once, and the user is told: "One swipe was too old to save, so we refreshed your deck." /
  "That profile isn't available any more, so your swipe wasn't saved."
- `SwipeDeckPruneWorker` (hourly, one replica via `PostgresJobLock`) deletes deck sessions generated
  more than the acceptance window plus 2 days ago, in batches (cards cascade), logging counts only
  (index `idx_swipe_deck_sessions_generated_at`, V143). Pruning never removes a session whose cards the
  server would still accept, nor the 24 hours of dealt cards the Viewed Me rule reads.

### Viewed Me from Swipe (founder decision 2026-12-01)

Opening or expanding a profile from Swipe does not record a Viewed Me row (Tinder doesn't reveal
browsing); Grid, Activity and chat opens still do. Swipe opens call `GET /v1/profiles/{id}?source=swipe`
(the card's person, and their linked partner's mini). The server honours the claim only when that
person was dealt to the viewer in the last 24 hours, or is the active linked partner of someone who was
(`JdbcRecentlyDealtLookup`); otherwise the view is recorded as before, so the parameter can never be
used to browse someone else without leaving a view, and it can never add a view.

## Implementation Checklist

- [x] Swipe card DTO; signed persisted deck sessions and card tokens; the action endpoint validates
  dealt-card state.
- [x] Like / Pass / Pineapple Like (optional note; Intro Notes merged in, V92) actions; server-authoritative match creation.
- [x] Cursor pagination continues a deck session without duplicates; the client auto-loads the next
  page below a threshold, deduping against pending actions.
- [x] Rewind is server-aware for the latest eligible Like/Pass/Pineapple Like and local queued
  actions. A rewound Pineapple Like is never refunded (RT-4 R7 for a noted one; SEC-4 #20, 2026-12-11,
  for every one), and after a noted one the sender can't note that person for 7 days after (RT-4, R7, 2026-12-08;
  `SwipeConcurrencyIntegrationTest`).
- [x] S2-1 correctness and safety (2026-12-01): stale deck recovery
  (24-hour card-token window, client re-deal keeping the queue), unmatch, like-back target rule
  (inactive / deleted / hidden / quarantined / terminated likers refused), `isSwipeActionTargetEligible`
  checks blocks itself, rewind bound (single latest decision, 24 h, never Psync-delivered), deck
  pruning worker, no Viewed Me from Swipe. Tests: `SwipeCorrectnessSafetyIntegrationTest`,
  `SwipeDeckTokenCodecTest`, `SwipeServiceTest`, `SwipeStateHolderTest`, `ConversationStateHolderTest`.
- [x] Likes You is represented in Activity.
- [x] Boost is a real lift in Swipe without violating filters: eligible boosted people inside the
  radius step are pulled onto the page, at most one boosted card in every four (see "Boost / Super
  Boost"; `SwipeBoostDeckTest`, `SwipeDeckBoostPlacementTest`).
- [x] Match side effects are crash-safe (outbox V100 + drainer; see "Match side effects").
- [x] A rewind racing the other person's like (from Swipe or like-back) ends as either a match with
  the like live or a rewound like with no match, never both (`SwipeConcurrencyIntegrationTest`).
- [x] Deck order is coarse (L-08): soft score, a whole-km cell-to-cell bucket (distance-independent
  for people who hide distance), then a tiebreak (seeded by the viewer's cell until S2-3; per viewer and
  UTC day since, see the S2-3 item); ranking starts
  at the viewer's cell centre and card distances are cell to cell. A traveller is never ranked by
  their home GPS.
- [x] Deck location privacy matches the Grid (L-09/L-10/L-14): the requested (and relaxed) radius
  is rounded up to the 2/5/10/25/50/100/250/500 km steps (250 and 500 km since G3-G; a thin home deck
  may relax its radius up to 500 km, a browsed city's deck still no farther than 100 km; above 100 km
  the pre-filter is the bounded nearest-first pool, `CoarseLocation.nearbyIdsSql`); membership is the cell-to-cell distance of the
  candidate's effective location (travel point when travelling) from the viewer's effective cell,
  after a GiST `ST_DWithin` pre-filter padded by the cell slack, so a traveller is matched only
  where they travel; the rank cache was keyed by the viewer's cell (bypassed since S2-3). The action-eligibility check and
  rewound cards use the same cell membership and cell-to-cell distance. Proofs:
  `SwipeLocationPrivacyTest` (two hidden users 300 m apart indistinguishable, 30 m attacker steps
  change nothing, a requested radius returns exactly its step, a traveller's home never leaks,
  paging cached and uncached).
- [x] Travel mode for Swipe and Grid (`travel_locations`, `TravelLocationService`; Select unlimited,
  Social one activation per 30 days); planned trips and "Visiting soon" (`travel_trips`).
- [x] Browse a city on every plan (G3-C, "Browse a city" above; shipped #245): the browse token rides
  on deck requests and queued actions, an expired token falls back to nearby (`SwipeBrowseCityTest`).
- [x] S2-2 reach honesty (shipped #259): deck `contactReachMeters`, per-card `beyondReach`, far likes
  sent and a refusal re-stacking the card with the Select upsell; reach ties only the visible ones (#261).
- [x] Dealbreakers (`SwipeDealbreakerKey`: `age`, `distance`, `verified`, `discoveryStyles`,
  `intents`, `linkedOnly`, `swap`, `room`, `experience`, `boundaries`) are hard gates and never
  relaxed; the filters sheet has a per-section lock. The locks are part of the deck scope hash, so a
  paging cursor cannot cross a change of locks.
- [x] Never-empty deck: `SwipeDeckRelaxation` relaxes soft filters when a deck is below low water
  (a ladder since S2-3, see the S2-3 item); dealbreakers, identity filters (gender/orientation) and
  "Verified couples only" stay hard.
- [x] S2-3 ranking (2026-12-02, review fixes the same day): Grid tiers,
  order by visible group (rung, tier, soft score, public band) then a keyed daily tiebreak, likes never
  touching the order (founder decision 2026-12-02; every sort key is a function of the viewer, the day
  and that one card), couple-verified in "Prefer verified", passes recycling after 30 days (V146
  `retired_reason`), the relaxation ladder as one rank with `outsideYourFilters` and the Boost cap across
  it; later pages re-rank the session's stored natural order (V145) (see "Ranking (S2-3)"). Tests:
  `SwipeRankingIntegrationTest`, `SwipeDeckPlacementTest`, `SwipeServiceTest`,
  `SwipeOutsideFiltersTagTest`.
- [x] S2-3b Pineapple Like placement (shipped #262): a live Pineapple Like deals its sender at the
  front of the recipient's deck, newest first, at most three a page, badged with the note, on the
  viewer's own filters only (never relaxed, never on Psync); V147 (see "Super Like / Pineapple Like").
- [x] S2-5 Swipe scale (2026-12-03): a shared, viewer-free candidate
  pool (cell, radius, filters, ladder; Redis, 15 s TTL, 20,000-row cap, TTL 0 = off) with each viewer's
  exclusions, keyed order, couple score and Pineapple senders applied after it and the top re-ranked
  live; the uncached swiped check as one anti-join (see "Shared candidate pool (S2-5)"). Tests:
  `SwipeCandidatePoolIntegrationTest`, `SwipeCandidatePoolTest`, the S2-3 / S2-3b ITs in both modes.
  Open: the dense-cell load test.
- [x] S2-4a mutual match (2026-12-03; shipped #265): "Looking for" and "Who can like
  me" (V149), "Matches you" by default with an "Everyone" toggle and the "Show everyone" empty state;
  "Who can like me" enforced on the deck, likes, Pineapple Likes, rewind and Psync, with no like-back
  exemption on the deck and a linked liker a couple to a target only when their partner is shown to it;
  pool key and codec v3 (see "Mutual match (S2-4a)").
- [x] S2-4c gender required (2026-12-03; shipped #266): one of five genders, no self-describe, the
  "Pick your gender" screen, the gender change lock (PROFILE_SETTINGS_SPEC).
- [x] S2-5b card-size images (2026-12-03; shipped #264): the Swipe card and the
  profile pager load a server-made `v1-card-1080` rendition (made with the Grid thumbnail by the same
  job, V148 `card_variant` / `card_ready_at`) when ready, else the original. Tests: `ThumbnailRendererTest`,
  `MediaThumbnailIntegrationTest`, `MediaImageSetCardTest`, `PsyncCardPhotoRefreshTest`.
- [x] S2-4b identity and In common on the card (2026-12-04; suites green; emulator QA passed: Playing tonight pill, gender mark, In common chips with +N): gender
  mark, "New", "Playing tonight", "Visiting <dates>", up to 3 In common chips and "+N" (see "Swipe Card
  Design"); Grid-parity Tonight and Visiting soon rules shared in SQL; the legacy `tags` list dropped.
  Tests: `SwipeCardIdentityIntegrationTest`, `PsyncCardIdentityIntegrationTest`, `SwipeCardIdentityLabelsTest`,
  `SwipeCardIdentityUiTest`, the S2-4b case of `PsyncSessionScreenTest`.
- [x] Compose stack renders only 2–3 cards; physics-based gestures; image preloading.
- [x] Tinder-grade card feel: grab-point pivot, velocity fling, fling-speed exit, next card rising,
  LIKE / NOPE / PINEAPPLE stamps, button exits, directional Rewind, threshold/commit/match haptics
  (SwipePhysicsTest, SwipeCardGestureTest). Real-device feel QA still owed.
- [x] Full-screen match moment for both people, once per person across devices (V108,
  MatchCelebrationIntegrationTest, MatchCelebrationStateHolderTest).
- [x] Swipe cards carry coupleVerified (both partners verified, partner visible), like the Grid.
- [x] Empty / offline / loading deck states with next actions (widen filters, Travel mode).
- [x] S2-6b (2026-12-04; suites green, emulator QA passed): Swipe filters persist per account on every
  platform; quick chips are toggles derived from the filters (Age opens the sheet on Age); Likes You and
  Boost entries on Swipe; empty deck adds "Browse the Grid" and a Boost suggestion; web and desktop keep
  the offline swipe queue. Tests: `SwipeFilterStoreTest`, `SwipeFilterPersistenceAndChipsTest`,
  `SwipeEmptyDeckCopyTest`, `SwipeEntryPointsTest`.
- [x] API load proof (`scripts/swipe-api-load-test.ps1`, 5,000 candidates, 100- and 500-concurrent).
- [x] Connected Android visual/gesture QA (`scripts/android-swipe-qa.ps1`) and queue QA
  (`scripts/android-swipe-queue-qa.ps1`).
- [x] S2-6a like cap and like pushes (2026-12-04; suites green, emulator QA passed; the no-refill-time
  rework is built, suites green, emulator QA passed): Free 50 likes per
  12 hours, `OUT_OF_LIKES` (no reset time sent or shown, founder rule 2026-12-04), out-of-likes sheet, LIKE / PINEAPPLE_LIKE pushes
  ("Like cap" above, NOTIFICATIONS_SPEC).
- [ ] S2-7 live presence on the deck (2026-12-05; built, three independent reviews, all suites green, emulator-verified: dot appears and clears live, Swipe-only member live on Swipe): a Swipe
  surface on the presence stream with its own eligibility (`swipe_visible`), the top three cards and
  their partners live while Swipe is on screen, deal-time dots through the same gate (see "Live presence
  on the deck"). Psync cards are live too since P-4. Privacy review fixes (2026-12-05): a
  Swipe watch is live only for cards dealt to the viewer, transitions carry their surfaces from
  emission, a 10-socket presence cap, and a settings change that drops a surface sends that surface an
  offline. Second review (2026-12-05): the dealt answer is read again every 5
  minutes and leaves out unmatched pairs, 5 presence sockets per surface, deletion while online sends
  an offline.
- [ ] Partial: offline action queue with a cap, stable action ids and SQLDelight persistence on
  Android and iOS (`SqlDelightSwipeActionQueueStore`), sessionStorage on web and files on desktop
  (`KeyValueSwipeActionQueueStore`, S2-6b); iPhone process-death QA needs a Mac.
- [x] Block/report from the card; linked-partner preview never becomes a couple card.

## Do Not Implement

- Do not allow normal free messaging from swipe before match.
- Do not make swipe filters as dense as grid filters.
- Do not show couple cards as primary swipe cards.
- Do not auto-invite linked partners into match chats.
- Do not make Super Likes unlimited.
- Do not let Boost bypass blocks, safety, age, privacy, or dealbreakers.
- Do not render the entire deck in Compose.
- Do not block swipe animation on network latency.
- Do not lose deck state on rotation/navigation.
- Do not let offline action queues grow without limit.
- Do not show users outside dealbreakers just to fill the deck.
