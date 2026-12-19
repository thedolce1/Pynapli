# Pynapli Monetization Spec

## Purpose

This document defines Pynapli's launch monetization model: subscriptions, microtransactions, feature gates, linked-partner benefits, and anti-abuse rules.

Pynapli should borrow the best monetization mechanics from Grindr, Tinder, Bumble, and Feeld while staying simpler, cheaper, and more trustworthy as a new app.

Core rule:

> Free users create the network. Paid users buy convenience, reach, privacy, and insight.

## Launch Tiers

Locked launch structure:

- Pynapli Free
- Pynapli Social
- Pynapli Select

Launch monthly pricing:

- Free: $0
- Social: $4.99/month
- Select: $9.99/month

These prices are intentionally lower than major dating apps to reduce friction and help a new network grow.

## Naming Rationale

### Pynapli Free

Simple, clear, and expected.

### Pynapli Social

Accessible, app-store-safe, and aligned with Pynapli's positioning as an adult social lifestyle app.

### Pynapli Select

Premium without sounding cheesy, explicit, or nightclub-like.

Avoid:

- Gold
- Platinum
- XTRA
- Unlimited
- Majestic
- VIP
- Juicy
- Ripe
- Naughty
- Any pineapple-pun-heavy tier name

## Monetization Principles

1. Safety is free.
2. Basic intent clarity is free.
3. Free users must be useful to the network.
4. Paid tiers should feel additive, not punitive.
5. Select should contain the strongest FOMO and privacy features.
6. Microtransactions should enhance reach or intent, not replace subscriptions.
7. Linked partner benefit is a core differentiator.
8. All entitlements are server-authoritative.
9. Ads should not damage sensitive/privacy-heavy experiences.
10. Pricing should be simple at launch.

## What Must Stay Free

Never paywall:

- Block
- Report
- Safety center
- Basic profile
- Age gate
- Basic grid access
- Basic swipe access
- Basic partner linking
- Basic private album request/grant
- Basic distance/privacy controls
- Basic singles/linked/everyone filter
- Basic solo/together/social intent settings
- Account deletion
- Data export where required
- Basic notification privacy

## Pynapli Free

Price:

- $0/month

Purpose:

- Build network liquidity.
- Let users experience the core product.
- Create upgrade motivation through limits, not frustration.

Included:

- Create profile
- Public photos
- Basic private album
- Basic partner linking
- Grid access with limited volume
- Grid messaging, subject to recipient controls and rate limits
- Basic Grid filters
- Swipe access with a like cap: 50 likes per 12 hours (see "Free like cap" below)
- Match chat
- Flirts with daily limits
- Activity counts
- Latest visible Activity item in some categories
- Basic album requests/grants
- Limited Playing Tonight sessions
- One Psync session a day per couple (see "Psync sessions per couple" below)
- Block/report
- Safety center
- Basic privacy settings

Free limits:

- Limited grid volume
- 50 Swipe likes per 12 hours, counted from the first like (passes are unlimited)
- Limited flirts
- Limited private album requests
- Limited Activity reveal
- No full Viewed You list
- No full Likes You list
- Every filter (founder decision 2, 2026-11-26: no filter is paid); no saved filter presets
- No incognito
- No travel mode (browsing any city's Grid and deck is free on every plan; reaching people there is Select)
- Liking (and messaging) people beyond the member's reach, max(100 km, their home sparse radius), is
  Select. Swipe says so before the swipe (S2-2): the deck line "Liking people farther than 100 km away
  needs Select" and a "Needs Select" pill on such a card. The like is still sent (founder decision
  2026-12-02, "try it, match if mutual"): it lands when the person already liked, viewed or Sparked the
  member, and otherwise the server refuses it and the Select plans open ("Liking people this far away
  needs Select" at home, "Liking people in <city> needs Select" in a browse); a refused Pineapple Like
  spends nothing. Pass stays free and likes within reach are never blocked
- No Pineapple Like notes except possibly promo inventory

### Free like cap (S2-6a, founder decision 2026-12-04)

- Free: **50 Swipe likes per 12 hours**. The window starts at the first counted like and resets 12 hours
  after it (not a rolling count, not midnight); the first like after that starts a new window.
  Social and Select: unlimited likes.
- What counts: an accepted solo Swipe like, including one that makes a match; a like back from Likes
  You (S2-6a review: a plain like like any other, so at 0 it is refused too). What never counts: passes,
  Pineapple Likes (their own inventory), likes the server refuses (an unavailable person, the reach rule,
  rate limits) and every Psync like. Psync delivers only likes both partners made (founder decision F1,
  P-3), and a like one partner makes alone never leaves the couple, so there is nothing to count. A replayed action id counts once.
- Likes You reveal: a like back works only on a liker the viewer's Likes You reveals (Free sees 1,
  Social 10, Select all; the Activity feed's own rule). Anyone else answers as if they had not liked.
  A Psync couple's "liked you together" card is one revealed row and reveals both partners (P-3b).
- One like per couple card (P-3b): liking back a couple's card counts ONE like, whichever partners it
  matches, and nothing when both are already matched or liked. An individual like that also matches the
  other partner (a together-open member, P-3b R2) counts one. A like-back on someone already matched
  counts nothing.
- Rewind gives no like back (Tinder behaviour).
- At 0 the like is refused (`OUT_OF_LIKES`) and the card stays; the "You're out of likes" sheet says
  only "Your likes refill soon. Check back in a little while, or get unlimited likes now." and offers
  "Get unlimited likes" (the plans) and "Keep browsing". Pass and the Pineapple Like stay available. No
  running counter is shown.
- Founder rule (2026-12-04): we never tell anyone when or how soon they can like again. No refill time,
  countdown or number is shown in any app, and the server never sends one (no reset time in the deck,
  the swipe or like-back answer, or the `OUT_OF_LIKES` refusal). The copy stays vague so members keep
  coming back. The window itself (50 per 12 hours from the first like) is unchanged and server-only.
- Server-authoritative: `EntitlementPolicy.swipeLikeLimit`, the `swipe_like_windows` row (V156), counted
  inside the like's own transaction. Implementation: SWIPE_IMPLEMENTATION_SPEC "Like cap".

### Psync sessions per couple (F3, founder decision 2026-12-05)

- Free 1 Psync session a day, Social 5, Select unlimited, counted **per couple**: the sessions the two
  linked partners took part in together that were dealt in the last 24 hours, whoever started them.
  Either partner starting a session uses the couple's allowance. An invite that is declined, cancelled or
  expires before the deal costs nothing.
- Plans are 2-for-1 for linked couples (the linked-partner benefit below), so the couple always shares one
  plan and the limit is that plan's: one of you pays and both benefit.
- Counted by the two people, not the link, so unlinking and linking again doesn't reset it.
- The refusal (`PSYNC_SESSION_LIMIT_REACHED`) is vague about timing, as with likes: "You two have used
  your Psync sessions for now. Upgrade for more." No time, countdown or number.
- The Psync deck-size cap (Free 10, Social 25, Select 50) and Travel-mode Psync (Select) stay the
  initiator's.
- Server-authoritative: `EntitlementPolicy.psyncDailySessionLimit`, PSYNC_SPEC "Session lifecycle (P-2)".

## Pynapli Social

Price:

- $4.99/month

Positioning:

> More room to connect, with fewer limits.

Purpose:

- The affordable mainstream paid tier.
- Remove friction.
- Give enough extra control to feel worth it.

Included:

- Everything in Free
- Expanded grid volume
- Unlimited swipe likes (S2-6a)
- Rewind
- More Grid filter combinations
- More Swipe filter control
- Saved filters
- More Activity reveal
- Open more flirts/views from Activity
- More private album requests/grants
- Basic timed album access
- Limited read receipts, if desired
- Basic travel preview
- More/larger Playing Tonight sessions
- Linked partner included

Suggested monthly inventory:

- 1 Pineapple Like per week
- Discounted Boosts

Do not overload Social. It should be clearly better than Free but leave premium FOMO for Select.

## Pynapli Select

Price:

- $9.99/month

Positioning:

> More privacy, more insight, more visibility.

Purpose:

- The power-user tier.
- Combines Grindr Unlimited-style privacy/visibility with Tinder Gold/Platinum-style FOMO.

Included:

- Everything in Social
- Full Activity reveal
- See who viewed you
- See who liked you
- Repeat viewers
- Saved filter presets (every filter itself is free since founder decision 2)
- Incognito
- Travel mode
- Priority Likes, as the Pineapple Like's disclosed front-of-deck placement (slice S2-3b, 2026-12-02). Ordinary likes never reorder the recipient's Swipe deck on any plan
  (S2-3 review, founder decision 2026-12-02: an undisclosed lift let a Free member work out who liked
  them, SWIPE_IMPLEMENTATION_SPEC "Ranking (S2-3)"). A Pineapple Like does, openly, Tinder Super Like
  style: the sender is dealt at the front of the recipient's deck (newest first, at most three a page)
  with a Pineapple badge and the note, so nothing is inferred. Every recipient sees it, Free included;
  the paid part is the sender's Pineapple Like allowance below. SWIPE_IMPLEMENTATION_SPEC
  "Super Like / Pineapple Like".
- 5 Pineapple Likes every week
- 1 Boost every month
- Notes on Pineapple Likes (any Pineapple Like can carry one)
- Full read receipts
- Typing status
- Message unsend
- Advanced private album controls
- Longer Activity history
- Boost result analytics (shipped 2026-11-27 for every booster, not only Select; see "Boost result
  analytics" under Boost. Whether a deeper Select-only view is wanted is a founder call.)
- Priority Playing Tonight placement
- Linked partner included

Suggested monthly inventory:

- 5 Pineapple Likes per week
- 1 Boost per month

The Select "Intro Notes" perk was removed with Intro Notes (2026-11-17); Select already includes
weekly Pineapple Likes, each of which can carry a note, so no separate perk replaces it.

Inventory should expire if unused at renewal or refresh windows, depending feature. Expiring inventory creates urgency but must be clearly disclosed.

## Included Allowances (implemented 2026-11-19)

The "Suggested monthly inventory" above is implemented, per period, server-side (V117):

| Tier | Pineapple Likes | Boosts |
|---|---:|---:|
| Free | 0 | 0 |
| Social | 1 every week | 0 (Boosts are discounted, not included) |
| Select | 5 every week | 1 every month |

Rules:

- **Who:** whoever holds the tier right now under the normal entitlement resolution: own subscription,
  admin or promo entitlement (same allowance as the tier), or the linked-partner benefit. Each person
  gets their own allowance; inventory is never shared between partners.
- **Periods:** a week is a 7-day window and a month a 30-day window, laid end to end from the person's
  allowance anchor. The anchor is set once, the first time the person is granted anything, to the
  start of the paid entitlement in force at that moment (for a subscription, its current
  billing-period start; for a covered partner, the subscriber's), clamped to now. It is stored in
  `included_allowance_anchors` and never moves. So people do not all reset at the same moment, and
  cancelling, resubscribing, upgrading or relinking never opens a new window early.
- **Lazy, exactly once:** nothing runs on a schedule. The current period's units are granted when the
  balance is read (`GET /v1/subscriptions/inventory`) or about to be spent (Swipe Pineapple Like, Psync
  Pineapple Like, Boost activation), in the same transaction as the spend. One row per person, type
  and period (`premium_inventory`, `source = 'subscription'`, unique on
  `(user_id, inventory_type, allowance_period_start)`), so concurrent requests grant once.
- **Use it or lose it:** an included unit expires at its period end (`expires_at`); nothing carries
  over or stacks.
- **Included before purchased:** a spend takes the current period's included units first; purchased
  units are only touched once those are gone, and no rollover, downgrade or lapse ever removes a
  purchased unit. A rewound or refunded included unit goes back to its own period.
- **Tier changes in a period:** usable included units = max(0, what the current tier includes - what
  was used this period). An upgrade tops up to the higher tier's amount; a downgrade caps at the
  lower amount; a lapse or unlink makes the unused units unusable (kept as `allowance_withheld`, so
  they come back if the tier comes back within the period). No sequence of tier changes, links or
  unlinks makes more than the period's highest entitlement usable.
- **Display:** the Store's balances include included units; the soonest expiry shown is the period
  end. Plan cards say "1 Pineapple Like every week", "5 Pineapple Likes every week", "1 Boost every month",
  from the same constants the server grants with.

## Linked Partner Benefit

This is a major Pynapli differentiator.

Rule:

> One paid subscription can grant the same tier to one active linked partner.

Behavior:

- Social subscriber can grant Social benefits to one active linked partner.
- Select subscriber can grant Select benefits to one active linked partner.
- Benefit ends when the partner link ends.
- Benefit does not merge accounts.
- Benefit does not share messages, Activity, albums, or settings.
- Benefit is server-authoritative.

Anti-abuse:

- **Included allowance after 7 days linked (RT-5 D3, founder 2026-12-08):** a covered partner gets the
  tier's features at once, but its included Pineapple Likes and Boost start only once the link is 7 days
  old (`PARTNER_ALLOWANCE_DELAY`, read from the link's `accepted_at`). Until then the allowance follows the
  partner's own plan, if any. On day 7 the full period amount is granted once. Every (re)accept writes a
  fresh `accepted_at` on both link rows, so a relink restarts the wait. The Store shows a vague
  "starts soon" line (no dates, counts or refill times). The subscriber is unaffected.
- One active beneficiary at a time.
- Cooldown after changing linked beneficiary.
- Verification requirement for benefit sharing, if abuse appears.
- Fraud monitoring for frequent link/unlink cycles.
- Subscription benefit should not apply retroactively to old linked partners.

Current implementation (server rule, `JdbcSubscriptionEntitlementSql.kt` partner branch +
`SubscriptionRepository.findBestActiveEntitlement`):

- Any paid tier (Social or Select) carries it. Only the subscriber's own row in `subscriptions`
  (status `active` or `grace`, inside its current period, any platform) reaches the partner; promo
  and admin grants in `entitlements` never do.
- The link must be `active` with `unlinked_at` null, and the subscriber's account must be active and
  not deleted. One partner only: a user has at most one active link (V16/V17 unique indexes).
- The partner gets the subscriber's tier (the whole tier policy). If the partner already has a
  higher plan of their own, the higher one wins.
- It ends when the link ends or the subscription lapses, with no stored grant to clean up (the
  entitlement cache holds a result for 5 seconds). The cooldown is the partner-link one: after an
  unlink, neither person can link again for 7 days (`ProfileLinkService`, `PROFILE_LINK_COOLDOWN`).
  The `linked_partner_benefits` table is never written, and the other anti-abuse rules above
  (verification requirement, link/unlink fraud monitoring) have no benefit-specific code yet.
- Entitlement is per account, so being covered applies on every client (Android, iOS, web). Buying
  a plan is Android-only today: the server has a Google Play verifier and no App Store one
  (StoreKit 2 is still open), and web is read-only.
- `SubscriptionEntitlementDto.linkedPartnerIncluded` is true for every paid entitlement, promo and
  admin included, so clients must not read it as "your partner is covered"; use `source`.

Product copy (in app since 2026-11-18; `store/StorePartnerBenefitCopy.kt`):

- The Store sheet opens its plans section with the benefit, and every plans paywall lands on it.
  Free viewer: "One subscription covers you both", then "Link your partner and they get the same
  plan at no extra cost." plus "Solo? Every plan works just as well for one." when not linked, or
  "Choose Social or Select and [partner] gets the same plan at no extra cost while you're linked."
  when linked.
- Own paid plan: "Your plan covers you and [partner]" (or "Your plan can cover your partner too"
  with a link invitation). Covered by a partner: "You're covered by [partner]'s plan".
- The current-plan card says who the plan covers ("Covers [partner] too", "Covered by [partner]'s
  plan", "Covers your account only" for promo/admin). Paid tier cards list "Covers your linked
  partner too" first.
- The partner's display name is used only when it is on the client already (the profile-links
  summary) and is 20 characters or fewer; otherwise the copy is generic.
- The Travel mode and advanced-filter paywall banners carry one quiet secondary line about it.
- SUB-0: a promo/admin plan reads "Your plan is included with your account" / "It covers your
  account only." (no Choose or Link promise), and the current-plan card adds "Your plan is included
  with your account [until <date>]." A member whose own subscription isn't running yet (on hold,
  paused, pending, or a checkout being confirmed) gets "Once your subscription is active, it covers a
  linked partner at no extra cost."

Avoid:

- Couple subscription
- Shared account
- Two-for-one account
- Partner gets your account

## Microtransactions

Microtransactions should be optional accelerators.

### Boost

Purpose:

- Increase visibility in Grid and/or Swipe.

Recommended:

- 60-minute duration (founder decision 2026-11-27; was 30, Grindr's is 60).
- Viewed Me fully revealed for the Boost and the 24 hours after it ends, on every plan.
- Available to all eligible users.
- Included monthly in Select.
- Discounted for Social.

Rules:

- Does not bypass blocks, safety, privacy, age gates, or hard filters.
- Increases impressions, not guaranteed matches.
- Results should be reported honestly.

Current implementation:

- One active Boost per person: activation is serialised by an advisory lock, and a partial unique
  index (V101, `status = 'active'`) backs it up. Activation first expires the person's lapsed Boosts
  in the same transaction, so a Boost that ran out never blocks the next one.
- Swipe: a boosted person who passes every filter, block, risk and privacy rule and is inside the
  viewer's radius step is pulled onto the first page of the deck even when the ordinary order would
  reach them pages later, and placed near the top: at most one boosted card in every four (positions
  0, 4, 8, ...), unless no one else is left to show. Already-swiped people and cards dealt earlier
  in the deck session are never re-dealt. See SWIPE_IMPLEMENTATION_SPEC "Boost / Super Boost".
- Grid: boosted people sort first within the queried radius (unchanged).
- Duration (founder decision 2026-11-27): a Boost runs 60 minutes. One server constant,
  `BoostPolicy.DURATION`, sets it at activation (`ends_at = starts_at + DURATION`) and the store copy
  ("Increase visibility for 60 minutes."). The app's countdown and the Boost report read each Boost's
  own `starts_at`/`ends_at`, so a Boost started under the old 30 minutes kept its 30.
- Viewed Me unlock (founder decision 2026-11-27): from a Boost's start until 24 hours after it ENDS
  (`[starts_at, ends_at + 24h)`, `BoostPolicy.VIEWED_ME_UNLOCK_AFTER_END`), the booster's Viewed Me
  (the Activity Views tab) reveals every viewer whatever their plan. Only the plan's reveal limit
  lifts: which views exist (reciprocity, incognito, blocks, contact blocks, risk suppression, the
  7-day list) is unchanged, and the other Activity tabs keep the plan's reveal. Before and after the
  window the plan's reveal applies again (gated viewers are never sent). Server-side in
  `ActivityFeedActions`; proof `BoostViewedMeUnlockIntegrationTest`. "After it ends" was chosen over
  "after it starts" so the unlock always covers the full day after the Boost's traffic.
- Risk (G3-B review, 2026-11-27): quarantined and terminated accounts (RiskPolicyService's
  social-action tiers) can't start a Boost (403 `RISK_RESTRICTED`, nothing spent) and get no Viewed Me
  unlock, even from a Boost started before the restriction. Friction still Boosts.
- **A refunded one-time purchase takes back what it credited (SEC-4, 2026-12-11; gates not yet run).**
  A voided-purchase RTDN for a one-time product (`productType` 2: Boosts, Pineapple Likes) is first
  confirmed with Google's Voided Purchases API (see "Play payments hardening" below), then
  `clawBackPlayStoreProductPurchase` runs once per purchase token: (1) the unspent units of the
  `premium_inventory` row the purchase credited (`play_store_product_purchases.inventory_id`, V182)
  are removed and the row marked `voided_at`; (2) a Boost still running that was paid from that row
  (`boost_activations.consumed_inventory_id`) is set to `canceled`, which ends the rank lift and the
  Viewed Me unlock, and counts as one unit taken back; (3) units still owed (already spent) come out
  of the member's other purchased units of the type, newest first (never included plan units, promo,
  admin or dev grants); (4) the rest is
  recorded as `clawback_deficit` on the purchase row. No balance goes below zero. A second
  notification for the same token changes nothing (`PURCHASE_ALREADY_VOIDED`). Rewind and Psync
  refunds skip a voided inventory row, so a clawed-back unit can't come back. A void for a token the
  server never credited is ignored (`PURCHASE_NOT_LINKED`) without calling Google. Proof:
  `PlayStoreProductRefundClawbackIntegrationTest`. A purchase credited before V182 has no row
  recorded: the clawback finds its row by the credit transaction (same member and type, a purchased
  row created with the purchase row, within a minute, not recorded by another purchase), records it,
  and handles it as above, Boost cancel included. If none can be found, step 3 also marks every row
  it drains to zero `voided_at`, so a rewind or Psync refund can't restore a unit it took.
  A void that arrives before the app submitted the token is ignored (`PURCHASE_NOT_LINKED`, nothing
  to claw back). The later submission is then refused only if Google's `products.get` reports
  `purchaseState` 1 (canceled) for a refunded purchase: the verifier credits only `purchaseState` 0
  and treats 1 as invalid. **Unverified:** we have not checked Google's ProductPurchase reference or
  a real refund to confirm that a refund or chargeback sets `purchaseState` 1; if it stays 0, a
  purchase refunded before its first submission would still be credited. Open until checked against a real refund in Play Console
  testing; the fix then is to record ignored one-time voids (token, order id) and refuse to credit
  them.
  Open: a quantity-based partial refund (`refundType` 2)
  is treated as a full void of the purchase (Pynapli sells quantity 1 per order); the deficit is
  recorded but not yet a risk signal.
- **A refunded subscription takes back what it granted and was not spent (RT-2 M2, 2026-12-08).** On a
  Play refund of the current period (`SUBSCRIPTION_STATE_REVOKED`, or a voided purchase whose order id
  is the subscription's latest verified order), for the subscriber and every partner the subscription covered: the plan is re-read, the period's
  unspent included units of each type the remaining plan no longer includes are forfeited (counted as
  spent, so they never come back within the period; a type still partly held keeps what that plan gives),
  a running Boost paid from the included allowance is set to `canceled`, and Travel the plan no longer
  holds is ended. Spent units can't be taken back. Purchased units, and Boosts paid with them, stand.
  Repeat-safe. Other revocations (an Invalid verification: HTTP 400/404 or a product mismatch; a
  voided old renewal order) revoke the subscription as before but forfeit nothing: units are withheld
  and return with a plan. A failed clawback is logged at error level, not retried, and never fails the
  notification or the sync batch. App Store server notifications don't exist yet; the same hook
  applies when they do.
- **Travel never outlives the plan (RT-2 R2, 2026-12-08).** Every reader of an active Travel row asks
  whether its owner's current plan (own subscription, grant, or linked partner's subscription) holds
  Travel (Social or Select; `pynapli_travel_held`, V166), and announced trips need Select
  (`pynapli_trips_held`); the owner's own view reads the same. A refund, revocation or unlink takes
  the reach away at once and ends the rows. Time alone never ends Travel quickly (V167): the read gate
  counts a subscription (active, grace, or stored expired) for one hour past its period end, the
  renewal-to-sync gap, and the 1-minute sweep ends a row only once the owner has held no plan (any
  non-revoked status, account hold included) for three days. Switching Travel off is never paywalled.
- Grid entry (G3-B, 2026-11-27): a Boost control in the Grid header (GRID_IMPLEMENTATION_SPEC
  "Header, tile and web cache"): use a Boost, get one from the store sheet's Boost row, and a live
  "Boosted · 23:14" countdown while one runs.

#### Boost result analytics (shipped 2026-11-27, G3-B)

What the booster RECEIVED during one Boost, as counts of distinct people, never who:

- **People who viewed you**: profile views that Viewed Me would list: the booster shows in Viewed
  lists, the viewer is not incognito and shows in Viewed lists. Viewed Me's 7-day cutoff is not
  applied (it is measured from the moment of reading, and the Boost window already bounds the
  views), so a first read more than a week after the Boost still freezes the real counts.
- **Sparks** (flirts), **likes** (swipe likes and Pineapple Likes) and **new chats** (a direct
  conversation whose first message was the other person's, sent during the Boost, not held or
  removed by moderation).
- Every count leaves out people blocked either way, people hiding from the booster ("Hide from
  people you know"), risk-suppressed (quarantine/terminate) and no-longer-active or hidden profiles,
  as the Activity summary does. Nothing the booster sent is counted.
- **Grid impressions are not reported**: no reliable impression source exists (a Grid page served is
  not a person seeing a tile), so the report doesn't invent one.
- **Window**: the Boost's own `starts_at` to `ends_at` (to now while it runs: "so far"). Views and
  Sparks are one aggregated row per person whose time moves on each repeat, so a person counts when
  the row's first, last-counted or latest time is in the window; this is a lower bound (someone who
  viewed during the Boost and again later may be missed), which is why the counts are **frozen** on
  the first report read after the Boost ends (V131) and read the same every time after.
- **Endpoints** (owner-only; another person's Boost id, a malformed id, or no Boost at all answer
  404 `BOOST_NOT_FOUND`): `GET /v1/boosts/latest/report`, `GET /v1/boosts/{id}/report`,
  `POST /v1/boosts/{id}/report/seen`. `report_seen_at` (V131) makes "show once" hold across devices.
- **Client**: the report sheet ("Your Boost: 42 views, 6 Sparks, 3 new chats", the four counts, and
  "Boost again" through the ordinary Boost flow) opens by itself once when a Boost ends or on the
  next open after it ended (never while the server says it still runs, and not for a Boost that
  ended over a week ago), and from the Grid's Boost sheet at any time.
- Proof: `BoostReportIntegrationTest` (Viewed Me reciprocity, incognito, blocks both ways, contact
  blocks, risk, the booster's own acts, conversations, owner-only, freeze, live counts) and
  `BoostStateHolderTest`.
- Not gated: every booster sees their counts (counts are free on every plan, "Activity counts").
  "Viewing Boost results details" stays listed as a paywall moment for any future per-person detail.

### Super Boost

Purpose:

- Stronger peak-time visibility.

Recommended:

- Select-only or high-trust-user eligible.
- A la carte.
- Used sparingly.

Rules:

- Higher price than Boost.
- Must still respect relevance and safety.
- Should not flood incompatible users.

### Pineapple Like

Purpose:

- High-intent swipe signal.

Recommended:

- Included weekly in Social/Select.
- Sold in packs.
- Scarce by design.

Rules:

- Puts the sender at the front of the recipient's Swipe deck (S2-3b), openly badged with the note
  (see "Priority Likes"). In Activity it is listed in time order with its note, not lifted
  above newer rows. Ordinary likes never reorder the deck (founder decision 2026-12-02,
  SWIPE_IMPLEMENTATION_SPEC "Ranking (S2-3)").
- Can be dismissed.
- Does not guarantee match.
- Should not be unlimited.

### Pineapple Like note (formerly Intro Note)

Shipped 2026-11-17: Intro Notes are no longer a product. A Pineapple Like optionally carries a note
(`SwipeActionRequestDto.noteText`, trimmed, 1-140 characters, `PineappleLikeNote` in `:shared`).

- One Pineapple Like unit is spent either way, inside the swipe record transaction under the pair
  lock. **Rewinding a Pineapple Like never refunds it, with or without a note** (RT-4, red team R7,
  for noted ones; SEC-4 #20, 2026-12-11, for noteless ones: the push, deck front, Likes You and
  Activity row are delivered the moment it is recorded, so a refund let one unit reach person after
  person; Tinder keeps a rewound Super Like spent too). The rewind response says so
  (`SwipeRewindResponseDto.pineappleRefunded = false`) and the app shows "Your Pineapple Like was
  already delivered, so it stays used." A new note to the same person costs another unit; no
  note cooldown (KISS, founder 2026-12-08). SWIPE_IMPLEMENTATION_SPEC "Pineapple Like".
- A noted Pineapple Like is a positive swipe everywhere (match both orders, like-back from Activity,
  Psync).
- The recipient's `Allow notes with Pineapple Likes` toggle (`discovery_settings.allow_intro_notes`,
  wire field `allowIntroNotes`) refuses only the note: `PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED` (409),
  nothing spent; the client offers to send the Pineapple Like without it. The like is never blocked
  by the toggle. Over-long notes: `PINEAPPLE_LIKE_NOTE_TOO_LONG` (400).
- The note shows on the like in the recipient's Activity (`ActivityEventDto.noteText`); it never
  becomes a chat until matched.
- Legacy: V92 turned stored Intro Notes into Pineapple Likes with their note and unspent Intro Note
  inventory into Pineapple Likes. The retired Play product `pynapli_intro_notes_3` is no longer sold;
  a purchase made under it is still verified and credited as 3 Pineapple Likes. **Founder: deactivate
  `pynapli_intro_notes_3` in Play Console.**

### Event Spotlight

Purpose:

- Boost visibility around a specific event, club night, or travel weekend.

Recommended:

- Later feature, not MVP-critical.
- Useful for lifestyle events.

Rules:

- Must respect event privacy and blocks.
- Should not expose event attendance against user settings.

### Private Album Add-Ons

Be careful.

Possible:

- More timed access presets
- Extra album slots

Avoid:

- Making private album access feel transactional.
- Selling access to other users' albums.
- Paywalling revocation.
- Paywalling basic album privacy.

## Ads

**No ads (2026-11-17).** No ad network exists, so the fake "Sponsored" slot, the "ad-supported" Free
tier and the paid "No ads" perk were removed. If ads are ever reconsidered, check store policy
for an adult app first, and keep these rules: no ads in private albums, chat threads, partner invite,
report/block, verification or safety flows; no ads implying sexual services or exposing lifestyle
context; no sensitive targeting.

## Paywall Placement

Good paywall moments:

- Tapping blurred Activity item
- Trying to see full Viewed You list
- Trying to see full Likes You list
- Saving a filter preset (applying a filter never opens the paywall since founder decision 2)
- Running out of free likes
- Using Rewind after limit
- Trying Incognito
- Starting Travel mode
- Viewing Boost results details

Bad paywall moments:

- Block/report
- Deleting account
- Revoking album access
- Responding to partner invite
- Hiding distance
- Basic intent filters
- Viewing safety center

## Feature Matrix

| Feature | Free | Social | Select |
|---|---:|---:|---:|
| Basic profile | Yes | Yes | Yes |
| Basic grid | Yes | Yes | Yes |
| Expanded grid | 60-profile nearby depth, then locked tiles with no end (endless scroll, tap opens the paywall) | 600-profile nearby depth, then locked tiles with no end | Largest uncapped nearby depth |
| Grid messaging | Yes | Yes | Yes |
| Basic filters | Yes | Yes | Yes |
| All filters (incl. lifestyle, logistics, partner) | Yes | Yes | Yes |
| Saved filter presets | No | Yes | Yes |
| Swipe likes | 50 per 12 hours | Unlimited | Unlimited |
| Psync sessions (per couple, shared 2-for-1 plan) | 1 a day | 5 a day | Unlimited |
| Rewind | No | Yes | Yes |
| Activity counts | Yes | Yes | Yes |
| Full Viewed You | No | Limited | Yes |
| Full Likes You | No | Limited | Yes |
| Incognito | No | No/Maybe | Yes |
| Browse a city (Grid and deck, not seen there) | Yes | Yes | Yes |
| Message, Spark, album request or like people in a browsed city | No | Only where a Travel preview is on | Yes |
| Travel mode (seen there, "Traveling here", planned trips) | No | Preview | Yes |
| Pineapple Likes | Limited/promo | Weekly | More weekly |
| Notes on Pineapple Likes | With any Pineapple Like | With any Pineapple Like | With any Pineapple Like |
| Monthly Boost | No | Discounted | Included |
| Private album basics | Yes | Yes | Yes |
| Timed album access | Basic | Yes | Advanced |
| View-once photos (chat, MC-VO) | Yes | Yes | Yes |
| Linked partner included | No | Yes | Yes |
| Safety controls | Yes | Yes | Yes |

## Pricing Strategy

Launch pricing:

- Social: $4.99/month
- Select: $9.99/month

Possible annual plans:

- Social annual: $39.99/year
- Select annual: $79.99/year

Possible intro offer:

- First month Social: $2.99
- First month Select: $6.99

Do not launch with confusing dynamic pricing. Simple pricing builds trust.

## Billing Architecture

Server-authoritative entitlements:

- Client purchases through App Store / Google Play.
- Ktor validates receipt/subscription state.
- Ktor stores normalized entitlement.
- Client reads entitlement from Ktor.
- Firebase/Remote Config may show paywall variants but cannot grant premium.
- Local/debug builds may use a Ktor-only dev purchase endpoint for emulator QA. This must stay disabled outside local/dev environments and must not be treated as production billing. Since SEC-4 it is off by default even locally (`PYNAPLI_DEV_STORE_PURCHASES_ENABLED=true` turns it on; `scripts/android-store-qa.ps1` checks), answers only direct loopback requests (anything through a tunnel or proxy gets 404), and `scripts/start-demo-tunnel.ps1` refuses to start while it is on.

### Play payments hardening (SEC-4, 2026-12-11; gates not yet run)

- **Purchases are bound to the buying account.** The server issues each member a stable opaque
  `obfuscatedAccountId` (HMAC-SHA256 of the user id under `PYNAPLI_PLAY_STORE_ACCOUNT_ID_KEY`,
  base64url, 43 characters, no PII; `SubscriptionInventoryResponseDto.playStoreObfuscatedAccountId`).
  The Android checkout fetches it and passes it to `BillingFlowParams.Builder.setObfuscatedAccountId`
  (Play Billing stays in `:androidApp`); checkout fails closed (`BILLING_ACCOUNT_UNAVAILABLE`) without
  it. Verification compares Google's `obfuscatedExternalAccountId` (subscriptionsv2
  `externalAccountIdentifiers`, products top level) with the submitting member's id in constant time;
  another account's id is refused (`PURCHASE_ACCOUNT_MISMATCH`, 409, nothing credited), and the
  sync worker and RTDN path release a never-verified claim or revoke a bound one. A purchase that
  carries **no** id is accepted under the earlier rule, first claim wins (a second account gets
  `PURCHASE_ALREADY_LINKED` for a subscription, `INVALID_PURCHASE_TOKEN` for a one-time product), and
  is logged without its token (`PlayStoreAccountBinding`, INFO, a running count). Play attaches no id
  to purchases that never went through the app's billing flow: a promo code redeemed in the Play
  Store, a purchase started from the Play Store, possibly a resubscribe from Play's subscription
  center. Refusing those left them unacknowledged, and Google auto-refunds an unacknowledged purchase
  after 3 days, so the earlier strict switch (`PYNAPLI_PLAY_STORE_REQUIRE_ACCOUNT_ID`) was removed in
  review. The sync worker likewise never deletes a parked claim that verifies without an id. The key
  is required, strong and distinct in staging/production and must never rotate.
- **An unverified resubmission can't relabel a purchase.** The pending upsert keeps the product and
  tier of an active or grace subscription; only a fresh Google verification sets the tier (from the
  verified product id).
- **RTDN authentication.** The static webhook token is read only from the `X-Pynapli-Webhook-Token`
  header, never `?token=`; staging/production require it strong and distinct from the admin token
  (`PLAY_STORE_RTDN_TOKEN_WEAK`). With OIDC (Pub/Sub authenticated push, the production path) the push
  service-account email is required alongside the audience (`PLAY_STORE_RTDN_OIDC_EMAIL_REQUIRED`), and
  the route refuses an audience without it.
- **Voided purchases are confirmed with Google.** Before a voided-purchase RTDN revokes a
  subscription or claws back a one-time purchase, the server queries the Voided Purchases API
  (`purchases.voidedpurchases.list`, `type=1`, from a day before the event, at most 30 days back) for
  the token and order id. Google unavailable: the event is marked `retry` and answered 503 so Pub/Sub
  redelivers. Not listed: we have not verified how soon the API lists a void after the RTDN, so
  while the notification's event time is less than 3 days old
  (`PlayStoreRtdnProcessor.VOID_CONFIRMATION_RETRY_WINDOW`; up to 5 minutes in the future is
  tolerated as clock skew) it is answered 503 the same way (`retry`,
  `VOIDED_PURCHASE_NOT_LISTED_YET`) and Pub/Sub redelivers; after that, with no event time, or with
  one further in the future, it is ignored with a WARN (`VOIDED_PURCHASE_NOT_CONFIRMED`). Quota: 6000
  queries a day, so the push subscription needs an exponential-backoff retry policy (ops below).
- **Ops: the RTDN push subscription's retry policy.** Configure the Pub/Sub push subscription with
  exponential backoff (for example 10 s minimum, 600 s maximum), message retention of at least 3
  days (the default 7 is fine) and no dead-letter topic that gives up sooner. Immediate redelivery of
  a few unlisted voids for 3 days could spend the 6000-a-day Voided Purchases quota and stall every
  refund.
- **Ops: the Voided Purchases API needs its own Play Console permission.** The Play API service
  account must hold "View financial data, orders, and cancellation survey responses" (Play Console >
  Users and permissions; confirm the exact name against Google's voidedpurchases docs when
  granting). Without it every lookup answers 401/403: the server logs an ERROR ("service account
  lacks voided-purchases permission"), every refund RTDN retries until Pub/Sub drops it, and no
  refund (subscription or one-time) is ever applied.
- A sandbox Play Billing verifier (`PYNAPLI_PLAY_STORE_SANDBOX_ENABLED`, never selected when `environment == production`) additionally lets the real Play Store `submit -> verify -> grant` path be exercised end-to-end in dev/QA without Google Play Developer API credentials: it only honors explicitly `sandbox-`prefixed purchase tokens (a `sandbox-invalid…` token exercises the reject path), and any other token falls through to the disabled/pending behavior. Production verification always wins when configured.

Requirements:

- Restore purchases
- Handle renewals
- Handle cancellations
- Handle grace periods
- Handle refunds/chargebacks
- Handle linked-partner beneficiary changes
- Idempotency keys for purchase processing

## Metrics

Track:

- Free to Social conversion
- Free to Select conversion
- Social to Select upgrade
- Subscription churn
- Partner benefit usage
- Boost purchase conversion
- Pineapple Like usage
- Pineapple Like note rate (share of Pineapple Likes sent with a note) and note-to-match rate
- Activity paywall conversion
- Saved-preset paywall conversion
- Ad revenue per free user
- ARPU / ARPPU
- Report/block rates by tier

Avoid tracking sensitive lifestyle terms in analytics unless privacy-reviewed and aggregated.

## Launch Experiments

Safe experiments:

- Select includes 3 vs 5 Pineapple Like notes/month.
- Select includes 1 monthly Boost vs discounted Boost.
- Activity reveal count for Free users.
- Social Activity reveal depth.
- First-month promo pricing.
- Annual plan discount.

Do not experiment with:

- Safety access.
- Block/report access.
- Basic privacy controls.
- Age verification requirements.
- Deceptive fake activity.

## Implementation Checklist

- [x] Free, Social, Select tiers exist.
- [x] Launch pricing is set at $4.99 and $9.99 monthly.
- [x] Entitlements are server-authoritative.
- [x] Linked partner benefit is implemented server-side.
- [x] A covered partner's included allowance starts after 7 days linked; tier features apply at once; a relink restarts it (RT-5 D3, 2026-12-08; gates not yet run).
- [x] One active linked partner beneficiary rule exists.
- [x] Subscription cooldown/abuse detection exists.
- [ ] StoreKit validation exists.
- [x] Google Play validation is server-authoritative end-to-end (`submit -> verify -> grant`, plus RTDN renewal/cancel/refund reconciliation and a sync worker), and is provable in dev/QA via an env-gated sandbox verifier (`PYNAPLI_PLAY_STORE_SANDBOX_ENABLED`) without prod creds. Remaining: real Play Console service-account credentials/config + product setup (deployment/ops step).
- [x] The store sheet (no Store tab since 2026-11-17; opened from every paywall, scrolled to what it sells, and from the profile menu's Plans and store row) displays Free/Social/Select, current entitlement, linked-partner benefit, accelerator products, and server-backed inventory balances.
- [x] Local/dev Store purchase endpoint exists for emulator QA and is environment-gated (off by default and loopback-only since SEC-4).
- [x] Play purchases are bound to the buying account with `obfuscatedAccountId`; a mismatched id is refused, a missing one falls back to first claim wins (SEC-4, gates not yet run).
- [x] Refunded/voided one-time purchases are clawed back once per token, never below zero, deficit recorded; voided-purchase RTDNs are confirmed with Google first; RTDN token header-only (SEC-4, gates not yet run).
- [x] A rewound Pineapple Like is never refunded (SEC-4 #20, gates not yet run).
- [x] Connected Android Store QA proves login -> Grid -> Profile -> Plans and store, structural Store screenshots, Restore, dev Boost purchase, balance refresh, and no app error text.
- [x] Restore purchases exists.
- [x] Activity gating is implemented.
- [x] Every filter is free (founder decision 2, 2026-11-26, G2-4); saved filter presets are gated. Lifestyle filters need age verification (safety, not payment).
- [x] Rewind is gated to Social/Select for latest eligible Like/Pass.
- [x] Free like cap: 50 Swipe likes per 12 hours from the first like, Social/Select unlimited, `OUT_OF_LIKES` (no reset time sent or shown, founder rule 2026-12-04), vague out-of-likes sheet; like-backs counted (lone-partner Psync likes were counted until P-3, which stops delivering them), like-back only on a revealed liker (S2-6a and its review; suites green, emulator QA passed; the no-refill-time rework of 2026-12-04 is built, suites green, emulator QA passed).
- [x] One like per couple card (P-3b, PSYNC_SPEC "Liking back a couple (P-3b)"); an already-matched like-back counts nothing. Built 2026-12-06: reviewed twice, all suites green, emulator Activity, Swipe and Psync QA pass.
- [x] Psync sessions are limited per couple (Free 1, Social 5, Select unlimited a day; the couple's shared 2-for-1 plan; vague refusal). P-2 F3, built 2026-12-06; relinking does not reset it.
- [x] Boost inventory exists.
- [x] One active Boost per person, enforced by the database (V101) as well as the activation lock.
- [x] A Boost lifts the person onto the first Swipe deck page, capped at one boosted card in four.
- [x] A Boost runs 60 minutes (`BoostPolicy.DURATION`, founder decision 2026-11-27) and reveals the booster's full Viewed Me until 24 hours after it ends.
- [x] Boost from the Grid header, with a live countdown (G3-B).
- [x] Boost result analytics: owner-only report of views (Viewed Me rules), Sparks, likes and new chats, frozen at the end and shown once across devices (V131, G3-B). Grid impressions not reported (no reliable source).
- [x] Pineapple Like inventory exists.
- [x] Included allowances are granted: Social 1 Pineapple Like/week, Select 5 Pineapple Likes/week + 1 Boost/month (lazy, once per period, included before purchased, no stacking; V117).
- [x] Intro Notes merged into Pineapple Like as an optional note (V92; legacy Play SKU credited as Pineapple Likes).
- [x] Fake ad slot and ad claims removed.
- [x] Safety features remain free.
- [x] Paywall copy uses Social/Select naming.
- [x] The Store leads with the linked-partner benefit, worded for the viewer's link and plan source (2026-11-18).

## Do Not Implement

- Do not copy Tinder/Grindr tier names.
- Do not launch with high major-app pricing.
- Do not paywall safety.
- Do not cripple Free so badly the network cannot grow.
- Do not make Pineapple Likes unlimited.
- Do not let Boost bypass safety or filters.
- Do not sell access to other users' private albums.
- Do not make linked-partner benefit a shared account.
- Do not trust client-side premium flags.
- Do not use deceptive fake Activity to sell upgrades.
- Do not put ads in private albums, safety, partner invites, or reports.

## Store listing draft (not published)

**DRAFT awaiting founder and legal review. Not wired into any store listing, `web/` or metadata.**
Written 2026-11-18 to be literally true per the code at that date (sources in brackets). It avoids
"hookup", sexually explicit wording and any promise about meeting people (Apple guideline 1.1.4;
Google Play sexual-content listing policy). Re-check every line against the code before use.

- App Store subtitle (30 max, this is 24): **One plan covers you both**
  (Hold until iOS can sell a plan: StoreKit 2 is not built and the server has no App Store
  verifier, so an iOS listing that leads with a plan would point at something iOS can't sell yet.)
- Google Play short description (80 max, this is 79), on one line so it copies as counted:

  **For lifestyle couples and singles. Link your partner: one plan covers you both.**

Long description, first three bullets:

- **One subscription, two people.** Link your partner's account and your Social or Select plan
  covers them too, at no extra cost, for as long as you stay linked. Your accounts stay separate.
  [Linked Partner Benefit, "Current implementation" above.]
- **Verified couples.** A couple shows as verified only when both partners have photo-verified, and
  every member can filter to verified couples only. [`CoupleVerifiedFilterSql`; the filter is free:
  `DiscoveryFilters.requiresAdvancedEntitlement` gates only lifestyle and advanced logistics tags.]
- **Your location stays yours.** Other members never see your exact location or exact distance:
  distances are rounded, and you can hide yours. [`DistanceRounding.kt` coarse cells and rounding,
  applied with `showDistance` in the Grid, Swipe, Activity and profile-peek mappers and SQL;
  Tonight uses cell-to-cell distance and coarse zones. The server does store your location to run
  discovery, so do not claim otherwise.]
