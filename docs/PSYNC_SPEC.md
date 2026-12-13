# Pynapli Psync Spec

Last updated: 2026-12-07

## Purpose

Psync is Pynapli's synchronized swipe feature for linked partners.

It lets two linked partners swipe through the same bounded deck from their own devices, privately make decisions, and surface together-mode matches only when everyone involved has consented.

Core rule:

> Psync is shared discovery without shared accounts.

## Product Role

Psync gives Pynapli a signature linked-partner feature that Grindr and standard couple-profile apps do not offer. Tinder's "Double Date" (June 2025) lets two friends pair up to match with other pairs and opens a group chat, but it is not a live synced deck for a couple, and one like per pair is enough, the opposite of Psync's rule that each partner consents.

It should:

- Give linked partners a reason to use Pynapli together.
- Preserve individual autonomy.
- Keep each partner's swipe choices private during the session.
- Support together-mode matching without assuming couple consent.
- Send a target only what both partners chose: a like one partner makes alone never leaves the couple (F1, P-3).
- Create a lightweight session recap.

It should not:

- Create couple accounts.
- Create couple cards.
- Let one partner control the other.
- Expose private swipe choices by default.
- Turn partner compatibility into a score.
- Auto-add partners to chats.

## Non-Negotiable Rules

1. Every account remains autonomous.
2. Psync is available only to actively linked partners.
3. Both partners must consent before a session starts.
4. Either partner can pause, leave, or end their participation.
5. Decks are bounded, not infinite.
6. Swipes are private during the session.
7. Together matches require both partners' interest and target consent.
8. Only shared likes leave the session: a like one partner makes alone is never delivered, matched or counted (F1, P-3).
9. There is no Psync Score.
10. Session recap is useful, private, and restrained.

## Entry Points

Possible entry points:

- Swipe screen: `Start Psync`
- Partner section in profile/settings
- Activity prompt after linking partner
- Partner chat quick action later

Do not put Psync on the Grid as a primary control. Grid is for immediate open discovery; Psync belongs to Swipe/Partner flows.

## Session Flow

### 1. Initiate

Either linked partner can initiate a Psync session.

Initiator chooses:

- Session filters
- Deck size

The location is the initiator's: home, or their Travel mode destination (Select).

The initiator sends an invite to their linked partner.

### 2. Partner Review

The invited partner sees:

- Who invited them
- Session filters
- Deck size
- Location context

They can:

- Accept
- Deny
- Suggest changes
- Ignore

### 3. Filter Agreement

If the invited partner suggests changes:

- Initiator sees suggested changes.
- Initiator can accept, reject, or modify.
- Session does not start until both partners approve the final setup.

No partner should be forced into a session based only on the initiator's settings.

### 4. Start

Session starts only after both partners tap Start.

Ktor creates a server-authoritative Psync session with:

- Shared deck session ID
- Ordered card list
- Session filters
- Partner participants
- Expiration time

### 5. Swipe

Both partners receive the same profiles in the same order.

Each partner swipes privately:

- Like
- Pass
- Pineapple Like, if allowed
- Report/block

Neither partner sees the other's individual swipes in real time.

### 6. Pause / Leave / Resume

Either partner can pause. A paused session refuses swipes from both partners until either of them taps Resume.

Either partner can leave.

If one partner disconnects, or has finished the deck and gone away (P-2, decided 2026-12-05):

- Nothing pauses. Psync is asynchronous inside its window: the partner still swiping keeps going, and decisions resolve when both have finished, when either ends it, or at the deadline.
- State is preserved; the partner who left picks up where they were.

A session has 24 hours from the deal (activation). Pausing does not extend it.

### 7. Complete

Session ends when:

- Both partners finish the deck.
- Either partner ends the session.
- Session expires.
- Partner link ends.

After completion, Pynapli creates a session recap and any eligible matches.

### Eligibility and enforcement (P-1)

A dealt card is checked again on every deck read, on every swipe and at resolution, with one rule (`psyncInvalidTargets`):

- The target must still pass Swipe's own eligibility rule (`SwipeTargetEligibilitySql`, the same SQL solo Swipe checks at action time): active, not deleted, not in the quarantine or terminate risk tier, profile visible, Swipe visible, not incognito, not hidden while traveling. No radius or location check: the deal fixed those.
- Neither partner may block the target, be blocked by them, have hidden them, or have reported them.

A card that fails the rule:

- Drops from both partners' decks.
- Is refused on submit with `PSYNC_INVALID_CARD`, before a Pineapple Like is spent.
- Is skipped at resolution: nothing is delivered and no match is made. A Pineapple Like spent on it is refunded by the usual sweep, because no `swipe_actions` row exists for it.

Someone hiding from either partner with "Hide from people you know" is dropped for the couple too (see "Privacy and retention (P-5)").

Deck counts and completion count only valid cards. The deck size is the dealt size minus every dropped card, answered or not, the same for both partners (P-5 M8); an answer on a dropped card counts toward neither partner's progress.

That count is live only while the session is active or paused. Completion freezes the count under the session lock (`psync_session_participants.final_dropped_unanswered`, V157; one value on both rows), and an ended session reads the frozen value. So re-fetching an old session never reveals that a target later went incognito, off Swipe, was banned or deleted, or was blocked or hidden. A cancelled session never completes and shows the configured deck size.

A partner who unmatched the target, or was unmatched by them, mid-session (S2-1) has their like on that target treated as never sent at resolution: not delivered, no match, and a Pineapple Like is refunded by the sweep. That leaves the other partner's like lone, so it is not delivered either (F1, P-3). The card stays on the deck; the deal already excludes pairs that unmatched before it.

A participant has finished when every card still on the shared deck is answered. The session completes once both have finished. This check runs:

- after each swipe;
- on a refused swipe;
- on every deck read.

So a session whose last owed card dropped resolves without waiting for its deadline.

Psync swipes have solo Swipe's actor checks:

- `RISK_RESTRICTED` (403) for the quarantine and terminate tiers;
- the `SWIPE_ACTION` rate limit, `RATE_LIMITED` (429).

Both run before anything is read or spent.

Participant standing:

- An admin ban or lock (`enforceAccountStatusWithAudit`) cancels every live session of the member, as account deletion and a gender change do. So does an admin tier set to quarantine or terminate (`setRiskTierWithAudit`).
- A cancelled session never resolves, so neither partner's swipes in it are delivered, together or alone. Spent Pineapple Likes are refunded by the sweep.
- Lock order: a completion holds its session row while its `swipe_actions` / `matches` inserts take FOR KEY SHARE on the member's `users` row. So the ban and lock hold `users` only with FOR NO KEY UPDATE (`lockUserStatus`), and account deletion cancels Psync sessions before it nulls the member's UNIQUE identity columns. Either way the cancel can wait on a completion without deadlocking it.
- There is no push or realtime delta; the partner's next fetch shows `cancelled`.
- A risk tier reached automatically (`JdbcRiskRepository`) does not cancel. Instead, resolution gates each participant (`membersInGoodStandingAmong`): a participant who is not active, is deleted, or is in a restricted tier has no likes delivered and makes no match. Their partner's likes are then lone, exactly as if the gated partner had passed, so nothing is delivered (F1, P-3).

A Psync rank writes no solo Swipe deck session or cards (L6). Psync cards live only in `psync_session_cards`, so the solo dealt-card lookups (`RecentlyDealtLookup`, the solo action check) never see a Psync deal.

### Session lifecycle (P-2)

Deadlines:

- An invite, and a setup that is agreed but never started, lapses 24 hours after it was sent (`PSYNC_INVITE_TTL`). A day lets a partner in another time zone, or asleep, answer, and it frees the couple's one open-session slot within the same day.
- A started session has 24 hours from the deal: activation sets `expires_at = started_at + 24h` (`psyncSessionDeadline`), however long the invite took. The deal issues its card tokens with that same deadline, because every deck read re-issues them from the stored one.
- Pausing does not extend the deadline. One fixed deadline both partners can see is simpler than a clock that stops.
- A live or paused deck shows the time left calmly, in whole hours rounded down: "Ends in 5 h", "Ends in under an hour". No minutes or seconds, no ticking timer. This is the session window the couple plans around; the "never show a refill time" rule is about likes and does not apply to it. Nothing is shown before the deal, when the only deadline is the invite's.

No auto-pause (H5):

- There is no presence-based pause (the old 90 s sweep is retired, server and client).
- A partner's absence never pauses or blocks anything. A manual Pause still holds both partners, and either can resume it.
- V159 released the sessions the old sweep had paused. Nothing new pauses through `auto_paused_user_id` (V89); the new code only reads it to heal an old replica's auto-pause and clears it on any status change (see the deploy note). It can be dropped by a later migration once no replica runs the old code, in the same change that removes the heal (`PsyncLegacyAutoPause.kt`) and the clear in `setSessionStatus`.

An empty deal (M3):

- When both partners tap Start and nobody matches the agreed setup, the deal fails with `PSYNC_DECK_EMPTY`. Under the session lock the session stays `ready`, both Start taps are cleared, both approvals stand (the setup is still the one both agreed to), and `deck_empty_at` (V158) is set. Any other failed deal clears the Start taps too, without the mark.
- The other partner is told (`session_updated`), and both see `PsyncSessionDto.deckEmpty`: "Nobody matches your filters yet", with the deck size chips, Change filters, Try again and Cancel.
- Changing the filters or the deck size is an ordinary suggestion: the partner agrees again. A suggestion can now carry a deck size, checked like the one at create (1 to 50, capped by the couple's plan). A suggestion and a successful deal clear the mark.
- Before the deal `PsyncSessionDto.maxDeckSize` carries the plan's cap (the couple's plan: the best of both partners', RT-2 R12), so the deck-empty screen offers only the sizes the server will take, and no size row when there is no other size to pick. Null offers every size; the server still checks. The setup before the invite gets the same cap from `CurrentPsyncSessionDto.maxDeckSize` and offers only those sizes, defaulting to the largest one up to 25 (Free: 10), so the default Invite is never refused.
- A suggestion clears both Start taps as well as both approvals, as a location reset does, so a tap made for the old setup never deals the new one.
- The undo of a failed deal runs even when the request is cancelled mid-deal (non-cancellable), and only for the setup the deal was made from: `setup_version` (V160) goes up with every suggestion and location reset, so a late undo never marks, or clears the Start taps of, a newer setup.
- "Try again" is capped: each empty deal counts against both partners (`RateLimitedAction.PSYNC_EMPTY_DEAL`, 12 an hour), and past it a Start tap is refused with the generic `RATE_LIMITED` before it is recorded. Ordinary starts are never counted. The check fails open if the limiter is unreachable.
- The deal itself refuses a deck dealt from a setup that changed while it was being dealt (`setup_version` checked under the lock at activation).
- An agreed invite past its day is never dealt: start and the deal both refuse it under the lock when `expires_at` has passed, even before the expiry sweep reaches it, and the refused start closes it out (`expired`, both told).

Ending:

- "See results now" (after finishing the deck) ends the session for both partners, so it asks first in a sheet that says so (M13).
- Leave and decline decide under the session lock (L2). Leaving a session that went active since the caller looked resolves it, like any started session, so decisions are never dropped by a cancel. Declining is refused once the deck is dealt.

Deck size (L1):

- `deck_size` becomes the number of cards actually dealt, at the deal. Deck counts, completion and the recap's "Ended after X of Y" use the real deck, and P-1's per-participant drops and the frozen `final_dropped_unanswered` subtract from it. A session cancelled after the deal shows the dealt size; one cancelled before shows the configured size.

Unrecorded swipes (L3):

- When the server answers a swipe with `recorded = false` (an earlier decision on that card stands, or nothing was written), the client refetches the deck and shows the decision the server holds.

Session limit per couple (F3, founder decision 2026-12-05):

- Free 1 session a day, Social 5, Select unlimited, counted per couple: sessions the two partners took part in together that were dealt in the last 24 hours, whoever started them. Counted by the two people, not the link row, so unlinking and linking again does not reset it.
- The couple's limit is their shared plan's: plans are 2-for-1 for linked couples (MONETIZATION_SPEC "Linked Partner Benefit"), so both partners always have the same plan, and the couple never has to work out whose turn it is to start.
- The refusal (`PSYNC_SESSION_LIMIT_REACHED`) never says when the allowance frees up: "You two have used your Psync sessions for now. Upgrade for more."
- The deck-size cap and the Travel-mode gate are the couple's (RT-2 R12, 2026-12-08): one couple policy, the best of both partners' plans (`SubscriptionService.getCouplePolicy`), used for the deck cap, daily sessions, reach and Travel-mode Psync. A linked partner's subscription is already shared, but a promo or admin grant is per person; without this the limits depended on who started.
- Accepted residual, partner-hopping: the count is per pair of people, so a member who links with someone new starts a fresh allowance with them, about one extra session per new partner. The 7-day link cooldown caps how often that can happen. Flagged for the couple-linking and 2-for-1 hardening red team.

Deploy note (H5): during a rolling deploy, replicas still on the old code keep running the presence sweep until they drain, and can auto-pause a session after V159 ran. The new code heals this itself: a session read as `paused` with `auto_paused_user_id` set is released (back to `active`, column cleared, both partners told `session_resumed`) by the next deck read, swipe, session read or current-session read. A manual pause never sets the column, and any status change clears it, so a manual pause is never released this way.

Proof: `PsyncLifecycleP2IntegrationTest`, `PsyncStateHolderTest`, `PsyncSessionScreenTest`.

### Resolution and notifications (P-3)

Founder decision F1 (2026-12-06): Psync sends only likes both partners made.

At resolution, under the session lock and the Swipe pair locks:

- **Shared** (both partners liked the target in this session, and every gate below holds): each partner's like is written to `swipe_actions`, tagged with the session, and an unanswered one reaches the target's Likes You. Two pending likes fold into one "liked you together" card.
  - Together match: unchanged. The target is together-open and already likes at least one partner.
  - The target is not together-open but already likes one partner: that partner gets an ordinary match from their delivered like (any reciprocated like does). It is not a together match, is not recorded in `psync_session_matches`, and is not counted in the recap. The other partner's like waits in Likes You.
- **Lone** (anything else, including a like whose partner's like was gated out): stays private. No `swipe_actions` row, no match (even when the target already likes that partner), no push, nothing counted against the Free like cap. A lone Pineapple Like is refunded by the usual sweep.
- **Live Swipe decisions (M6)**: a live (not rewound) Swipe pass by either partner on the target means not shared, so nothing is delivered and no match is made. A live Swipe like by a partner who also liked in Psync stands for that partner's like: it is not written again, and a Psync Pineapple Like spent on top of it is refunded by the sweep. A Swipe like does not stand in for a missing or passed Psync decision.
- Solo passthrough matches are no longer made. `psync_session_matches` kind `solo`, `discovery_settings.share_psync_solo_matches`, `soloMatchCount` and `partnerSoloMatchCount` stay for older sessions; for a session resolved since P-3 they are 0 / null, and the client hides a zero.

"You both liked":

- When the second like on a card lands, both partners get a `both_liked` realtime delta (no card in it). The deck card carries a viewer-scoped `bothLiked`: true only when the viewer and their partner both liked it in this session. The action response carries `bothLiked` for the like that made it.
- The client shows a calm "You both liked <first name>." notice. Never for a lone like, a pass or a replay.

Pushes (no target's name or photo on any of them):

- `psync_deck_ready` to the partner who tapped Start first; `psync_partner_finished` to the partner still swiping when the other finishes; `psync_results` when the session completes. All three follow the partner-invites setting, open Psync, and are idempotent per session, recipient and kind (`<kind>:<session>:<recipient>`; V161 adds the kinds).
- `psync_results` recipients: never the partner whose own action completed the session (their last swipe, "See results now", leaving, or a deck read or refused swipe that found it finished): they are looking at the recap. So the other partner on a user-triggered completion, both when the deadline resolves a still-linked couple's session, and nobody when the session resolved because the partner link ended (an unlink puts a started session's deadline in the past; `Completed.partnerLinkActive` is read in the completion transaction). A couple who unlinked and linked again before the resolution reads as linked (the link row is reused). A session resolved after the link ended delivers nothing at all (P-5 L9b).
- Quiet hours drop `psync_deck_ready` and `psync_partner_finished` (time-sensitive, like the invite: held until morning they would point at a session long over); `psync_results` is held until quiet hours end, like any social push.
- The target gets one push per couple: every like and match a session delivers to them pushes under `psync_target:<session>:<target>` (`NotificationEventDraft.bucketed = false`, so the throttle bucket key does not replace it), so the first one delivered wins (a match first, else a Pineapple Like). The like throttle still applies. A push dropped for one partner at enqueue (a contact hide) leaves the other's. A push skipped at dispatch can leave the target with none for the pair: if the winning partner's like is rewound or retired before dispatch, the liveness check skips it, and the other partner's push was already collapsed into it. Accepted: the Likes You row stands.

"Hide from people you know":

- A Psync like is an interaction the target could observe only once it is delivered (a shared like, as its `swipe_actions` row tagged with the session, which the like clause of `ContactBlockInteractionSql` reads). A decision still in its session, and a lone like that is never delivered, never exempts a pair: the `psync_session_actions` clause is gone.
- `noteActToward` runs after a NEWLY completed resolution, for the delivered likes and the matches only (every completion path: last swipe, "See results now", leave, deadline or overdue resolve), never at submit. So a bind that lands mid-session is honoured while the like is private: the bound target is dropped for the couple (P-5 M8), so the shared like is not delivered and the bind holds. It runs post-commit (it takes the Swipe pair lock the completion holds), so a crash between the commit and the note leaves such a bind in place: the gap fails toward hiding, as Swipe's own post-commit call does.

"Already likes one partner" at resolution is the Swipe live-like definition (`SwipeLiveLikeSql.liveLikeExists`): not rewound or retired, and inside the 24-hour Travel tail, so an expired Travel like makes no match (P-3b R5).

Deploy note (P-3): completion and resolution changed, so deploy with no overlap between old and new server replicas. An old replica's `resolveMatches` still delivers lone likes (and makes solo matches), and an old match side-effect drainer pushes P-3 outbox rows under their per-effect keys, so the target can get two pushes for one couple.

Proof: `PsyncResolutionP3IntegrationTest`, `PsyncSessionServiceIntegrationTest`, `SwipeLikeCapReviewIntegrationTest`, `ContactBlockPsyncIntegrationTest`, `NotificationDispatchServiceTest`, `PsyncStateHolderTest`, `PsyncSessionScreenTest`.

### Liking back a couple (P-3b)

A couple's shared like is answered as the couple. "Answerable" for one partner: their session-tagged like on the member is live (Swipe live-like definition: not rewound or retired, inside the Travel tail), the partner is in good standing (active, visible, outside the quarantine / terminate tiers), and there is no unmatch, block, contact hide, profile hide or report between them in either direction.

One SQL rule (`SwipeAnswerableLikeSql`, review L2) says "this live like can be answered now" (live incl. the Travel tail, liker in good standing, no unmatch, block, profile hide or report either way) and is used by the feed's `likeBackAvailable`, the profile's Like back (R6), the individual like-back and both partners of R1/R2, so the app never offers a Like back the server refuses. Whether the pair is already matched, and "Hide from people you know" (it needs the viewer's token), are checked by each caller; each keeps its own refusal code.

R1, the couple's card (Likes You, one call):

- The client sends ONE `POST /v1/swipe/like-back` with `pairSessionId` (the card's session). The server checks the session has exactly the card's person and one other participant, not the member, then per partner: block, contact hide (either direction), and that the member's Likes You reveals the liker (`likeBackRevealsLiker`).
- One transaction takes the sorted Swipe pair locks for both partners and re-checks each partner. A pass the member made on a partner is replaced (the card is an explicit answer). Each answerable partner gets the member's like and a match (upsert); when both participants end up matched (now or earlier) and the couple's partner link is still active, the `psync_session_matches` together row is written (idempotent). `together_enabled` is not required here: answering the couple's card is the consent.
- If only one partner is answerable (the other unmatched, blocked, hidden, lapsed), the member gets an ordinary match with that one. Nobody answerable: `LIKE_BACK_NOT_AVAILABLE`, nothing written.
- Cost: ONE like from a Free member's daily cap per card, charged only when some ANSWERABLE partner is not already matched or liked by the member; none otherwise (for example A already matched and B's like lapsed, or B unmatched). A used-up cap answers `OUT_OF_LIKES` before anything about the partners is read; a cap that fills inside the transaction rolls everything back.
- After an unlink (review L4): the partners answered are still matched, as ordinary matches, with no together row.
- Pushes: each newly matched partner gets their MATCH announcement (outbox, `match:<matchId>:<recipient>`); the member who answered gets none.
- Response: `match` is the card's person when matched, `pairMatch` the other partner. The client names exactly who matched ("It's a match with Maya & Alex.", "It's a match with Maya.").

R2, an individual answer (a Swipe like, an individual like-back, the profile's Like back, an old client's two calls):

- If the person liked has a live session-tagged like on the member whose session partner also has one, and the member is together-open (`together_enabled`): the partner is matched too, in the same transaction (both pair locks taken, sorted), and the together row is written while the couple is still linked (after an unlink, the partner's match is an ordinary match). Skipped if the member has a live Swipe pass on that partner, either hides from the other ("Hide from people you know", either direction), or the partner is not answerable (lapsed, unmatched, blocked, profile-hidden or reported either way).
- Not together-open, or the pair not shown to the member (P-5 L9a: either partner's `partner_visibility` does not let the member see their partner, `psyncPairShownTo`): only the person answered is matched; the partner's like stays pending in Likes You.
- An individual like-back on someone already matched (not unmatched) returns the match: no charge, no announcement. So an old client's two calls charge ONE like when the member is together-open (the first call matched both, the second finds its match). When the member is not together-open, the first call matches only the card's person and the second is a new like-back on the other partner: TWO likes on Free, each partner announced once. A new client sends one call with `pairSessionId` and always pays one.

R3, the reveal: the couple's card is ONE row of the Free (1) / Social (10) reveal and both of its likes are revealed by it (`likeBackRevealsLiker` admits either partner). The card stays one row whatever each like's state. An unrevealed liker stays unrevealed.

R4, the card's state: the feed marks each like `likeBackAvailable` (false for a lapsed Travel tail, rewound or retired like, or one already matched) and `matched`. A couple's card offers Like back while either like can be answered, else reads as matched (either partner matched), else offers nothing.

R3 paging: a page is never more than its limit in rows. When a couple card folds a partner whose event sits past rows not yet shown, the cursor anchors at the last event of the consumed prefix and carries the folded partner's event id (`consumedEventIds`, omitted when empty), so the next page serves the rows in between and never repeats the partner.

R6, the profile: `PublicProfileDto.likeBackAvailable` is true when the viewer's Likes You would reveal an answerable, unmatched like from that person (`JdbcLikeBackOfferLookup`). The profile's Like back is an individual like-back, so R2 applies. On a capped plan the lookup always reads the viewer's revealed liker set (both reveal tabs, no early exit) and always runs the like check, so opening a profile costs the same whether or not that person liked the viewer; it is not a separately named profiling span. Not cached across requests (a stale set could offer a Like back the server refuses).

Deploy note (P-3b): ship the server before clients. An older server ignores `pairSessionId`, so a new client's single couple answer would match only the card's person. A `nextCursor` carrying `consumedEventIds` is rejected (`INVALID_ACTIVITY_CURSOR`) by an older replica, so deploy without overlap or accept a one-page refetch during the rollout.

Open (not P-3b):

- Couple-to-couple four-person matches: no dedicated match type. Since P-8 the together match opens the couple's group with the target, and the target brings their own partner through the ordinary partner invite (Chat Rules).
- A couple's liker is dealt past "Matches you" in Swipe like anyone: accepted, Likes You is the route and exempting them would leak likes.
- Stand-in Swipe likes (M6: a partner's standing Swipe like counted for their Psync like) carry no session, so they are not part of R1/R2.
- A couple split across a feed read (the partner's event outside the events read for that page, roughly twice the page limit) shows as two single likes.
- Review L3, accepted: `likeBackRevealsLiker` (and the R6 lookup) read the first page with `ACTIVITY_MAX_LIMIT`. A Social client paging Likes You with a small limit can, in that edge, see a couple split as two rows where the check sees one folded row (or the reverse), so the reveal check and the screen can disagree about one liker near the end of the 10-row reveal. The server stays the authority: a refused like-back answers `LIKE_BACK_NOT_AVAILABLE`.
- Review L5, accepted residual (pre-existing): a block made while a like-back or couple answer is in flight is not serialized with it (the block takes no Swipe pair lock), so the match can land just after the block; the block then hides the match and its conversation as for any blocked pair.
- Answering a couple's card leaves out a partner the member hides from with "Hide from people you know" (their own choice); a plain like-back on that person still goes through, since there the member acts on them directly.
- Accepted residuals (second review): the profile Like back check still runs a few more index probes when someone did like the member (microseconds, not measurable remotely); a like whose sender later hid or reported the member stays in Likes You without Like back, which reads the same as a lapsed or rewound like.
- Likes You paging reads the folded couple partners carried by the cursor again and drops them, so it widens the read by their count; a shrinking page (a capped plan's remaining reveal) never ends the feed early.
- The Swipe client celebration does not yet show `pairMatch`; the target sees the match in Activity and Messages.

Proof: `PsyncLikeBackIntegrationTest`, `PairLikeFoldTest`, `ActivityStateHolderTest`, `ProfileDetailStateHolderTest`, `ProfileDetailFavoritesInteractionTest`.

### Deck rules (P-4)

**Bounded decks.** A deck is 1 to 50 cards (`INVALID_PSYNC_DECK_SIZE` otherwise), capped by the couple's plan: Free 10, Social 25, Select 50 (`PSYNC_DECK_SIZE_NOT_ALLOWED`). It is dealt once, never extended; after a session the recap offers Start another session (within the per-couple limit).

**Strict filters, never relaxed (M2).** The couple agreed to a setup, so the deal holds to it exactly. The Psync path of the Swipe rank (`SwipeDeckQueryAction` with a Psync partner) returns the strict page and never runs the Swipe relaxation ladder (age, looking-for, lifestyle, verified, radius doubling), so no Psync card is ever `outsideYourFilters`. A short deck is dealt as is (`deck_size` becomes what was dealt, P-2 L1); nobody at all is `PSYNC_DECK_EMPTY` (P-2 M3).

**Widening is only ever suggested.** The deck-empty screen offers one tap, "Widen to <next step>": the next `DiscoveryRadiusSteps` step after the agreed radius (as the server snaps it) that is within the couple's reach. It goes through the normal suggest flow (`suggestFilters` with only the radius changed), so the partner approves it like any change. At the plan's farthest, short of the largest step, the screen says the plan reaches no farther and offers See plans; at the largest step it offers nothing. Change filters and Try again stay.

**The couple's reach (M2).** The couple's plan is the best of both partners' plans (2-for-1: a linked partner's subscription is the couple's plan, whoever pays; RT-2 R12: a per-person promo counts too). Select reaches the largest radius step (500 km). Free and Social reach the larger of the two partners' solo Swipe contact reaches (`DestinationReachPolicy`: at least 100 km, wider in a sparse home area), and 100 km where the policy isn't wired. The larger, so one partner's own blocks and hides (which shape their sparse radius) never set a value the other partner sees. The server says it before the deal as `PsyncSessionDto.maxRadiusMeters` (null without billing).
- Create and suggest **refuse** a radius beyond the reach (after snapping up to its step) with `PSYNC_DISTANCE_NOT_ALLOWED` (403, "That's farther than your plan reaches. Pick a smaller distance, or upgrade to reach farther."); the client offers See plans for it like the other plan limits. Refused, never clamped behind the couple's backs: what they agreed is what is dealt.
- The deal **checks again** and refuses the same way when the reach has shrunk since both agreed (a plan lapsed, the home area filled up): the Start taps are undone, the setup stays, and the couple picks a smaller distance or sees plans. Never clamped silently.
- A suggestion is checked against the plan only for a participant; anyone else gets the ordinary refusal, so the check never answers for a session the caller isn't in.

**Both-answered cards stay out for 30 days (M12).** A card BOTH partners answered (like, pass or Pineapple Like, any mix) in the SAME earlier session within the last 30 days is left out of the next deal: read before ranking (`PsyncSessionRepository.coupleAnsweredTargets`, passed as exclusions to the rank so they never take an oversampled slot) and dropped again after it. Only sessions **both partners answered all the way through** count (completed, each answered every dealt card): their results already told each partner what the other did with a card they liked, while after a session one partner left midway a missing card would say for the first time that the other answered it, so those cards come back. A decision only one partner made does not remove the card (the other never saw it decided), decisions the partners made in different sessions never add up, and a card neither reached comes back. After 30 days the card can be dealt again. Index: `idx_psync_session_actions_actor_target` (V162). Psync decisions stay in `psync_session_actions`: a pass or a lone like is never written to `swipe_actions` (only a shared like is delivered, P-3), so solo Swipe is unchanged. No leak: the exclusion only removes a card from the couple's own deck, on both partners' answers in a session whose results both have seen, so a missing card says nothing the results didn't already.

**In common per viewer (L4).** A Psync card snapshot stays tag-free (it is shared by both partners). Each deck read fills the target's own peek tags (lifestyle, experience, logistics, intents) from their profile (`peekTagsAmong`), the same for both partners, and each partner's screen compares them with that partner's own tags, so In common is per viewer and never shows one partner's tags to the other.

**Photos and live dots (L4).** The Psync deck prefetches the next cards' photos like Swipe (`SwipeImagePrefetchEffect`); card photos already re-issue the `v1-card-1080` rendition on each read when it is ready (else the original). While the deck is live, the client runs the presence socket on the Swipe surface for the top card, the next two and their partner minis (`PsyncPresenceStreamCoordinator`, the Swipe window). The server's Swipe presence watch scope covers the viewer's live Psync deck (`PsyncPresenceWatchLookup`: an active or paused session the viewer is in, cards dealt within 24 hours, still valid for the couple, not unmatched or hidden, and a partner mini only on a valid owner card), and nothing else; see SWIPE_IMPLEMENTATION_SPEC "Presence".

Open (not P-4):

- The setup screen's distance control is not yet capped by the plan reach before the invite; a Free couple picking more than their reach is refused with See plans on Send.
- A partner mini's live dot follows the presence socket only within the Swipe window (top three cards), like Swipe.

Proof: `PsyncDeckRulesP4IntegrationTest`, `PsyncStateHolderTest`, `PsyncSessionScreenTest`.

### Privacy and retention (P-5)

**One drop set for the couple (M8).** Whatever one partner sees about the shared deck, the other sees too, so comparing screens reveals nothing about the other's blocks, hides or contacts.

- The drop set is P-1's rule (`psyncInvalidTargets`: Swipe eligibility, blocks either way, hides and reports by either partner) plus everyone hiding from EITHER partner with "Hide from people you know" (`PsyncDeckCoordinator.hiddenFromAny`). The deal leaves those people out up front.
- A dropped card is off both decks, refused on submit for both, and never resolved: a like both partners made on it is not delivered (`resolveMatches(alsoDropped)`).
- The deck size is the dealt size minus every dropped card, answered or not, the same for both. The acted count in the action response counts answers on cards still on the deck only, so it never exceeds the deck size.
- The deal leaves out everyone hiding from either partner before the deck is cut, so only a hide that lands mid-session shortens a deck.
- Completion freezes one dropped count (`final_dropped_unanswered`, both rows), each partner's own answers on cards not dropped (`final_reviewed`, V163) and the both-liked count over cards not dropped (`final_both_liked`, V163). The recap reads these. V163 makes the dropped count of sessions completed before P-5 equal on both rows (the larger) and freezes their recap counts as they read at migration, reviewed capped at the equalised deck size.
- A completed session with NULL `final_reviewed` / `final_both_liked` (completed by an older replica after V163) reads safely: the recap counts the decisions still stored, so it reads 0 once the 90-day purge has deleted them. Its deck size reads the larger of the two rows' `final_dropped_unanswered`.

**Card snapshots and decisions are not kept forever (M11).** Nothing reads a dealt card's stored profile once its session has ended: the recap lists together matches from `psync_session_matches` and current profiles; the M12 exclusion, the refund sweep and the P-3b like-back read ids and decisions.

- 7 days after a session ended (completed, expired or cancelled), the retention worker cuts each card snapshot down to the target id (`MINIMISE_OLD_PSYNC_CARD_SNAPSHOTS`; marker `psync_sessions.cards_minimised_at`, V163).
- 90 days after it ended, the worker deletes the session's `psync_session_actions` and `psync_session_cards` together (`PURGE_OLD_PSYNC_DECISIONS`; marker `decisions_purged_at`). A session holding a Pineapple Like still owed back (never delivered, not yet refunded) waits for the refund sweep. The M12 exclusion looks back only 30 days, so it never misses a purged decision.
- Kept: the session and participant rows (with the frozen counts), `psync_session_matches`, delivered `swipe_actions` and the matches.
- Both steps run in batches, oldest first, skip locked rows and mark each session, so a rerun is a no-op. Each step has its own partial index whose predicate is the step's WHERE (V163 `idx_psync_sessions_retention_minimise`, `idx_psync_sessions_retention_purge`), so neither walks sessions it already handled.
- Account deletion (soft, so no FK cascade fires), in the deletion transaction after the live sessions are cancelled (`erasePsyncDataOf`): every card showing the member as the target is cut to the id; every card showing them as a partner mini loses the mini and the couple badge; the member's own Psync decisions are deleted. Their partners' recaps read the frozen counts, so they don't change.
- Lock order with the sweep: deletion runs once per request with no retry, so it first locks every ended session whose cards or decisions it writes (`ORDER BY id FOR NO KEY UPDATE`: it conflicts with the sweep's `FOR UPDATE` but not with the FK key-share a P-3b like-back takes when it writes a together row), then writes them. The sweep takes sessions with `SKIP LOCKED` and writes only the cards and decisions of sessions it holds, so the two never deadlock; deletion waits at most for the sweep's current batch.
- `psync_session_matches` rows are kept with the session (no retention step); an unmatch deletes the `matches` row and leaves `match_id` NULL.

**The recap re-filters on every read, per viewer (L8).** Each partner's list of together matches mirrors that partner's own Matches (`PsyncSessionRepository.recapGoneForViewer` plus the viewer's contact hides): an entry leaves when the target is globally gone (Swipe's eligibility rule, the deck's: banned, suspended, deleted, quarantined, hidden, incognito, off Swipe), or when the VIEWER's own relationship with the target ended (a block either way, a profile hide either way, the viewer's report, an unmatch, or the target hiding from the viewer with "Hide from people you know"). The other partner's blocks, hides, reports and unmatches are never read: if one partner blocks the target, the target leaves that partner's list only, as one partner's block ends only that partner's match. `togetherMatchCount` counts every together row of the session, never the filtered list: it never shrinks, and it can grow after completion when the target likes the couple back (P-3b writes a together row). The other recap counts are frozen.

**A hidden partner is never revealed (L9a).** The owner's `partner_visibility` (with blocks, hides and reports by either partner) now holds on every Psync surface, read live, by the deal's strictest rule (shown to BOTH session partners):

- The deck's partner mini and couple badge (`linkedPartnersShownToAll`: still the target's active linked partner, `CoupleVerifiedFilterSql.partnerShownToViewer` for both partners, and hiding from neither). A later `partner_visibility` change, unlink, block or hide takes the mini off both cards at once. The presence watch follows the same rule.
- The "liked you together" card in Activity (P-3b) folds only while both partners' `partner_visibility` lets the recipient see their partner; otherwise each like shows on its own.
- Resolution's together match needs the pair shown to the target too (`psyncPairShownTo`, read per target after that target's ordinary matches are made, so a `matches_only` partner the target has just matched counts as shown). Not shown: each partner the target already likes gets their ordinary match, with no together row.
- The together-match moment pairs the couple only on the same condition; otherwise each match is its own moment.
- P-3b counts the two as a pair toward a member only on the same condition (`psyncPairShownTo`, read in the transaction): R2's mirror (a Swipe like or individual like-back on one partner also matching the other) does nothing otherwise, so only that partner is matched, the other's like stays answerable and no together row or `pairMatch` is written. A pair like-back whose `pairSessionId` was cached while the card was folded answers the card's own person as an individual like-back once the pair is no longer shown (`PairLikeBackResult.pairNotShown`); the client names exactly who matched, as for any partial answer.

**An unlink mid-session delivers nothing (L9b).** Shared likes are the joint decision of a couple. When the link has ended by the time a started session resolves, it still completes (frozen counts, recap), but no like is delivered, no match is made and no together row is written. Spent Pineapple Likes are refunded by the usual sweep (no `swipe_actions` row). A couple who unlinked and linked again before the resolution reads as linked (the link row is reused): accepted.

Accepted residuals:

- A contact hide landing mid-session takes the card off the other partner's deck too. That partner may still see the person in solo Swipe or the Grid, which hints at a tie between the person and the couple. Accepted: it is rare and ambiguous, and per-viewer counts (the alternative) leaked to the partner on every session.
- A partner mini needs the strictest of both partners (shown to both), so a mini shown on the Grid may be absent on Psync. Ambiguous across several causes; accepted.
- The recap's `togetherMatchCount` never shrinks, while its list drops entries per viewer, so the gap between them can stand for a target who went incognito, turned Swipe off or travels hidden, or for the viewer's own report (a report does not remove the match from Matches). Accepted: the list says nothing about the other partner, and global state is the same for both partners.
- In the recap filter a profile hide counts only when the viewer made it (one-way, as on Grid and Swipe); a block counts either way.
- Removed in P-8: the messaging partner-offer de-duplication (offers only in the first of a together match's two conversations) is gone, since a together match now opens one group. A together row written while the pair was shown still stays if a partner later hides their partner; the group it made stays too (the target already knows the pair).

Deploy: V163 takes ACCESS EXCLUSIVE on `psync_session_participants` and `psync_sessions` briefly and builds its indexes non-concurrently (fine at today's scale). Deploy with no overlap between old and new instances: an old instance completing a session after V163 leaves `final_reviewed` and `final_both_liked` NULL (read safely, above).

Open (not P-5):

- "Bring your partner" in Chat ignores `partner_visibility` on purpose (Chat Rules).
- The partners' own decisions about a deleted target stay (an anonymised id) until the 90-day purge.
- A legacy session's equalised dropped count is the larger of the two, so one partner's old deck size can read one or two smaller than it did.

Proof: `PsyncPrivacyP5IntegrationTest` (incl. the V163 backfill run from the migration file), `PsyncLikeBackIntegrationTest` (P-5 L9a cases), `ContactBlockPsyncIntegrationTest`, `PsyncEligibilityEnforcementIntegrationTest`, `PsyncDeckRulesP4IntegrationTest`.

### Scale (P-6)

No product rule changes: every P-1 to P-5 rule holds as written above. No API, DTO or migration change.

**Only the background worker sweeps every session (M9).**

- `PsyncSessionExpiryWorker` is the one global close-out: it resolves every started session past its deadline (or whose partner link ended), expires every invite or agreed setup past its day, and runs the Pineapple Like refund sweep. It ticks every 30 s plus up to 30 s of jitter, one replica per tick (`PostgresJobLock`, job `psync-session-expiry`). `runOnce()` runs one tick.
- A request closes out only the caller's own sessions (`PsyncLifecycleActions.expireStaleFor`): the current-session read, the session read, create (so a lapsed invite never holds the couple's one open-session slot), accept, decline and suggest (so a lapsed invite never revives), a refused Start on a lapsed invite (P-2: closed out, both partners told), and a deck read or swipe on a session past its deadline. A poll with nothing stale makes two cheap reads (the caller's overdue started sessions, and an unlocked probe for a lapsed setup) and opens no transaction.
- Each close-out fires once, whichever path gets there first. Expiry locks the rows in id order and re-checks them under the lock, so only the transaction that flips a session returns it and sends its delta (since AC-6, plan AC-9, no `psync_expired` card: the lapsed invite simply leaves Requests). A started session is resolved under its row lock; only the completion that actually resolved it (`newlyCompleted`) announces it (outbox effects, refund sweep, `session_completed` delta, `psync_recap` cards, the results push). A racing resolution of an already completed session sends nothing.
- Refunds: a resolution sweeps as it is announced, and so do decline and leave. An expired session never started, so it holds no Pineapple Like. A started session cancelled elsewhere (account deletion, a ban, a gender change) is refunded by the worker's next tick, up to a minute later; no read sweeps.

**Resolution reads its gates in set-based queries (M10).** After the Swipe pair locks are taken, `resolveMatches` reads, once for every shared candidate still valid (`PsyncResolutionReads.kt`): blocks either way with either partner, unmatches, the target's live like on each partner, "Who can like me" for each partner, and together-open. Each is the single-pair rule it replaces over targets × partners, with the same SQL fragment; nothing resolution writes changes any of them for another target. The pair-shown check (`psyncPairShownTo`) stays per target, after that target's ordinary matches are made (P-5 review 2), and writes stay per target, in the same order. For a 50-card deck with 20 shared likes, the reads under the locks drop from 167 (8 per target who likes neither partner, plus 7 per session) to 12, plus one pair-shown read per together-open target who already likes a partner; the 40 pair locks and the per-target writes (2 delivered likes, plus 1 to 3 match upserts and the together row when the target already likes a partner) are unchanged. The deck read and the completion counts were already set-based (no per-card queries).

Open (P-6): the pair locks are one statement each (2 per shared target); the post-commit contact-hide note (`noteDeliveredActs`) takes a pair lock per delivered pair on its own connection; the refund sweep is still a global claim, run by the worker and by any announced resolution.

Proof: `PsyncScaleP6IntegrationTest` (M9: a read leaves another couple's sessions to the worker; the caller's own reads as closed at once; worker and read in either order, or racing, announce once; the refused Start. M10: batched reads equal the single-pair reads for every gate; the batched and per-target resolutions, run side by side and rolled back, give the same matches, delivered likes and rows for four `partner_visibility` setups; the explicit outcome per target; the read count is the same for 2 and 12 shared likes), plus every earlier Psync suite unchanged.

## Psync Filters

Psync filters are the Swipe filters (`SwipeDeckRequestDto`), not Grid filters. Every filter is free (founder decision 2, 2026-11-26). Lifestyle tags need the suggester age-verified (`AGE_VERIFICATION_REQUIRED`) and the other partner too (`PSYNC_PARTNER_AGE_VERIFICATION_REQUIRED`), on create and on every suggestion, because both partners swipe the deck. A deal ignores `showEveryone` (always "Everyone"); "Who can like me" is still enforced on the deal and at resolution.

Rules:

- Filters apply to the shared deck; both partners approve the final setup.
- The initiator's filters and location are the shared rule; the other partner's own radius and dealbreakers are not applied.
- Nobody blocked either way, hidden or reported by either partner, or hiding from either partner ("Hide from people you know"), is dealt (P-1, P-5 M8).
- **A candidate's linked partner follows the strictest of the two views** (founder decision, 2026-11-26, G2-1 residuals). The deck is one deck shown to both partners, so a candidate's partner mini (and the couple-verified badge, which needs it) shows only when that partner may be shown to BOTH session partners. The same holds for whether the candidate counts for `Linked` (and for `Singles`, the complement) and for `Verified couples only`. The check is `CoupleVerifiedFilterSql.partnerShownToViewer` for each partner: no block either way, not hidden by that partner, and the owner's `partner_visibility`. Verified only means both partners are verified; matches only means the owner matched both. The candidate's partner must also not hide from either partner. Otherwise partner B could learn from a mini-less Linked card, or from a mini granted only to A, about a partner the profile hides from them.
  - Code: `SwipeService.queryDeckForPsync(initiator, partner, …)` passes the partner as a co-viewer to the Swipe rank, the linked-only candidate lookup and the deck hydration (`LinkedPartnerFilterSql` / `CoupleVerifiedFilterSql` with two viewers).
  - Proof: `PsyncPartnerVisibilityIntegrationTest`.

## Target Consent

A together-mode match requires consent from the target user.

Do not assume that because someone liked one partner, they are open to both.

Target consent is `discovery_settings.together_enabled` (together-open), or answering the couple's card in Likes You.

Psync together match requires:

1. Partner A likes target in Psync.
2. Partner B likes target in Psync.
3. Target is together-open (`together_enabled`), already likes at least one partner, and is shown the pair (P-5 L9a).

If the target is not together-open and likes only one partner, that partner gets an ordinary match from the couple's shared like; there is no together match (P-3).

Answering the couple's card in Likes You is consent to the couple: it matches both partners as a together match, whatever `together_enabled` says (P-3b R1). An individual answer matches the other partner too only when the target is together-open and the pair is shown to them (P-3b R2, P-5 L9a).

## Match Outcomes

### Together Match

Condition:

- Both partners liked the target (a shared like).
- Target is together-open, already likes at least one partner and is shown the pair; or the target answered the couple's card (P-3b R1).

Result:

- Psync Together Match appears in Activity.
- Both linked partners can see the together match.
- One group conversation of the couple and the target opens (P-8, founder decision F2; Chat Rules). The together match is the consent for these three; anyone else joins only by the ordinary partner invite with its accepts.

### Solo Passthrough Match (retired, P-3)

A like one partner makes alone is never delivered (F1), so solo passthrough matches are no longer made. Sessions resolved before P-3 keep theirs, private to the matching partner unless they opted into `share_psync_solo_matches`.

### No Match

Condition:

- Either partner passed (in Psync, or with a live Swipe pass), or the like was lone.
- The target has not liked either partner yet (the shared likes wait in their Likes You).

Result:

- No match and no chat.
- No partner notification beyond the recap's counts.

## Chat Rules

Psync does not silently add anyone to a chat.

Partner invite rules still apply:

- No silent partner adds.
- Anyone can leave.
- Private album access is separate.
- Blocks override all match/chat state.

P-8 (founder decision F2): a together match opens ONE group conversation holding both partners and the
target (two match rows, one `psync` group, no invites; MESSAGING_SPEC "Psync couple group"). The together
match is the consent of all three, so this is not a silent add: nobody outside the trio is ever placed in
it. It keys on the together match as recorded at match time (the `psync_session_matches` together row and
the session's two partners; the newest when several name the pair), never on `pairSessionId`, and does not
depend on anyone's partner visibility. Made in match delivery under both pair locks, once per trio,
whichever path made the match (resolution, P-3b like-back, R2 mirror); when a block, unmatch, contact
hide, account state, or the couple no longer being actively linked to each other (as the R2 mirror
requires) rules the group out at that moment, each still-matched pair gets its ordinary 1:1 instead. A
group made earlier stays after a later unlink (everyone in it already knew). It lives while the target
and at least one partner are in it.

- **Unmatch:** from the group the target ends the matches with the partners still in it (both, normally)
  at once and the group is gone; the app says "Unmatch this couple?" and offers no combined report there
  (reporting one person stays on the message and profile paths). A partner ends only their own and leaves,
  so the other partner and the target keep talking; a partner who already left keeps their match.
- **"Bring your partner":** neither partner is offered the other (both are in); the target is offered
  their own partner, so couple + couple reaches four by the ordinary invite and accepts. Each invitee's
  accept counts only for the group as it was (MESSAGING_SPEC "Several invites at once"). RT-1 (2026-12-08):
  a fourth person joins only after every active member other than the inviter approves (both partners,
  for the target's partner), and any one decline keeps them out; a newcomer, or a partner who left and
  is re-invited, reads the group only from when they joined (founder decision D2).
- **Before P-8:** together matches made earlier keep their two 1:1s; the old "offers only in the first
  conversation" de-duplication is gone, so each of those offers like any match.

An ordinary match from a shared like (P-3) is that partner's own conversation; the other partner is not included and may be invited later if chat permissions allow. The target answering the couple later follows "Liking back a couple (P-3b)": answering the couple's card matches both (a together match, in the couple's one group since P-8), an individual answer matches the other partner too only when the target is together-open, and a partner who can't be answered is left out with honest copy.

## Privacy Rules

Swipes:

- Individual swipes are private during the session.
- Do not expose swipe-by-swipe history to partner by default.

Session recap:

- Shared recap can show aggregate counts.
- Do not show which partner liked/passed each profile unless both opted into that later.

Lone likes:

- Never leave the couple: not delivered, not matched, not counted (F1, P-3).

Linked partner:

- Psync ends if partner link ends. A started session resolved after the link ended delivers nothing (P-5 L9b).
- Historical recaps stay visible with their frozen counts; card snapshots are cut to ids after 7 days and decisions deleted after 90 (P-5 M11).

## Session Recap

Use recap, not score.

Show:

- Profiles reviewed
- Both-liked count
- Together matches
- Solo matches for current user (older sessions only; hidden when zero)
- Session date/time
- Filters used, summarized

Example:

- 25 profiles reviewed
- 6 both liked
- 2 together matches

Do not show:

- Psync Score
- Compatibility percentage
- Public "in sync" badge
- Partner performance comparison
- Pressure-inducing language

The `psync_recap` Activity card opens the recap.

## Activity Integration

Activity should include:

- Psync invite received (listed and badged only while the invite is open: unanswered and unexpired)
- Psync together match
- Psync session recap (listed only while the two are still linked to each other)

Activity should not expose:

- Individual private swipes
- A partner's lone likes
- Partner's private Activity

Psync cards (invite, recap) sit in Activity's Requests tab; an invite leaves once answered, canceled, lapsed or unlinked, and there is no "started" or "expired" card (AC-6, plan AC-9); together matches reach Matches and Messages like any match.

## Monetization

Psync is available on every plan; the couple's plan is their shared 2-for-1 plan (each entitlement includes the partner's subscription; RT-2 R12: the better of the two partners' policies, so per-person promos count).

| Plan | Sessions per couple (rolling 24 h) | Deck size | Travel-mode Psync | Distance reach |
|---|---|---|---|---|
| Free | 1 | up to 10 | no (`PSYNC_TRAVEL_NOT_ALLOWED`) | the larger partner's solo contact reach (at least 100 km) |
| Social | 5 | up to 25 | no | the larger partner's solo contact reach (at least 100 km) |
| Select | unlimited | up to 50 | yes | 500 km |

- Every filter is free on every plan.
- Pineapple Likes in Psync spend the actor's own inventory (any plan); a lone or undelivered one is refunded.
- Psync likes never count against the Free like cap: only shared likes are delivered (F1, P-3), and a lone like never leaves the couple.

Do not paywall:

- Leaving a Psync session.
- Rejecting a Psync invite.
- Privacy controls.
- Blocking/reporting during Psync.

## Backend Model

Ktor owns Psync state (`server/.../psync`). Tables: `psync_sessions` (status `invited | configuring | ready | active | paused | completed | expired | cancelled`, filters, deck size, deadline, location), `psync_session_participants` (consent, approval, Start tap, frozen counts), `psync_session_cards` (dealt snapshot, token hash), `psync_session_actions` (one private decision per actor and card), `psync_session_matches` (together rows; legacy `solo`). Delivered shared likes are `swipe_actions` rows tagged `psync_session_id`.

## API Shape

Every route, DTO and error code: API_CONTRACT_SPEC "Psync". Rules:

- Server validates the active partner link, both approvals, target eligibility and deck bounds.
- Server makes the matches and writes the Activity events.

## Realtime

`/v1/psync/stream` sends convenience deltas (`PsyncRealtimeDeltaDto`, session id and type only); HTTP stays canonical:

- `session_updated`: the setup changed before the deal (invite, accept, decline, suggestion, cancel, expiry, empty deal);
- `partner_started`, `session_active`, `partner_finished`, `session_completed`, `session_paused`, `session_resumed`, `nudge`;
- `both_liked` (P-3): on the second like of a card, to the two partners only; carries no card.

Do not stream partner swipe choices in real time.

Nudge: optional, one per 60 seconds (`PSYNC_NUDGE_COOLDOWN`), a subtle notice only; never shame the lagging partner.

## Edge Cases

| Scenario | Behavior |
|---|---|
| Partner declines invite | Session cancelled; initiator notified neutrally |
| Partner ignores invite | Invite expires |
| Partner goes offline, or finishes and leaves | Nothing pauses; the other keeps swiping and decisions resolve at the end (P-2) |
| Nobody matches the agreed setup when both tap Start | Back to `ready`, Start taps cleared, "Nobody matches your filters yet" for both, with a way to change the setup (P-2) |
| Partner link ends | A session not yet started is cancelled; a started one resolves with nothing delivered (no like, match or together row; Pineapple Likes refunded) and no "results are in" push (P-5 L9b) |
| Someone hides from one partner with "Hide from people you know" | Dropped for the couple: off both decks, never resolved, the same deck size for both (P-5 M8) |
| A target's `partner_visibility` stops allowing either session partner | Their partner mini and couple badge come off both cards; no "together" card or moment (P-5 L9a) |
| A partner changes gender (S2-4c review) | Every not-ended session they are in is cancelled, started or not, exactly as account deletion does: it never resolves, so no like swiped in it is delivered (spent Pineapple Likes are refunded by the usual sweep). No push; HTTP is canonical |
| One partner blocks target | Target removed/invalidated |
| Target blocks one partner | Target removed/invalidated |
| One partner reports target | Session can continue, target removed (deck, submit and resolution: P-1) |
| One partner hides target | Target removed from both decks, never delivered or matched (P-1) |
| Target becomes ineligible mid-session (banned, suspended, deleted, quarantined, hidden, incognito, off Swipe) | Target removed from both decks, refused on submit, skipped at resolution; a spent Pineapple Like is refunded (P-1) |
| A partner is banned, locked, or admin-set to quarantine or terminate | Every live session they are in is cancelled, as on deletion; nothing in it is delivered for either partner (P-1) |
| A partner falls into a restricted risk tier without an admin action | Their likes are not delivered and make no match at resolution; the other partner's likes are then lone and not delivered (P-1, P-3) |
| The last card anyone owed drops | Session resolves on the next deck read or refused swipe (P-1) |
| Session idle > expiration | An unstarted one expires 24 h after the invite; a started one is resolved 24 h after the deal |
| Deck exhausted | The recap, with Start another session (within the per-couple limit) |
| One partner likes, the other passes | Lone like: nothing delivered, no match, a Pineapple Like refunded (P-3) |
| Either partner has a live Swipe pass on the target | Not shared: nothing delivered, no match (M6, P-3) |
| Accepted residual: Psync target pushes and the like throttle (P-3) | The LIKE throttle's check-then-insert race reopens for Psync pushes only, since their key is the session's, not the throttle bucket's |
| Accepted residual: a partner's standing Swipe like (M6, P-3) | The target may get the standing Swipe like's push plus the Psync push, unless the throttle collapses them |
| Accepted residual: "You both liked", then a Swipe pass (P-3) | A partner can see "You both liked", then Swipe-pass the target to cancel delivery. The reveal is allowed; the cancel is their own Swipe decision |
| Accepted residual: the Free like cap (P-3) | Shared Psync likes don't count against it, bounded by the per-couple session limit and the deck size |

## Copy Guidelines

Use:

- Start Psync
- Invite partner
- Review together
- Session paused
- Session recap
- Together match
- You both liked
- Leave session

Avoid:

- Couple score
- In sync percentage
- Partner compatibility score
- Couple account
- Shared profile
- Hot together
- Play together now

## Implementation Checklist

- [ ] SEC-7 (2026-12-12, written, not yet run):
  - Creating a session takes the partner link `FOR SHARE` and refuses `PSYNC_NO_LINKED_PARTNER` once it
    has ended.
  - Unlink and blocking your partner lock the link, then the pair's live sessions, and cancel or end
    them in the same statement. Nothing created or dealt in a race survives the unlink.

- [x] Psync session model exists. (PS-1: `V63` `psync_sessions` + `psync_session_participants`; `com.pynapli.server.psync`.)
- [x] Both partners must consent before start. (PS-1: invite → accept; both `approved` required to reach `ready`; deny/leave → `cancelled`. Ktor-owned status machine.)
- [x] Filters can be suggested before start. (PS-1: `suggest-filters` replaces the agreed filters, resets both approvals except the suggester, status → `configuring`; both must re-approve to return to `ready`.)
- [x] Deck is bounded. (PS-2: `V64` `psync_session_cards`; deck generated once when both partners `start`, oversampled ≤60 then bounded to `deck_size`.)
- [x] The deck respects both partners' history. (The couple rank runs on the agreed filters strictly; the deal then drops anyone EITHER partner has a live Swipe decision on, is already matched with, or has reported, alongside either partner's blocks and hidden profiles, everyone hiding from either partner (P-5 M8), and cards both partners answered all the way through in an earlier session within 30 days (P-4 M12). A rewound decision does not exclude. The second partner's distance radius and dealbreakers are not applied: the agreed session filters are the shared rule.)
- [x] Same ordered deck is served to both partners. (PS-2: deck snapshot persisted as JSONB; `getDeck` serves the same ordered cards to both, reissuing deterministic HMAC card tokens.)
- [x] Swipes are private during session. (PS-2: `psync_session_actions`, one decision per actor+target; `getDeck` carries the caller's OWN action only — a partner's choices are never exposed.)
- [x] Together match requires target consent. (Together match needs both partners' likes, target `discovery_settings.together_enabled`, target reciprocation (a live like on at least one partner) and the pair shown to the target (P-5 L9a); otherwise a partner the target already likes gets an ordinary match from the shared like (P-3).)
- [x] Solo passthrough is private by default. (Retired by P-3: lone likes are no longer delivered, so no new solo matches. PS-3: solo match is the liking partner's standard match; the recap's `soloMatchCount` is always the VIEWER's own. PS-6d: opt-in `discovery_settings.share_psync_solo_matches` lets a partner surface their solo count to the other via `partnerSoloMatchCount` — null unless they opted in.)
- [x] Psync likes reach the target only when both partners liked (F1, P-3). (On completion each partner's like of a shared target is written to `swipe_actions`, tagged `psync_session_id` (V80), and an unanswered one appears in the target's Likes You as an ordinary like from that individual; the target answering later follows "Liking back a couple (P-3b)" (the couple's card matches both in one call; an individual answer matches the other partner too when the target is together-open). Passes are never delivered; a dropped target delivers nothing; a live Swipe pass by either partner stops both likes, and a partner's live Swipe like stands in for their Psync like (M6). Reciprocity uses the Swipe definition of a live like: Pineapple Likes count, rewound likes don't. When both partners liked the same person, each delivered like carries the other partner and the session (`activity_events.metadata` `pairUserId`/`pairSessionId`), and the target's Activity folds the two into one "Maya & Alex liked you together" card; liking it back answers both in one call (P-3b), both matches in the couple's one group (P-8). A like one partner made alone is never delivered or matched (P-3).)
- [x] Ending a started session keeps what was decided. (A session that has a deck is never discarded. When a partner leaves or the 24h deadline passes, it is resolved like a finished deck: shared likes made so far are delivered, matches resolve, and the recap is available with `profilesReviewed` counting what the viewer actually got through. Cards nobody reached are dropped, never treated as passes. A session past its deadline (24 hours from the deal, P-2) refuses further swipes. Only a session that never started is cancelled (decline, leave, unlink) or expired. When the partner link ends, a started session resolves with nothing delivered (P-5 L9b). `PsyncSessionExpiryWorker` runs the same close-out for every session every 30-60 s (P-6: reads close out only the caller's own), so a session nobody returns to is still resolved. A partner who drops off pauses nothing (P-2 H5).)
- [x] Pineapple Likes spend inventory in Psync. (A new Pineapple Like consumes one from the actor's `premium_inventory`, refused with `PINEAPPLE_LIKE_INVENTORY_REQUIRED` when none is left; an idempotent replay spends nothing. The spent row is stored on `psync_session_actions.consumed_inventory_id` (V81) and carried onto the delivered swipe like so a later Swipe rewind refunds it. A Pineapple Like that is never delivered (a lone like, a cancelled or unlinked session, a dropped target, or a partner's standing Swipe like) is refunded exactly once.)
- [x] Sessions are limited per couple. (`EntitlementPolicy.psyncDailySessionLimit`: Free 1, Social 5, Select unlimited, founder decision 2026-12-05 (F3). Counted as sessions the two partners took part in together that were dealt in a rolling 24 hours, whoever started them, under the couple's shared 2-for-1 plan; a declined, cancelled or expired invite costs nothing; over the limit, create returns `PSYNC_SESSION_LIMIT_REACHED` (403) with no hint of when it frees up. Accepting, declining, leaving and reporting are never limited. Built in P-2; unlinking and relinking does not reset it.)
- [x] The client deck is the shared Swipe card stack. (`PsyncSessionScreen` renders the dealt `SwipeCardDto`s through `SwipeCardStack`: photo carousel, drag-to-decide, the Swipe action buttons, and a profile peek hosted by the overlay with block/hide/report, after which the deck refetches. Swipes are optimistic and a refused one puts the card back. Deck photo links are re-issued on every read because the snapshot's signed URLs expire in 15 minutes; the same read re-checks the stored photos in one lookup, drops any no longer an approved, live public profile photo, and falls back to the original for a rendition no longer ready (S2-5b review). When a session ends the client follows it by id to its recap instead of falling back to the start screen.)
- [x] Setup and review exist on the client. (Before inviting, the initiator picks a deck size (10/25/50, only the sizes the couple's plan allows, `CurrentPsyncSessionDto.maxDeckSize`) and filters through the shared `SwipeFiltersSheet`. Both partners then see the same setup summary. The invitee can Accept, Suggest changes or Decline; a suggestion resets approvals, and the other partner is told "suggested changes" and must answer. Every setup change (invite, accept, decline, suggest, cancel, expiry) emits a `session_updated` realtime delta to the other partner so a waiting screen updates at once.)
- [x] Live controls exist on the client. (In the deck: Pause, and End session with a one-tap confirm, which resolves the session for both. Paused: Resume or End. After finishing the deck: Nudge, or See results now rather than waiting on a partner who has wandered off, behind a sheet that says it ends the session for both (P-2). After tapping Start the viewer sees they are waiting (`PsyncParticipantDto.started`) instead of the same button. A nudge is visible on both sides ("Nudge sent." / "<partner> is ready when you are.") and a `partner_finished` delta shows "<partner> has finished", never how they swiped. While the next move is the partner's, the screen refetches every 15 seconds, because the stream does not replay updates missed while the socket was down.)
- [x] Psync Activity cards and the recap are actionable. (Activity items carry `psyncSessionId`; invite/started/recap/expired read as Psync events instead of "interacted with you", the invite counts as unread, and invite/recap offer Open Psync / See recap (`psync_started`/`psync_expired` retired in AC-6, plan AC-9), which opens that exact session even if another is live. The recap says when a session ended early, lets the viewer open a together match's profile, shows the partner's solo count when shared, and offers Start another session. Without a linked partner the screen says so and points to the profile; a tier refusal offers the plans.)
- [x] Location context is explicit. (The deck is dealt around the initiator, at their Travel mode destination when one is active. `psync_sessions.travel_location_id` + `location_label` (V82) record it at create; both partners see "Within 25 km of you / of Pat / of Las Vegas, Nevada (Travel mode)". If the initiator's travel state changes before the deck is dealt, start returns `PSYNC_LOCATION_CHANGED`, the session goes back to `configuring` with both approvals and Start taps cleared, and both are told. Travel-mode Psync is Select-only (`PSYNC_TRAVEL_NOT_ALLOWED`). Delivered likes carry the travel row, so the 24-hour travel like tail applies. Not yet: `TravelRegionPolicy` verification for the non-travelling partner.)
- [x] Session recap exists. (PS-3: `GET .../recap` + `POST .../complete` return aggregate counts — profiles reviewed, both-liked, together matches, viewer's solo matches, dates, filters summary — recap not score.)
- [x] Psync Score does not exist.
- [x] Either partner can pause/leave. (PS-1: `leave` before the deck starts → `cancelled`; leaving a started session resolves it, see below. PS-2: `pause`/`resume` round-trip `active↔paused`; actions are refused while paused.)
- [x] Partner link ending ends the session. (PS-6c: `JdbcProfileLinkRepository.unlinkCurrent` atomically ends any non-terminal `psync_sessions` for the unlinked `partner_link_id` via a data-modifying CTE: one that never started is cancelled, a started one has its deadline moved into the past so it is resolved, delivering nothing since P-5.)
- [x] Blocks/reports invalidate targets. (PS-2: deck generation drops anyone blocked/hidden by either partner. PS-3: match resolution skips a blocked target. PS-6b: a block applied MID-SESSION removes the target from the live deck for both partners — `getDeck` filters anyone blocked/hidden by either partner — so it can no longer be acted on.)
- [x] Eligibility and enforcement hold for the whole session (P-1, built 2026-12-05; see "Eligibility and enforcement (P-1)"). Implemented:
  - Swipe's eligibility rule plus blocks, hides and reports, applied on deck read, submit and resolution.
  - Counts and completion over valid cards only.
  - The solo risk and rate-limit checks on submit.
  - Admin ban, lock and restricted tier cancel live sessions.
  - Per-participant standing gate at resolution.
  - A Psync rank writes no solo deck rows.
  - Review fixes: an ended session's deck size is frozen at completion (V157); a like from a partner unmatched with the target is never delivered; a ban or deletion can't deadlock a completion; one deck-scoped drop read per deck read and submit.
  - Proof: `PsyncEligibilityEnforcementIntegrationTest`, `SocialActionRiskCoverageTest`.
- [x] Session lifecycle and completion (P-2, built 2026-12-06; see "Session lifecycle (P-2)"). Implemented:
  - no auto-pause (H5): a partner's absence never pauses or blocks; a manual Pause stays; V159 releases old auto-pauses;
  - 24 hours from the deal, the invite lapsing 24 hours after it was sent, and a calm "Ends in N h" on the deck (M1);
  - an empty deal back to `ready` with the Start taps cleared, `deckEmpty` for both, and a deck size in a suggestion (M3, V158);
  - "See results now" asks first (M13);
  - `deck_size` set to the cards dealt (L1);
  - leave and decline decided under the lock (L2);
  - the client reconciles `recorded = false` (L3);
  - the session limit per couple under the shared 2-for-1 plan (F3);
  - review fixes: an old replica's auto-pause heals itself; a failed-deal undo survives cancellation and is scoped to its setup (V160); a suggestion clears Start taps; a lapsed invite is never dealt; empty-deal retries are capped; the deck-empty screen and the setup before the invite offer only the plan's deck sizes; the deal refuses a setup changed meanwhile.
  - Proof: `PsyncLifecycleP2IntegrationTest`, `PsyncStateHolderTest`, `PsyncSessionScreenTest`.
- [x] Resolution and notifications (P-3, built 2026-12-06; see "Resolution and notifications (P-3)"). Reviewed, all suites green, emulator Psync QA passes in both roles (including the "You both liked" notice):
  - only shared likes are delivered (F1); a lone like is not delivered, matched, capped or pushed, and a lone Pineapple Like is refunded;
  - a live Swipe pass by either partner stops delivery and the match (M6); a partner's standing Swipe like stands for their Psync like, and a Pineapple Like spent on top of it is refunded once;
  - the "You both liked" `both_liked` delta, viewer-scoped `bothLiked` and the client notice;
  - deck ready, partner finished and results pushes, idempotent (V161), and one push per couple to the target under `psync_target:<session>:<target>` (M4/M5);
  - review fixes: a lone Psync like no longer exempts a pair from "Hide from people you know" (only a delivered like does; `noteActToward` moved from submit to the completion fan-out); deck ready and partner finished are dropped in quiet hours, results held; the results push skips the partner whose action completed the session and goes to nobody after an unlink;
  - Proof: `PsyncResolutionP3IntegrationTest`, `ContactBlockPsyncIntegrationTest`, `NotificationDispatchServiceTest`, `PsyncStateHolderTest`, `PsyncSessionScreenTest`.
- [x] Liking back a couple (P-3b, 2026-12-06; see "Liking back a couple (P-3b)"). Built 2026-12-06: reviewed twice, all suites green, emulator Activity, Swipe and Psync QA pass.
  - R1: one `like-back` call with `pairSessionId` answers the couple's card in one transaction (sorted pair locks), each partner gated, together row when both match, `together_enabled` not required, ONE like charged, each partner announced, the member not pushed; a partner who can't be answered is left out with honest copy;
  - R2: an individual answer (Swipe like, like-back, profile Like back) also matches the session partner when the member is together-open and the pair is shown to them (P-5 L9a); an already-matched like-back charges and announces nothing, so an old client's two calls announce each partner once and charge one like when the member is together-open (two when not: the second call is a new like-back);
  - review fixes: one shared answerable SQL rule (`SwipeAnswerableLikeSql`) for the feed, R6 and every like-back; R1 charges only when an answerable partner is new; the together row only while the couple is still linked; contact hides checked both ways in R1/R2; R6 does the same work whether or not a liker exists (no `profile.likeBack` span); a Likes You page never exceeds its limit (folded partners carried in the cursor); deploy the server before clients;
  - R3: the couple's card is one revealed row, revealing both; R4: `likeBackAvailable` / `matched` on feed rows; R5: resolution uses the Swipe live-like definition (expired Travel like makes no match); R6: `PublicProfileDto.likeBackAvailable`;
  - No migration. Proof: `PsyncLikeBackIntegrationTest`, `PairLikeFoldTest`, `ActivityStateHolderTest`, `ProfileDetailStateHolderTest`, `ProfileDetailFavoritesInteractionTest`.
- [x] Deck rules (P-4, see "Deck rules (P-4)"). Built 2026-12-06 (server, shared and Compose suites green; emulator Psync and Swipe QA pass):
  - M2: the deal is strict (no relaxation); a short deck is dealt as is; one-tap "Widen distance" is a suggestion within the couple's reach, See plans at the plan's farthest; create, suggest and the deal refuse a radius beyond the reach (`PSYNC_DISTANCE_NOT_ALLOWED`; at the deal the Start taps are undone); the reach is the larger of the partners'; `PsyncSessionDto.maxRadiusMeters`;
  - M12: cards both partners answered in the same earlier session both answered all the way through, within 30 days, are left out (before and after ranking); a lone decision or an unanswered card comes back; no `swipe_actions` for passes; V162 index;
  - L4: In common per viewer (peek tags read per deck read); next-photo prefetch; live dots through the Swipe presence socket and a watch scope covering the live Psync deck.
  - Proof: `PsyncDeckRulesP4IntegrationTest`, `PsyncStateHolderTest`, `PsyncSessionScreenTest`.
- [x] Privacy and retention (P-5, see "Privacy and retention (P-5)"). Built 2026-12-07:
  - M8: one drop set for the couple (contact hides by either partner included), the same deck size and acted count for both, frozen recap counts (V163);
  - M11: card snapshots cut to ids after 7 days, cards and decisions deleted after 90 (never while a Pineapple Like is owed back); account deletion erases the member from every deck history and deletes their decisions;
  - L8: recap matches re-filtered on every read per viewer (global state plus the viewer's own relationships, never the other partner's); `togetherMatchCount` never shrinks and can grow by a later like-back, the other counts frozen;
  - L9a: `partner_visibility` on the deck mini, the presence watch, the couple card, the together moment, P-3b R2's mirror and a cached `pairSessionId` (answered as an individual like-back);
  - L9b: an unlink mid-session delivers nothing; Pineapple Likes refunded;
  - Proof: `PsyncPrivacyP5IntegrationTest`.
- [x] Scale (P-6, see "Scale (P-6)"). Built 2026-12-07:
  - M9: the global expiry sweep runs only in `PsyncSessionExpiryWorker` (30-60 s with jitter, one replica per tick, `runOnce()`); reads, create and a refused Start close out only the caller's own sessions; every close-out's side effects fire once;
  - M10: resolution's per-target gate reads (blocks, unmatches, the target's likes, Who can like me, together-open) are set-based, read after the pair locks; the pair-shown check and the writes stay per target;
  - Proof: `PsyncScaleP6IntegrationTest`.
- [x] Docs and tests close-out (P-7). Built 2026-12-07 (suites green, nothing skipped):
  - this spec, API_CONTRACT_SPEC "Psync" (every route, DTO, error code and delta) and the audit row brought in line with the code; stale code comments fixed;
  - tests for the gaps the P-4 to P-6 reviews flagged: the presence watch (paused session, contact hides, unmatched / blocked / reported minis, the co-partner's hides and reports, a viewer who is only a card), the 30-day exclusion with a former partner, `DiscoveryRadiusSteps.nextWiderWithin`, the `pairNotShown` like-back charge, a one-partner contact hide in the recap, a hidden pair at resolution, R2 with `matches_only`, a relink before resolution, more M10 equivalence like states, the match-path read count, and a ban-cancelled refund via the worker;
  - Proof: `PsyncCloseOutP7IntegrationTest`, `PsyncCloseOutP7PrivacyIntegrationTest`, `PsyncScaleP6IntegrationTest`, `DiscoveryRadiusStepsTest`.
- [x] One group chat per together match (P-8, founder decision F2; see "Chat Rules"). Built 2026-12-07, not yet run through the gates:
  - V164: `psync` conversation origin, `psync_match_conversations` (one group per couple + target), `psync_group_rail_acknowledgements`;
  - creation in match delivery for resolution, P-3b like-back and the R2 mirror; idempotent in either effect order or with one effect; falls back to 1:1s when a block, unmatch, contact hide, account state or an unlinked couple rules it out; a still-owed group is made by the response, moment and recap lookups before they answer;
  - listed empty for all three, one rail item per person; Unmatch with the group's `conversationId` (the target ends both atomically, a partner ends their own and leaves); partner offers without the old dedupe;
  - the group id on the swipe/like-back response, the match moment, the recap and the Activity match row, only to members; clients open by id and fall back to the 1:1;
  - Proof: `PsyncGroupChatP8IntegrationTest`, `BringPartnerOfferIntegrationTest`, `PsyncSessionServiceIntegrationTest`, `ConversationStateHolderTest`.
  - Two-device Android QA passed 2026-12-07 (`scripts/android-psync-two-device-qa.ps1`). Open: web QA of the group; a block between two of the three leaves the third person a group one side can no longer read; a partner who left the group can be brought back by the other partner's ordinary invite.
- [x] Activity integration exists. (PS-4a: resolved together matches (and, before P-3, solo matches) replay into the existing match→Activity feed + realtime delta + MATCH push for both parties — a partner's private solo match never surfaces to the other. PS-4b: realtime session channel (`/v1/psync/stream`) + nudge (60s cooldown). PS-4c: dedicated `psync_invite`/`psync_started`/`psync_recap`/`psync_expired` Activity feed cards (idempotent per recipient+session+type, under the Invites tab), wired to create/activate/complete/expiry. AC-6 (plan AC-9, V193) retired `psync_started` and `psync_expired`: no longer written, old rows deleted; only invite and recap remain.)
- [x] Ktor owns session and match state. (Server-authoritative throughout: status machine, deck generation, private actions, and PS-3 match resolution all run server-side under `FOR UPDATE`.)
- [x] WebSocket events do not reveal private swipes. (PS-4b: `/v1/psync/stream` emits session-level convenience deltas only — session_updated/partner_started/session_active/partner_finished/session_completed/session_paused/session_resumed/nudge, and P-3's both_liked — keyed to the recipient; never swipe-by-swipe detail. `both_liked` is the one delta tied to a card: it fires on the second like of a card, only to the two partners, carries no card, and reveals only a mutual like (a like or pass the partner made alone is never sent). HTTP fetch stays canonical.)

## Do Not Implement

- Do not create couple cards.
- Do not create shared couple accounts.
- Do not let one partner control the session unilaterally.
- Do not expose live partner swipes.
- Do not deliver, match or reveal a like one partner made alone.
- Do not create Psync Score.
- Do not show public "in sync" badges.
- Do not create unbounded decks.
- Do not assume target consent for together matching.
- Do not silently add linked partner to chats.
- Do not paywall leaving/rejecting/blocking/reporting.
