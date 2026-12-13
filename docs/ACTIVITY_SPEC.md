# Pynapli Activity Spec

## Purpose

Activity is Pynapli's interest inbox and FOMO engine.

It captures lightweight signals that are not full conversations yet:

- Views
- Flirts
- Swipe likes
- Matches
- Private album requests
- Partner chat invites
- Psync invites and recaps
- Playing Tonight interactions
- Repeat interest

Core rule:

> Activity is the interest inbox. Messages are conversations. Do not merge them.

## Product Role

Activity should:

- Show users that attention is happening.
- Convert passive interest into messages, matches, and subscriptions.
- Keep users returning without creating spammy notifications.
- Provide a premium reveal surface.
- Keep sensitive signals privacy-aware.

Activity should not:

- Become a second message inbox.
- Expose sensitive behavior without controls.
- Create drama between linked partners.
- Feel like surveillance.
- Use cheesy or explicit copy.

## Navigation

Activity is a primary bottom tab (Grid, Swipe, Activity, Messages; there is no Store tab, paywalls
open the store sheet, see [DESIGN_SPEC.md](DESIGN_SPEC.md)). The Likes You / Viewed You reveal
opens the store sheet on the plans. It is both an engagement and a monetization
surface.

## Ordering

Activity is ordered newest to oldest.

Reason:

- It should feel live.
- Recent interest is more actionable.
- FOMO depends on freshness.
- Old activity should feel like history, not the main experience.

## Activity Screen Structure

Compact header, tabs, the list, and upgrade/reveal rows where appropriate. Tabs on mobile: **Flirts**
(default; taps, swipe likes, Pineapple Likes, notes), **Views**, **Requests**. There is **no Matches
tab** (founder 2026-12-09): new matches live in the Messages new-matches rail and are not in the
Activity badge. The server keeps `tab=matches` valid for older clients only.

## Activity Row Design

Each row should be minimal and scannable.

Show:

- Avatar or blurred avatar
- Display name or gated label
- Action text
- Timestamp
- Distance/city if allowed
- Small linked-partner icon if linked
- Contextual CTA if allowed

Examples:

- Alex viewed you - 4 min ago
- Jamie sent a Spark - 12 min ago
- Morgan liked you in Swipe - 1 hr ago
- Taylor requested album access - Yesterday
- You matched with Sam - Yesterday
- Alex invited you to join a chat - 2 days ago

Do not use explicit or sensational copy.

Avoid:

- Alex is watching you
- Jamie wants you badly
- Taylor wants your private pics
- Things are heating up
- Your partner joined the fun

## Event Types

### Profile View

Created when one user opens another user's full profile.

Rules:

- Grid card impressions should not count as profile views.
- Swipe card appearances should not count as profile views.
- A profile opened from Swipe or from the Psync deck (a card or its partner mini) is not a view
  either. The client sends `source=swipe`, and the server believes it only for someone dealt to the
  viewer in the last 24 hours, solo or on a Psync session they take part in (`RecentlyDealtLookup`,
  AC-3). Otherwise, when both partners open the same Psync card, the target would learn that the
  couple is weighing them.
- Profile view should require intentional profile opening or equivalent full-screen view.
- Repeat views should be aggregated.
- Blocked users must be removed or hidden.
- Incognito users should not create visible view events.

Recommended retention:

- Free visible history: latest item/counts.
- Paid visible history: 7-30 days depending tier.
- Implemented (plan G2-4): every plan sees the last 7 days; the plan decides how many of those
  viewers are revealed.
- Internal fraud/safety retention can differ from product-visible retention.

### Repeat View

Created when a user views a profile multiple times within the retention window.

Rules:

- Aggregate counts as `2x`, `3x+`.
- Use a cooldown window so rapid open/close does not inflate counts.
- Do not show repeat views from users already in active chat unless deliberately designed.

Example:

- Alex viewed you 3x this week

### Flirt

A lightweight interest signal similar to Grindr's Tap.

Recommended flirt types:

- Wave: friendly/social interest
- Spark: interested
- Pineapple: lifestyle interest

Rules:

- Flirts appear in Activity, not Messages.
- Flirts can optionally create a notification.
- Flirts can be limited/rate-limited for anti-spam.
- Users can restrict who can send flirts.

Flirt controls:

- Everyone
- Verified only
- People matching my intent
- No flirts

### Swipe Like

Created when another user likes the current user in Swipe.

Rules:

- If not yet matched, appears in Likes/All.
- If the current user likes back, becomes a Match.
- Free users can see count and partial/blurred preview.
- Paid users can open and act on Likes You.

### Pineapple Like / Super Like

Created when another user sends a high-intent like.

Rules:

- Should appear more prominently than normal Like.
- Can carry an optional note (up to 140 characters), shown on the like; the note is refused, not
  the like, when the recipient turned off `Allow notes with Pineapple Likes`.
- Should be rate-limited and scarce.
- Should respect privacy, age, verification, and block settings.
- Also disclosed in the recipient's Swipe deck (S2-3b): the sender is dealt at the front, badged with
  the note (SWIPE_IMPLEMENTATION_SPEC "Super Like / Pineapple Like"). The Activity reveal rules are
  unchanged; an ordinary like still shows nowhere in Swipe.

### Pineapple Like note (formerly Intro Note)

Intro Notes merged into the Pineapple Like (2026-11-17); there is no separate `intro_note` card.
V92 converted existing ones into `pineapple_like` cards. The note (`ActivityEventDto.noteText`) is
read from the live like, so a rewound like shows none.

Rules:

- Max 140 characters.
- Appears in Activity, not Messages, until matched.
- Liking back makes the match (and its conversation), like any Pineapple Like.
- Dismissing creates no chat.

### Match

Created when compatible Likes/Super Likes are mutual.

Rules:

- Match appears in Activity and creates/updates Messages.
- Activity row CTA can be `Message`.
- Message CTA opens the existing match conversation path using server-provided match metadata.
- Match animation happens in Swipe, but the historical record lives in Activity.

### Private Album Request

Created when one user requests access to another user's private album.

Rules:

- Appears in Albums/All.
- Recipient can Grant, Deny, or Ignore.
- The Activity row shows Deny and Grant inline (AC-8, A14: the two-step `Review` expansion is gone, KISS). Tapping
  the row's avatar or name opens the requester's profile first, so the owner can see who is asking.
- Album requests should be rate-limited.
- Users can restrict album requests:
  - Everyone
  - Chats only
  - Matches only
  - Verified only
  - No requests

### Private Album Grant

Created when album access is granted.

Rules:

- Appears for recipient of access.
- Should show expiration if timed.
- Must not imply access to linked partner's album.

Example:

- Alex granted album access for 24 hours

### Album Access Expiring

Created before timed access expires.

Rules:

- Optional notification depending user settings.
- Should not be explicit.

Example:

- Alex's album access expires soon

### Partner Chat Invite

Created when a linked partner is invited into a chat.

Rules:

- Invitee receives Activity item.
- Invitee can Accept, Deny, or Ignore.
- Activity row CTA can open the invite conversation context using the server-provided conversation id.
- No silent partner adds.
- Denying should not send drama-heavy notifications.
- Invite context should show who is in the chat.

Example:

- Jamie invited you to join a chat with Alex

### Partner Link Event

Created for partner-link lifecycle events.

Events:

- Partner link request
- Partner link accepted
- Partner unlinked
- Partner visibility changed

Rules:

- Sensitive events should use neutral language.
- Unlinking should not broadcast broadly.
- Partner-link events should appear only to involved users.

### Psync Event

Created for linked-partner synchronized swipe sessions.

Events:

- Psync invite received
- Psync session started
- Psync together match
- Psync session recap
- Psync session expired

Rules:

- Psync Activity must not expose individual private swipes.
- Together matches can be visible to both linked partners.
- A like one partner made alone never reaches the target or the partner (F1, PSYNC_SPEC "Resolution and notifications (P-3)"). Solo passthrough matches from sessions before P-3 stay private by default.
- Shared Psync likes reach the target's Likes You as one "liked you together" row while both partners' `partner_visibility` shows their partner to the target (P-5 L9a; otherwise two single rows), with one push per couple.
- The couple's card is ONE row of the Free (1) / Social (10) reveal, and revealing it reveals both partners (P-3b R3). It stays one row whatever each like's state, so a capped reveal never splits a couple. The page reads up to twice the row limit plus one events and the cursor anchors past the last event a row consumed, so a folded partner's like never comes back as its own row.
- Each like row carries `likeBackAvailable` (false once the like lapsed: Travel tail ended, rewound, retired, or answered) and `matched`; a couple's card offers Like back while either like can be answered, reads "Matched" once answered, and offers nothing once lapsed (P-3b R4). Liking the card back is one call that answers the couple (PSYNC_SPEC "Liking back a couple (P-3b)"); the confirmation names exactly who matched.
- Session recap should show aggregate counts only.
- Psync Score must not exist.

Example:

- Jamie invited you to start Psync
- Psync session recap ready
- You have a new together match

### Playing Tonight Event

Created for short-lived availability sessions.

Events:

- Playing Tonight approval request
- Playing Tonight session live
- Playing Tonight session ending soon
- Interaction via Playing Tonight
- Playing Tonight session ended

Rules:

- Linked-together sessions require both linked partners to approve.
- Built (AC-6, plan AC-9, founder Q2): a partner's together proposal is **one Requests row**,
  `tonight_invite` ("invited you to play tonight", CTA "Open Tonight"), written by
  `TonightProposalCoordinator` once per session (unique on recipient + `sessionId`, V193). It is never
  paywalled, badges as a partner invite (`partnerInviteCount`) and leaves Requests once the proposal is
  answered, ended, lapsed, unlinked or blocked. The old `playing_tonight` Activity type is gone (V193).
  The row write is best effort; the `tonight_invite` push carries `requestsRow: "true"` only when it was
  written, and Android skips that push in the foreground (A24) only with the flag, so the partner always
  gets the banner or the OS notification.
- Solo Tonight sessions belong only to the individual user.
- Activity should label relevant interactions as "via Playing Tonight."
- Do not expose precise location.

### Boost Result

Created when a Boost/Super Boost produces measurable results.

Examples:

- Your Boost got 42 profile views
- Your Boost led to 6 likes
- Your Super Boost ended

Rules:

- Use honest metrics.
- Do not imply guaranteed matches.
- Should be visible in Activity and Store/Premium history.

## Free / Social / Select Gating

Activity is a natural premium surface.

### Free

Free users can see:

- Activity counts
- Latest visible item in some categories
- Matches (in the Messages new-matches rail, not an Activity tab)
- Partner invites
- Album requests that require action
- Blurred previews for older/restricted items

Free users cannot fully access:

- Full Viewed You list
- Full Likes You list
- Full repeat viewers
- Full historical Activity filters

### Social

Plus users can see:

- More recent Activity
- Some unblurred views/flirts
- Basic filters
- Limited Likes You previews
- Open flirts from Activity

### Select

Premium users can see:

- Full Viewed You list
- Full Likes You list
- Repeat viewers
- Full Activity filters
- Message/open from Activity where allowed
- Longer history window
- Boost analytics
- Advanced privacy/incognito controls

## Gating UX

Good gating:

- Show count.
- Show one real/latest item.
- Blur or partially hide older items.
- Explain the benefit simply.
- Offer upgrade without blocking safety actions.

Example:

- 12 people viewed you
- Upgrade to see everyone who viewed your profile

Bad gating:

- Fake urgency.
- Misleading identities.
- Blocking partner invites.
- Blocking safety actions.
- Making Activity unusable.

### Requests lifecycle (AC-6, plan AC-9, built 2026-12-12)

A Requests row is **served only while what it asks about is still open**, resolved on read by one SQL
fragment (`ActivityRequestStateSql.requestRowLive`) used by both the feed and the summary, so a row and its
badge never disagree:

- `album_request`: listed while the request is pending, approved or denied (a canceled request or one whose
  private album was deleted is gone); badges only while pending.
- `album_granted`: while the grant is unrevoked and the private album exists.
- `partner_chat_invite`: while the invite is open (`resolved_at` null, partner status pending). Answering,
  an unlink, or the invitee or inviter leaving the thread resolves it (MESSAGING_SPEC). A re-invite
  brings the same row back unseen and recent.
- `psync_invite`: while the invitee has not answered and the session has not lapsed (invited/configuring,
  unexpired).
- `psync_recap`: only while the two are still linked to each other (never for a new partner).
- `tonight_invite`: while the proposal is still proposed, unexpired and the viewer's approval is pending.
- `psync_started` and `psync_expired` are retired (no longer written; V193 deleted the old rows). Blocks and
  unlinks remove rows through the same rules (A17). Data export reads the same feed, so it carries what the
  app shows.

### What the reveal cap applies to (AC-2, 2026-12-09)

The plan's reveal (`activityRevealLimit`: Free 1, Social 10, Select all) is the Likes You / Viewed Me
paywall and nothing else. The server applies it in `ActivityFeedActions`:

- **Flirts and Views** are capped. **All** caps only its like, flirt and view rows.
- **Requests and Matches are never gated**, on any plan: every album request, partner chat, Psync
  and Tonight invite and match is listed, with `hasGated` false (`gatedCount` 0) and `revealLimit` null.
- **One window rule.** The revealed rows are the newest N interest rows of the tab (Views: last 7 days),
  counting every row the member removed themself: dismissed, hidden by an unmatch, an actor they blocked or
  hid. Those rows keep their slot and are never shown, so no member action reveals the next liker or viewer.
  Only what the member doesn't control frees a slot: the actor blocked them or hides from them, the actor's
  risk suppression, a deleted actor, retention. Like back reads the same Flirts feed, so it follows the same
  window. A hide (Safety "Hide") now also removes that person from Likes You, Flirts and Viewed Me.
- **All** reads only the window's interest rows plus its other rows, so a page never anchors on, counts or
  stops at a gated row; "more waiting" comes from the window and is said on the first page only.

Proof: `ActivityRevealScopeIntegrationTest`, `ActivityRevealWindowIntegrationTest` (block then unblock,
hide, like back then unmatch, a risk-suppressed liker), plus the PsyncLikeBackIntegrationTest case "after a
Free member dismisses the revealed like, the next liker is neither offered nor answerable".

## Privacy Controls

Activity must have strong privacy controls.

User settings:

- Show me in Viewed lists
- Show my distance in Activity
- Browse incognito
- Allow flirts
- Allow album requests
- Allow notes with Pineapple Likes
- Allow partner chat invites
- Detailed notifications

### Viewed List Opt-Out

If a user turns off "Show me in Viewed lists":

- They stop appearing in others' Viewed activity.
- Their own Viewed list is disabled.
- Existing Viewed history should be deleted from product-visible Activity.
- Re-enabling does not restore old history.

This is a fair privacy tradeoff and prevents invisible browsing while still harvesting view data.

### Incognito

If a user is incognito:

- They should not appear in Viewed lists.
- They may appear offline or hidden according to subscription/product rules.
- Their own access to Viewed lists depends on tier/settings.

### Blocks

When User A blocks User B:

- User B should no longer see User A in Activity.
- User A should no longer see User B in Activity, unless needed for safety/reporting history.
- Existing chat visibility follows Messages/block policy.

### Linked Partner Privacy

Activity involving linked partners must avoid assumptions.

Rules:

- Viewing one partner does not create an activity event for the other partner.
- Album access granted by one partner does not notify or include the other partner.
- Partner chat invites require explicit acceptance.
- A linked partner cannot view another user's private Activity unless explicitly shared.
- Subscription sharing does not mean Activity sharing.

## Notifications

Notifications should be privacy-conscious.

Default notification copy:

- You have new Activity.
- Someone viewed your profile.
- You have a new match.
- Alex sent a message.
- Jamie invited you to a chat.

Avoid:

- A hot couple wants you.
- Someone wants to swap.
- Your private album got attention.
- Lifestyle action nearby.
- Don't miss tonight's fun.

Users should be able to choose notification detail level:

- Private: generic only
- Standard: names for messages/matches
- Detailed: names and activity types

High-sensitivity terms should not appear in push notifications by default.

## Backend Event Model

Activity is event-based: `activity_events` rows with a recipient, an optional actor, a type, a
timestamp, a visibility (`visible`, `blurred`, `count_only`, `hidden`) and metadata. Types cover views,
flirts, swipe likes, Pineapple Likes, notes, matches, album requests and grants, partner chat invites,
partner link events, Psync and Playing Tonight events, and Boost results. Partial unique indexes stop
duplicate interest, match and invite rows; idempotent swipe retries never duplicate Activity.

### Event Aggregation

Aggregate where useful:

- Repeat profile views
- Multiple likes count

Do not aggregate:

- Partner chat invites
- Album access grants/revocations
- Blocks/reports
- Matches, unless shown in a separate summary

### Feed performance (AC-7, plan AC-10, built 2026-12-13)

- Privacy filters are SQL only. Blocks both ways, "hide from people you know" (active rows and tombstones) and
  risk suppression (quarantine, terminate) live in the feed, reveal-window and summary SQL. The server no longer
  re-checks risk per row in Kotlin or reloads block and hide sets per page; there is no Kotlin backstop.
- A couple card names its partner only when the partner's own like is in the same SQL-filtered read, so it never
  names a blocked, hiding or suppressed partner.
- Connection checkouts per request are constant. An uncapped first page is about 6 (clock, plan, page read,
  renditions, presence), where it was about 9 plus up to 2 x limit + 1 risk reads. A capped page adds 1 for the
  window read, and a capped `/summary` is 3.
- The album-request lookup has its own index (V194): the Requests tab on a 5k-view seed went from 95.8 ms to 1.8 ms.
- The reveal window is planned with its bound values on every run (`prepareThreshold` 0 on that statement only):
  0.3 ms, against about 10 ms for Postgres's generic plan, which grows with the account's popularity.
- Measured and not changed: an always-typed feed query with a row-comparison cursor was within about 1 ms of
  today's SQL on every tab, and a partial copy of V174 cannot serve the reveal window.

## Retention Windows

Two layers. The opt-in Activity retention worker (`ActivityRetentionService`) hides: views and flirts
leave product-visible Activity after 30 days; likes, notes, album and invite rows after 90 days; matches
persist unless product state removes them. Staging/prod must set
`PYNAPLI_ACTIVITY_RETENTION_ENABLED=true` (off by default outside local). The on-by-default
`DataRetentionService` hard-deletes: interest rows per SEC-7 and, since AC-6 (plan AC-9), **every Requests row
90 days after it last happened** (`DELETE_OLD_REQUEST_ACTIVITY`: album request/grant, partner chat, Psync,
Tonight invite), answered or not. Internal safety/audit
retention is separate and subject to legal/privacy review.

## Realtime Updates

Activity should update live where reasonable.

Use WebSocket deltas for:

- New flirt
- New match
- New message badge
- New album request
- Partner chat invite
- Boost result update

Do not require constant polling.

Built (AC-2 badges, A10): there is no feed poll. The Activity WebSocket brings each change; a delta
refetches the selected tab only when it is for that tab, then the summary. On reconnect the client
refetches the selected tab and the summary (HTTP is canonical). If socket is unavailable:

- Fetch Activity on tab open.
- Fetch the summary every 60 s, only while the socket is down and the app is visible.

No in-app poll (inbox, open conversation, Activity summary) runs while the app is hidden: a hidden
browser tab, or Android/iOS in the background (onStart/onStop, startRealtime/stopRealtime report
visibility), so a backgrounded member never keeps looking Online through a poll.

## Badge Counts

Bottom nav Activity badge should show meaningful new activity, not noise.

Count (one list, `ActivityBadgeRules.BADGE_EVENT_TYPES` in `:shared`, read by the summary SQL and by
the client's "new" marker alike):

- New Likes You (`swipe_like`, `pineapple_like`, pre-V92 `intro_note`)
- New flirts (`flirt`)
- Album requests (`album_request`), only while pending
- Partner chat invites (`partner_chat_invite`), only while open
- Playing Tonight invites (`tonight_invite`), only while the proposal waits on the viewer; counted in
  `partnerInviteCount` with chat invites (AC-6, plan AC-9)
- Psync invites (`psync_invite`), only while still open: the invitee has not answered and the session
  has not lapsed (`psync_sessions.status` invited/configuring, not expired, invitee consent pending)
- Album grants (`album_granted`), only while the grant is live

New matches are **not** in the Activity badge. Activity has no Matches tab (matches live in the
Messages new-matches rail), so no client ever loads a match row to mark it seen; counting it would
leave the badge stuck. A new match is announced by the full-screen match moment (once per person
per match, `match_celebrations`), the match push (`target: messages`) and the new-matches rail.

### Badge and seen rules (AC-2 badges, built 2026-12-10)

Tinder's behaviour: the nav badge appears for new badge-worthy activity, clears when the member
opens the tab it belongs to, gated rows included (founder Q4), and is right again after a
reconnect.

- **Seen is a tab watermark.** The first page of `GET /v1/activity` carries `seenThrough`: the
  database clock, read once before the page is read (rows are stamped with the same clock). It is never
  derived from stored rows, so it cannot time a gated, blocked, contact-hidden, incognito or
  risk-suppressed actor. Opening a tab sends it back: `POST /v1/activity/seen {tab, through}`. The
  server marks every row of the tab's seen types up to `through` (clamped to now) seen, gated rows
  included, and returns no ids and no count (`markedCount` 0), so a capped plan never learns how many
  gated people it cleared. A row stamped after the read has a later time and stays unseen. Accepted residual: a like whose transaction began before the read
  but committed after it is marked seen without being shown as new (it still lists). A grace would leave a
  row badged while the member is looking, which is worse. Flirts also
  clears pre-V92 Intro Notes (they badge as likes but list under All). The `{eventIds}` form stays for
  older clients. Proof: `ActivityBadgePrivacyIntegrationTest`.
- **Capped counts.** On a plan that caps Likes You / Viewed Me (`fullActivityReveal` false), the summary
  never tells how many gated people acted: an unseen flirt or like inside the Flirts reveal window (the
  same policy and window the feed reads) counts as usual, and every gated one together adds exactly 1, to
  `likeCount`/`flirtCount` and once to `badgeCount`. `profileViewCount` reads at most the reveal limit
  plus 1. The summary says `countsCapped: true`, and clients then draw the Activity nav badge and the
  Likes You heart as a dot, never a number. Pre-V92 Intro Notes sit outside the Flirts window, so they
  count as gated. Proof: `ActivityBadgePrivacyIntegrationTest` (1 revealed + 7 gated likes read 2).
  Accepted residual (AC-5 review, founder 2026-12-10): `latestBadgeOccurredAt` and `latestBadgeTab` are computed
  over gated flirts and likes too, so on a capped plan they move when a new gated like arrives; the anonymous
  "Someone liked you" push already tells the member when each gated like lands, as Tinder's does (accepted in
  AC-2), so the summary is left unchanged.
- **Other devices.** After a tab or id seen that marked at least one row, a dismiss or an album answer,
  the server sends the member's own Activity sockets a content-free delta (`type: "seen"`, tab `all`, no
  ids, no counts); a seen that changed nothing publishes nothing. Clients
  refetch only the summary; it never banners, never refetches a feed and never marks seen.
- **Couple cards.** A "liked you together" card carries its lead event's id. Seen and dismiss on that
  id also reach the folded partner event (same recipient, actor = the lead's pair user, same
  `pairSessionId`), so the badge never sticks at +1 and dismiss removes the whole card.
- **When the client marks seen.** Opening Activity, switching tabs, coming back to Activity, and a push
  or banner deep link (`selectTab(force = true)`, which refetches even the tab already showing). While
  Activity is in front, a silent refresh of the tab showing marks it too when new rows arrived or the
  summary's newest badge time rose (a gated row is never served but is on the tab being looked at), so
  a row that arrives while the member is looking never badges. "In front" means the Activity tab of a
  visible app with nothing drawn over it: Tonight, Psync, the Store sheet, a profile sheet, a
  conversation or a match moment all count as covering it (`activitySurfaceCovered`); closing one
  reloads the tab and marks it seen. A refresh with Activity not in front marks nothing. loadMore marks
  nothing (page 1's watermark already covers older rows).
- **Refresh is canonical.** A refresh replaces the list and its cursor, so there is no stale tail (a
  blocked actor, a row dismissed on another device, an old "New" pill) and no gap. An explicit open,
  pull or reload refetches as deep as the rows loaded (at least a page of 30, at most 100) so the member
  keeps their place; a realtime delta, reconnect, resume or tab switch refetches page 1 only and the
  member scrolls on from its cursor. A capped
  plan's page is capped by the server, so reveals never accumulate. A loadMore that raced a refresh is
  dropped. Each tab keeps its last page set, so switching back shows it at once and refreshes behind it
  (no skeleton).
- **In-app banner.** It fires only when the summary's `latestBadgeOccurredAt` rises past the highest
  seen this session, from a realtime delta, a reconnect or the socket-down summary poll. Never from the
  first summary after sign-in or cold start, a tab switch, loadMore or a resume from the background
  (the push already told the member), nor from a reconnect within 30 s of a resume (web: a wake races
  the reconnect), nor a "seen" delta, and never while Activity is in front. It names the actor only
  when a row the refresh served is unread and occurred exactly at that newest badge time (compared as
  instants); otherwise count-free copy that names nobody ("Someone liked you"). Views never badge, so
  they never banner. Psync copy: "invited you to Psync". The Activity notification setting decides
  whether it shows.
- **Sign-out.** `reset()` drops every summary, seen and action result still in flight from the old
  session, so the next account never shows the old badge or inherits its banner baseline.

Current backend behavior:

- `badgeCount` includes unseen flirts, likes, pending album requests, partner chat invites, open Psync
  invites and album grants (`JdbcActivitySummarySql.BADGE_COUNT_COLUMNS`; parity:
  `ActivityBadgeParityTest`).
- Unseen `match` events are excluded from `badgeCount` and from `latestBadgeOccurredAt`.
  `matchCount` stays in the summary DTO for already-installed clients and is always `0`.
- Profile views are not included in `badgeCount`.
- `profileViewCount` is returned separately for in-screen Viewed-list copy.
- On a capped plan the counts are clamped and `countsCapped` is true ("Capped counts" above).
- Badge counts honor dismiss, block, actor risk, actor visibility, incognito, and Viewed-list opt-out rules.
- `seen_at` is set only through the seen endpoint, for the authenticated user's own rows (a tab
  watermark, or event IDs; cross-user IDs are ignored).
- Re-aggregated flirts/profile views/album requests become unread again only when the cooldown allows a meaningful new count.

Current client behavior:

- Bottom-nav Activity badge uses the server `badgeCount` (a dot when `countsCapped`).
- Opening Activity or switching Activity tabs marks the tab seen through its watermark, then refreshes
  the summary badge ("Badge and seen rules" above).
- Background Activity feed refresh marks rows seen only while Activity is in front of a visible app.
- Summary refresh runs independently of full feed refresh so badge behavior does not depend on the currently selected Activity tab or revealed feed page.
- Logout resets local Activity feed and summary state.

Do not necessarily count:

- Every single view
- Repeated view spam

Use separate in-screen counts for views.

## Activity And Messages Boundary

Activity:

- Viewed you
- Flirted
- Liked you
- Requested album
- Invited partner
- Matched

Messages:

- Actual chat conversations
- Message threads
- Shared media inside chat
- Partner-invited group chats after acceptance

Do not turn flirts or Pineapple Like notes into chat threads until match/chat eligibility is satisfied.

## Activity, Grid and Swipe Boundaries

Grid and Swipe are where people act (view, message, like, pass, match). Activity records the signals
those actions create (views from full profile opens, flirts, likes, Pineapple Likes, notes, matches,
Boost results) so people can respond, and hosts premium reveals. **Grid impressions and swipe card
appearances never count as profile views.**

## Empty States

Good:

- No new Activity yet.
- Views, flirts, likes, and invites will appear here.
- No one has viewed you recently.
- No album requests yet.

Avoid:

- No one wants to play yet.
- Things are quiet.
- Your pineapple is waiting.
- Nothing hot yet.

## Implementation Checklist

- [x] Activity event model exists.
- [x] Activity tabs exist.
- [x] Activity screen uses server-backed tabs.
- [x] Newest-to-oldest ordering exists.
- [x] Signed cursor pagination exists for Activity.
- [x] Activity screen supports cursor load-more.
- [x] Activity dismiss exists.
- [x] Remove from Activity, with Undo (AC-7, A20). Likes You and Views tiles carry no dismiss X: "Remove from
  Activity" is in the More menu of the profile sheet opened from an Activity row or tile (and a Requests
  row keeps its X). The row leaves at once and "Removed from Activity · Undo" shows for 5 s. The server has
  no undismiss, so the dismiss is sent only after the window; a refresh in the window never brings the row
  back (nor does one read just before the dismiss landed: dismissed ids stay filtered until sign-out), a second
  removal sends the first at once, a dismiss that finds the row already gone (another device, a block, a
  deletion) counts as done, any other failed dismiss puts the row back, and sign-out sends nothing. The Undo bar
  overlays the bottom of the content like a snackbar (no reflow; the lists keep room below their last row while
  it shows), is a polite live region, and shows only on the tab the removal came from (on another tab the
  removal stays pending and still commits when the window ends). The six locked wall tiles are hidden from
  screen readers; the labelled unlock banner is the one target. A dismissed row keeps its reveal slot (AC-2),
  so the delay reveals nobody. Proof:
  `ActivityStateHolderTest`, `ActivityRemoveUndoInteractionTest`.
- [x] Views require full profile opening.
- [x] Grid impressions do not count as views.
- [x] Swipe card appearances do not count as views.
- [x] Repeat views aggregate with cooldown: one row per viewer with a count, shown as "viewed you 3x"
  (checked in code 2026-11-27, plan G2-4).
- [x] Viewed Me is a 7-day list (plan G2-4, as Grindr, 2026-11-27): the Views feed, its "more waiting"
  flag (`hasGated`, from the same query) and `profileViewCount` only take views whose latest
  `occurred_at` is in the last 7 days (`JdbcActivityFeedSql`, `JdbcActivitySummarySql`). A row stays
  stored until the retention worker removes it at 30 days (unchanged), but is never listed or counted.
  A view more than 7 days after the previous one restarts the count at 1, so the count is about the
  week shown. Reciprocity, incognito, blocks, contact blocks, risk suppression and the plan reveal
  (Free 1, Social 10, Select all; gated viewers never sent) are unchanged. Proof:
  `ActivityRepositoryIntegrationTest.viewedMeListsAndCountsOnlyTheLastSevenDays`,
  `aRepeatViewAfterAWeekQuietStartsTheCountAgain`. Free still opens the latest viewer (kept on
  purpose; Grindr shows but does not let Free act on it).
- [x] A Boost unlocks Viewed Me (founder decision 2026-11-27): from the Boost's start until 24 hours
  after it ends, the Views tab reveals every viewer on any plan (`revealLimit` null, `hasGated` false).
  Only the reveal limit lifts; the rules above decide who is listed. Flirts/likes and the other tabs
  keep the plan's reveal. Server-side (`ActivityFeedActions`, `SubscriptionService.boostUnlocksViewedMe`,
  `BoostPolicy`); proof `BoostViewedMeUnlockIntegrationTest`.
- [x] Flirts appear in Activity, not Messages.
- [x] Likes You appears in Activity.
- [x] A couple's "liked you together" card is one revealed row with one Like back call, `likeBackAvailable` / `matched` per row, honest partial-match copy (P-3b, PSYNC_SPEC "Liking back a couple (P-3b)"). Built 2026-12-06: reviewed twice, all suites green, emulator Activity, Swipe and Psync QA pass. Proof: `PsyncLikeBackIntegrationTest`, `PairLikeFoldTest`, `ActivityStateHolderTest`.
- [x] Likes You (Flirts) and Views render the Grid's own card in the Grid's 3-up layout, with the activity
  and any Pineapple Like note as a caption; gating is the server's Activity reveal rule, unchanged.
- [x] A like opened from Likes You offers Like back in the shared profile sheet (Activity's like-back).
- [x] Pineapple Likes appear in Activity.
- [x] A Pineapple Like's note appears on the like in Activity, not Messages (Intro Notes merged into Pineapple Like, V92).
- [x] Matches appear in Activity for both matched users (shown in the Messages new-matches rail).
- [x] Likes You and match rows survive a crash between the like or match commit and their delivery: they are written to the match side-effect outbox in the same transaction and redelivered by a drainer (SWIPE_IMPLEMENTATION_SPEC "Match side effects").
- [x] Match Activity rows can open the message path.
- [x] Partner chat invites appear in invited partner Activity.
- [x] Partner chat invites require explicit action.
- [x] Partner chat invite Activity rows can open the invite conversation context.
- [x] A like can be answered from Activity. (`swipe_like` / `pineapple_like` items offer Like back, `POST /v1/swipe/like-back`: same rules as a Swipe like (blocks, risk, rate limit, 24h travel like tail), replaces an earlier pass, and makes the match with its activity, push and Messages conversation. Without it a received like, including one delivered from Psync, only became a match if that person came up in the viewer's Swipe deck.)
- [x] Album requests can be granted/denied/ignored.
- [x] A granted album request reaches the requester. (`album_granted` Activity item (V83) under Requests, one live card per owner and requester that re-surfaces on a re-grant, plus an `album_granted` push under the album-request notification setting, at most one per day per pair. A denial stays silent on purpose.)
- [x] Album request rows answer with Deny/Grant inline (AC-8, A14; replaces the old Review step). Proof:
  `ActivityScreenInteractionTest.requestsTabCtasOpenInviteAndAlbumActions`.
- [x] Every Activity row with an actor opens their profile on tap (AC-8, A14): album requests, invites, Psync
  rows, as on Grindr. Only the avatar and the text are the tap target: the row's own buttons (Deny/Grant,
  Open invite, Like back, the X) sit outside it, so a tap on one that is disabled ("...", "Matched") does
  nothing. The sheet opens with the same removable-event context as a tile (Remove from Activity, AC-7), through
  one path for every shell (`openFromActivity`). The profile fetch is the server's gated read; a refusal shows
  its message in the sheet, which can still remove the row. The sheet's online dot goes through the same Grid
  presence gate as the row's (`ProfileService` with `core.presenceVisibility`, failing closed), so a member
  hidden while travelling never shows online there. Proof:
  `ActivityScreenInteractionTest.tappingARequestsRowOpensTheActorsProfileButItsButtonsDoNot`,
  `aTapOnADisabledRowButtonNeverOpensTheProfile`, `aProfileTheServerWontShowReadsAsAnErrorAndCanStillBeRemoved`
  (a Requests row tap through a refused fetch to the sheet's error and Remove),
  `LastActiveIntegrationTest.aMemberHiddenWhileTravellingReadsOfflineOnTheirProfile`,
  `ProfileServiceTest.getPublicProfileShowsOfflineWhenThePresenceGateRefusesOrIsMissing`; QA
  `android-activity-qa.ps1` taps the album row.
- [x] Each album request's Deny/Grant is in flight on its own (AC-5 review): the row's id is claimed before the
  call, a second tap on it sends nothing, and one row's answer never re-enables another row still in flight.
  Proof: `ActivityStateHolderTest.aSecondTapOnARowWhoseAnswerIsInFlightSendsNothing`,
  `answeringOneRowNeverReEnablesAnotherRowStillInFlight`, `aDecisionCancelledMidCallReleasesItsRow`.
- [x] Rows and tiles say how long ago on the viewer's own clock (AC-8, A13, A21): "now", "4m", "2h",
  "Yesterday", a weekday, then a date ("Dec 3"), never a UTC clock time. One shared formatter
  (`relativeTimeLabel`, `composeApp/.../time`) serves Activity and the Messages inbox, which had the same UTC
  "HH:mm". Tiles caption "viewed you · 2h", as Grindr's Viewed Me. The labels move on while the screen stays
  open: Activity and the inbox each read one clock (`rememberNowMillis`) that ticks every minute while the app
  and screen are in front, and reads the time again on return. Proof: `RelativeTimeLabelTest`,
  `ActivityRowPolishTest`, `ActivityScreenInteractionTest.aRowSaysHowLongAgoInsteadOfAClockTime`.
- [x] Likes You and Viewed Me tiles show the online dot (AC-8, A21): `ActivityEventDto.actorOnline`, set by the
  server only for the rows served (already past blocks, "hide from people you know", risk and the reveal),
  online in Redis now AND past the Grid's presence gate (`PresenceVisibility` for the Grid: Grid-visible, not
  incognito, not hidden while travelling, not quarantined). Fails closed: no gate or a presence error shows
  nobody online. Never a time or a place. Proof: `ActivityServiceTest`
  (`listActivityShowsAnActorOnlineOnlyThroughTheGridPresenceGate`, `...WithoutTheGateOrWhenPresenceFails`),
  `ActivityRowPolishTest`.
- [x] Unread dots on the tab pills (AC-8, A15): a plain dot, never a number, from the summary and the AC-2 badge
  rules. Flirts when unseen flirts or likes wait (a capped plan's gated ones count as one, so still just a dot),
  Requests when album requests, partner or Tonight invites, open Psync invites or album grants wait. Views never: Viewed Me
  is listed, never badged. The tab on screen shows no dot. The summary adds `psyncInviteCount`,
  `albumGrantedCount` and `latestBadgeTab`. Proof: `ActivityRowPolishTest`,
  `ActivityScreenInteractionTest.pillsCarryAnUnreadDotFromTheSummaryAndNeverANumber`.
- [x] Entered from the nav with no deep link, Activity opens on the tab with the newest unseen item (AC-8,
  A15): the server's `latestBadgeTab`, else (an older server) the only tab with something unseen, else Flirts;
  nothing unseen keeps the tab the member left. Chosen before the open load, so only the tab shown is marked
  seen. A push, banner or Likes You entry names its own tab. Pure function `initialActivityTab`. Proof:
  `ActivityRowPolishTest`, `ActivityStateHolderTest.enteringActivityFromTheNav...`,
  `ActivityRepositoryIntegrationTest.getActivitySummaryCountsMeaningfulBadgeEventsAndFiltersNoise`.
- [x] Pull to refresh on every tab (AC-8, A22), the Grid's shared `GridPullToRefresh`. A pull is an explicit
  reload: the deep refetch, then mark the tab seen (AC-2). Only a pull spins its indicator. The header icon
  stays for web and desktop. Proof: `ActivityStateHolderTest.pullToRefreshIsAnExplicitDeepReloadThatMarksTheTabSeen`,
  `ActivityScreenInteractionTest.pullingDownReloadsTheTabAndMarksItSeen`.
- [x] Free/Social/Select gating is implemented.
- [x] The gated wall has no number (AC-7, A12). The server sends `hasGated`, a flag (older clients still
  read `gatedCount`, always 0 or 1). A gated Flirts or Views tab shows one upsell banner above a fixed wall
  of 6 locked tiles, also when no row is revealed; there is no count strip under the tabs. Proof:
  `ActivityScreenInteractionTest`, `ActivityRemoveUndoInteractionTest`, `ActivityServiceTest`.
- [x] Upsell copy is tier-aware (AC-7, A19; founder Q3): Free (or an unknown plan) sees "See who liked
  you" / "See who viewed you" with "With Social or Select"; Social sees "See everyone with Select" with
  "More people liked you" / "More people viewed you". The tier is the feed's `entitlementTier` (a linked
  partner's shared plan included); the copy comes from `activityUpsellCopy`, a pure function. Proof:
  `ActivityStateHolderTest.upsellCopyIsTierAwareAndNeverANumber`.
- [x] The reveal cap gates only Likes You and Viewed Me. Requests and Matches are never gated, and
  dismissing a revealed row never reveals the next person (AC-2, "What the reveal cap applies to").
- [x] Profiles opened from the Psync deck are not views (AC-3). Proof: SwipeCorrectnessSafetyIntegrationTest
  "a profile opened from the Psync deck records no Viewed Me row".
- [x] Flirt, profile-view and album-request pushes carry no actor id (AC-1). The actor stays on the
  server's notification row only, as for likes. See API_CONTRACT_SPEC "Push payloads".
- [x] Viewed opt-out suppresses outgoing view events and disables the user's own Viewed feed/counts.
- [x] Incognito suppresses view events.
- [x] Blocks remove Activity visibility.
- [x] Linked partner Activity remains separate.
- [x] Notification detail settings exist.
- [x] Activity badge avoids noisy view spam.
- [x] Activity summary/badge endpoint exists.
- [x] Bottom-nav Activity badge consumes the server summary endpoint.
- [x] Activity read/seen endpoint exists.
- [x] Opening a tab clears its part of the badge, gated rows included, through a server watermark
  that returns no count (AC-2 badges, A5). Proof: `ActivitySeenWatermarkIntegrationTest` (a Free
  member with gated likes reaches badge 0 after opening Flirts).
- [x] Seen and dismiss on a couple card reach both likes (A7). Proof: `ActivitySeenWatermarkIntegrationTest`,
  `PairLikeFoldTest`.
- [x] One badge list for the server summary and the client "new" marker, with open Psync invites and
  album grants (A16). Proof: `ActivityBadgeParityTest`, `ActivityStateHolderTest`.
- [x] The in-app banner comes only from a delta, reconnect or socket-down poll raising the newest badge
  time; never on tab switch, loadMore, sign-in, cold start or resume, never while Activity is in front
  (A6). A refresh replaces the list at the loaded depth (A9), tabs are cached (A23), deep links force a
  refetch and rows arriving while Activity is the uncovered front surface are marked seen (A11), polls
  stop while the app is hidden and the feed poll is gone (A10). Proof: `ActivityStateHolderTest`,
  `ActivityScreenInteractionTest`, `AppPollingTest`.
- [x] AC-2 review: `seenThrough` is the server clock (never a row time), a capped plan's summary counts
  never reveal how many gated people acted (dots on the nav badge and the Likes You heart), other devices
  refetch the badge on a content-free "seen" delta, and a sign-out drops in-flight results. Proof:
  `ActivityBadgePrivacyIntegrationTest`, `ActivityServiceTest`, `ActivityStateHolderTest`.
- [x] Activity rows visually distinguish unseen badge-worthy rows.
- [x] Activity has a connected Android QA harness for the real installed app path.
- [x] Activity is not a message inbox.
- [x] Realtime Activity deltas.
- [x] OS notification-to-Activity tab deep links. A push opens the right tab, as on Tinder and Grindr; it
  carries no event id and there is no row focus (AC-7, A25: the row-focus path was never fed by the server
  and was removed from every client).
- [x] Activity row distances follow location privacy: the public bucket of the cell-to-cell distance between both people's effective locations (a traveller's travel point, never their home), and none when the actor hides their distance (`SwipeLocationPrivacyTest`).
- [x] Feed performance (AC-7, plan AC-10; A26, A27): privacy filters are SQL only, with no per-row risk read or
  per-page block and hide load, so connection checkouts stay constant; V194 album-request lookup index; the reveal
  window is planned with its bound values every run. Proof: `ActivityFeedPrivacyParityIntegrationTest`,
  `ActivityServiceTest.feedAndSummaryNeverLoadRiskOrBlockSets`, `PairLikeFoldTest`.

## Do Not Implement

- Do not merge Activity and Messages.
- Do not count grid impressions as profile views.
- Do not count swipe card impressions as profile views.
- Do not expose private album interest with explicit copy.
- Do not notify linked partners about each other's Activity.
- Do not silently add partners to chats.
- Do not block safety actions behind premium.
- Do not make push notifications explicit by default.
- Do not show blocked users in Activity.
- Do not let incognito users appear in Viewed lists.
- Do not make Activity feel like surveillance.
- [x] Requests lifecycle (AC-6, plan AC-9; A17, A18, A28, founder Q2): Requests rows are served and badged only
  while what they ask about is open (one shared SQL fragment for feed and summary); a partner's Playing Tonight
  proposal is one never-paywalled `tonight_invite` row with "Open Tonight", gone once answered; `psync_started`
  and `psync_expired` retired; an untagged flirt clears a stale "via Playing Tonight" source (A18); a partner chat
  re-invite resurfaces unseen; Requests rows hard-deleted at 90 days (V193). Proof:
  `ActivityRequestsLifecycleIntegrationTest`, `ActivityRepositoryIntegrationTest`, `ActivityBadgeParityTest`,
  `DataRetentionIntegrationTest.requestActivityIsDeletedAfterNinetyDays`,
  `CoupleSeveranceIntegrationTest.afterAnUnlinkTheExsRequestsServeNothingFromTheOtherPartner`,
  `ActivityScreenInteractionTest.tonightInviteRowOpensTonightNotTheProfile`, `AppNotificationsTest`,
  `scripts/android-activity-qa.ps1` (decline from Requests). Emulator QA not yet run.
