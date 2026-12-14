# Red team: the sneaky man (2026-12-08)

Four independent read-only reviews of `main` at 82d72e58, one per attack surface:
- the 2-for-1 plan and linking economics;
- fake couples and partner-hopping;
- the sneaky partner and privacy attacks;
- getting around gates, limits and safety controls.

The orchestrator re-checked the highest-impact findings in the code; they are marked **verified**. The rest are as reported, with file and line evidence in the reviews.

No blocker was found in the server-authority model. Entitlement is read from the server on every request, the like cap is atomic, links need consent on both sides, one link at a time is enforced by indexes, and re-contact after an unmatch is closed everywhere. The holes are in the rules around those cores.

## Fix now (bugs; engineering calls, no founder decision needed)

| # | Severity | Finding | Fix |
|---|---|---|---|
| R1 | High, verified | **An invited partner reads the whole chat before the third party agrees.** The message query never checks the viewer's status, so an `invited` participant gets every text message. That covers B's 1:1 with T, or the couple group after A left and was re-invited. It holds even if T later declines. Photos are safe: reveal needs `active`. | Return no user messages to `invited` viewers. History after joining: see founder decision D2. **Fixed in RT-1.** |
| R2 | High, verified | **Travel outlives the plan.** The tier is checked only when Travel is switched on. Discovery and reach read any active Travel row, and switching it off (`clear()`) is itself tier-gated. A lapsed, refunded or unlinked beneficiary keeps Select reach in the destination for free, and can't leave. Cheap to hand out: link a partner, they set Travel, then unlink. | Ignore or end Travel rows whose owner's current plan can't hold Travel. Let anyone switch Travel off. **Fixed in RT-2:** every reader, the owner's own view included, asks `pynapli_travel_held` / `pynapli_trips_held` (V166, buffers V167) at read time; rows are ended at once on refund, revocation, admin revoke and unlink; switching off is open to every plan. Time alone never ends Travel quickly: the read gate counts a subscription (active, grace, or stored expired) for one hour past its period end, covering the renewal-to-sync gap, and the 1-minute sweep ends a row only once the owner has held no plan (any non-revoked status) for three days (`pynapli_plan_tier_rank_at`), so a renewal stored late never costs a paying member their Travel or trip. Accepted residuals: a lapsed member stays discoverable as a traveller for up to an hour after their period; a member who resubscribes within three days gets their old Travel back without spending a Social activation; the Grid rank cache can show a just-hidden traveller until its TTL; a planned trip whose start falls in the renewal-to-sync gap is still cancelled, because the trip start check reads the strict plan (`activateForTrip`). |
| R3 | High, verified | **Accepting a link never checks risk.** Only the invite checks the requester. A quarantined man has his throwaway invite him and accepts, and becomes a "couple" while restricted. | Refuse activation when either side is restricted, and re-check that both accounts can link. **Fixed in RT-3.** |
| R4 | Medium | **Delete-account griefing.** Deletion turns the account's pending invites into `unlinked` rows, which count as a 7-day link cooldown for every invitee. A throwaway can invite someone, delete itself, and block them from linking a real partner. Repeatable every week. | On deletion, mark pending invites declined or withdrawn. Count only accepted links for the cooldown. **Fixed in RT-3.** |
| R5 | Medium, verified | **A photo as the first message skips the first-message gates.** `sendMedia` runs neither the first-message rate limit nor the link/duplicate hold. The caption is shown before the photo is revealed, and one approved image can be reused. Result: spam "add me t.me/…" to 100 new threads an hour. | Run the same first-message checks on the caption, and bind a chat photo to one send. **Fixed in RT-4** (first-message rate limit and caption hold on photo sends; V171 `message_media_sends` binds each chat photo to one message, `MEDIA_ALREADY_SENT`). |
| R6 | Medium | **The link invite is an oracle and a re-contact path.** Refusals differ: blocked, already linked (even when partner visibility hides it), cooldown (a recent breakup). There is no unmatch or hide check, and a declined invite can be re-sent at once. | One refusal for all. Add unmatch and hide checks. Add a cooldown after a decline. **Fixed in RT-1** (`LINK_INVITE_NOT_AVAILABLE`, unmatch check, 7-day decline cooldown; a hider's own invite still behaves as unbound). |
| R7 | Medium | **Pineapple Like notes repeat through rewind.** Rewind refunds the unit, so a note can be delivered, rewound and sent again, indefinitely. | No refund once a note has been delivered, or cap rewinds per target. **Fixed in RT-4** (a noted Pineapple Like is delivered when recorded: its rewind never refunds, so every repeat note costs a unit; the 7-day note cooldown was dropped in the second review round, KISS). SEC-4 (2026-12-11) extends it: no rewound Pineapple Like is refunded, noted or not. |
| R8 | Medium | **Report brigading.** Two throwaway reporters can push a woman or rival couple to quarantine (score 89 or more), which hides her. A reporter needs no prior contact, tenure, verification or separate device. | Count only reporters with contact, tenure or verification, on distinct devices. Or send report-only scores to review without hiding her. **Fixed in RT-4** (only qualified reporters add points, unqualified ones at zero weight but queued; one device counts once; underage reports follow the same rule, founder 2026-12-08). |
| R9 | Low | **Like-back reveals a block:** blocked pairs get a different error code. | Use one code. **Fixed in RT-1.** |
| R10 | Low | **An empty thread pre-authorises later messages:** the "who can message me" policy is read only when the thread is opened. | Re-check the policy on the first send. **Fixed in RT-1.** |
| R11 | Low | Flirts and album requests ignore "Who can like me". | Apply the same gate. **Fixed in RT-1** (matched pairs exempt). |
| R12 | Low | **Psync limits follow the initiator's policy,** so promo-covered couples get different limits depending on who starts. | Use the couple's best policy. **Fixed in RT-2** (`SubscriptionService.getCouplePolicy`). Callers that pass a session's participants are safe after an unlink: unlinking cancels or ends the couple's live Psync sessions in the same transaction (`JdbcProfileLinkMutationActions`). |

## Fake couples and partner-hopping (mostly engineering; some founder decisions)

The core problem: **one man with two accounts is a "couple" today.** A link needs nothing from the partner account: no photo, gender, verification or age verification. Any linked account passes "No single men". "Who can like me: couples", "Matches you" and Psync all count it, even if it is hidden or quarantined. Nothing compares the two accounts' devices. Engineering fixes (my call):

| # | Fix |
|---|---|
| C1 | A link activates only when the partner account has a profile photo and a declared gender. Couple status (own kind, "No single men", "Who can like me") counts only while the partner passes the same visibility gate as the partner mini. |
| C2 | Device / sign-up IP overlap between the two accounts at link time raises a risk signal. The admin link review shows it, with the link history. |
| C3 | The photo-verification queue shows the reviewer the declared gender, the linked partner's selfie and photos, and other accounts on the same device. |
| C4 | Partner-hopping: an escalating cooldown (7 days, then 14, then 30) and a risk signal at N distinct partners in M days, read from `profile_link_history`. That table is written today but never read. |

**The verified-couple badge can be faked (blocker-grade for trust).** "Couple verified" means both accounts have photo verification. One man can verify both accounts with his own face, then swap the second account's photos for stolen photos of a woman. Verification survives a photo change, by an earlier founder decision. See decision D1.

## Money (engineering, within existing pricing)

| # | Finding | Fix |
|---|---|---|
| M1 | **Beneficiary rotation:** one subscription feeds a new linked account every 7 days. Each one immediately gets a full included allowance (Pineapple Likes, Boost) plus Select actions. | See decision D3 (pricing). |
| M2 | **A refund keeps what the couple already spent.** After a Play refund, spent included units and live Boosts stand, and linking doubles what a refund-and-burn yields. | On revocation, zero unspent units from that subscription and end live Boosts. **Fixed in RT-2** (subscriber and covered partners; purchased units and Boosts stand). The clawback runs only for a refund of the current period: Google's `SUBSCRIPTION_STATE_REVOKED`, or a voided purchase whose order id is the subscription's latest verified order (`subscriptions.external_order_id`). An Invalid verification (HTTP 400/404, product mismatch) or a voided old renewal order still revokes as before, without forfeiting (units are withheld and return with a plan). A failed clawback is logged at error level and not retried. Accepted residuals: a Select-to-Social downgrade by refund keeps the units Social withholds this period rather than forfeiting them; resubscribing does not restore forfeited units until the next period. |

## Enforcement evasion (needs a legal and privacy decision)

**Delete and sign up again wipes everything (high, verified).** A quarantined or blocked man deletes his account and signs up with the same email. He comes back with a clean risk tier, and every block, hide and unmatch against him points at the dead id. Bans hold, but quarantine and blocks don't. The fix is to extend the deletion fingerprint (today it only keeps gender) to also keep the risk tier and the "blocked by" list. See decision D4.

## Founder decisions

**Decided 2026-12-08, all four as recommended:**
- **D1:** a joint couple selfie, plus re-verification when either partner's main photo changes. **Built in RT-5** (V173).
- **D2:** someone joining a chat sees messages only from when they joined. **Built in RT-1.**
- **D3:** the partner's included allowance starts after 7 days linked; tier features apply at once. **Built in RT-5.**
- **D4:** a 12-month keyed deletion fingerprint carries the risk tier and the "blocked by" list, with a privacy-policy line. **Built in RT-5** (V172).

How RT-5 built them (2026-12-08, gates not yet run):

- **D1.** The couple badge is now the link's own approved joint couple selfie (`user_profile_links.couple_verified_at`,
  V173), not two individual badges. Either linked partner takes one selfie of both of them doing the pose
  (Profile Hub > Partner > "Verify as a couple"); face detection wants exactly two faces; a person approves it,
  only while the pair is still linked, with no risk-score reduction and no individual badge. Unlink and relink
  clear it. Approval pins each person's main photo (the Grid thumbnail rule, `pynapli_main_profile_photo`), and
  deferred triggers on photo writes clear, when a person's main photo changes, both their own badge and the
  couple badge (founder decision (b); this reverses the old "replacing photos keeps verification" default).
  Deleting either partner closes an open couple attempt and sends its selfie to the next purge.
- **D3.** A covered partner's included Pineapple Likes and Boost start once the link is 7 days old
  (`getAllowanceEntitlement`); the tier's features apply at once. Every (re)accept writes a fresh `accepted_at`
  on both link rows, so a relink restarts the 7 days. The Store says only that the allowance "starts soon".
- **D4.** The deletion fingerprint (V172) now also carries a sealed safety record (AES-GCM under a key derived
  from K2 and the identifier, padded to a fixed size): the risk score when 50 or more, and the members who
  blocked the account. A re-sign-up or a first Google / Apple link with a matching email or identity takes the
  score back (`GREATEST`, admin floor included, with a ledger row) and the blocks back as `carried` blocks,
  hidden from the blocker's list. A canonical alias of a banned address gets the same "already registered"
  answer as the address itself. Privacy-policy line added; `AUTH_PRIVACY_VERSION` unchanged.

RT-5 residuals:

- **D3 with C4 rotation:** a subscription can still feed a new partner every 7 days and each gets the tier's
  features at once; only the included units wait. Accepted with D3's design.
- **D3 at deploy:** partners linked less than 7 days before the deploy stop receiving included units until
  their link turns 7 days old.
- **D4 recycled addresses:** an address or identity reused by someone new inherits the old account's risk
  score and blocks for up to 12 months (no message says so).
- **D4 carried blocks are invisible to the blocker:** they are kept out of the blocker's Blocked list and data
  export, so the blocker can't undo one (blocking the person again turns it into an ordinary block).
- **D4 scope:** a brand-new address or identity still starts clean; the alias check runs when a sign-up code is
  requested, not again when it is completed.
- **D1 main photo first added after approval:** a verification approved while the person had no main photo
  is cleared when one appears (the pin is strict).
- **D1 at deploy:** every existing couple badge goes off at V173 (no couple has a joint selfie yet); individual
  badges are pinned to today's main photo and survive until it changes. The demo and profile-QA seeds set the
  link column directly.

The options as they were put:

- **D1 Verified couples:** what makes a couple "verified"?
  - Recommended: a joint couple selfie (both faces, one pose), plus re-verification when the main photo changes.
  - Alternatives: re-verify on photo change only; or keep today's rule (both accounts verified) and rely on C1-C4.
- **D2 Chat history for someone joining:** when a partner joins an existing chat by invite (or rejoins the couple group), do they see the messages from before they joined?
  - Recommended: no, they see only messages from when they joined.
  - Alternative: yes, once the third party approves.
- **D3 Beneficiary rotation (pricing):** cap how often a subscription's partner benefit can move.
  - Recommended: the partner's included allowance (Pineapple Likes, Boost) starts after 7 days linked. Tier features apply at once.
  - Alternative: at most one new beneficiary per billing period.
- **D4 Deletion fingerprint:** keep a keyed hash of a deleted account's email and social identity for 12 months, with its risk tier and who blocked it. A re-sign-up then inherits quarantine and blocks.
  - This needs a privacy-policy line, like the gender-lock fingerprint the founder already approved.

## Decided by default (engineering or UX; reported, not asked)

- **"You both liked" stays live during a session.** P-3 shipped it as the core moment. The inference it allows (a partner learns which cards the other liked) is inside the couple, by design, and is documented.
- **The private 1:1 beside the couple group stays allowed.** Each person keeps their own chats, as the product spec says. Documented.
- **Psync-group approvals: every active participant must approve a fourth person,** not just any one of them. This is a consent fix, made under the "no silent adds" rule. **Built in RT-1** (V165).
- **An invite refused because the partner and the target are unmatched** is documented as an inference (as the block case already is). A redesign isn't worth it.
- **"Block both partners"** is a feature for the Messages comb, not this pass. **Done in MC-2 (M14, 2026-12-13):** an opt-in "Also block {partner}" tick, off by default, shown only for a partner the blocker can see; the server re-checks with the profile's own partner-visibility rule and ignores the flag silently otherwise (MESSAGING_SPEC "Blocking").

## Proposed slices

1. **RT-1 Privacy leaks** (R1, R6, R9, R10, R11, Psync-group approvals): small server fixes, plus D2. **Built 2026-12-08.** The independent review's fixes are in:
   - The first-message recheck keys on a Grid thread, not on `kind = 'direct'`, so a partner invite can't skip it.
   - A held first message doesn't count as a started thread.
   - An invited viewer's inbox sort time stays at their invite.

   Accepted residuals:
   - The accept side of a link invite still gives distinct codes. These are mostly race-only, because linking auto-declines other invites.
   - A Psync member who already approved still sees the Approve prompt. A repeat does nothing.
   - `markRead` and own-message delete still admit invited rows. No read is affected.
   - A delete delta can name a message from before someone joined.
   - People who joined before RT-1 lose the earlier history they could see until now. Say this in the release notes.
2. **RT-2 Entitlement leaks** (R2, R12, M2): Travel read gate and switch-off, couple policy for Psync, refund clawback. **Built 2026-12-08** (V166-V168).
   - **Cost of the gate:** a per-row plan check, about 21 µs a call on dev data, once V168's `subscriptions(user_id, current_period_end)` index is in place. Without it, the V167 status window bypassed the partial index and scanned the whole table on every call.
   - **If travellers in one radius reach the thousands:** store a `plan_held_until` on `travel_locations` instead.
   - **A refund is stored as `revoked`** even when Google has already set the expiry to the revoke time, so the clawback runs.
3. **RT-3 Link integrity** (R3, R4, C1, C2, C3, C4): the fake-couple defences that need no founder decision. **Built 2026-12-08** (V169, review fixes V170; gates not yet run); details in TRUST_AND_SAFETY_SPEC "Partner Links".
   - R3: accept refuses a restricted acceptor (`RISK_RESTRICTED`) and, neutrally, any inviter-side cause (`LINK_ACCEPT_NOT_AVAILABLE`, invite declined).
   - R4: deletion declines pending invites; only active links count as unlinks.
   - C1: photo and gender at invite (own) and accept (both); couple status needs a partner who stands: account active, not deleted, not quarantined or terminated. The partner's visibility, pause and incognito don't affect it (review decision: a real couple stays a couple while one of them is private); what other people see of the partner keeps the partner-mini rules.
   - C2: shared signup device hash or session device id at activation sets `device_overlap` and raises `link_device_overlap`; no IP is stored anywhere, so no IP comparison.
   - C3: the verification queue shows declared gender, the partner's selfie (never a soft-deleted one) and photos, and a shared-device yes/no.
   - C4: cooldown 7/14/30 days from `profile_link_unlinks`; `partner_hopping` at 3 distinct partners in 90 days, counted from `profile_link_unlinks` plus the current link, so throwaways that delete themselves still count (each deleted partner once per unlink row). The admin link review shows the same count (`distinctPartnersLast90Days`) and each unlink with its partner (`unlinks`, null once deleted).
   - Review fixes (V170): only the target's own decline (`declined_by_user_id`) starts RT-1's 7-day re-invite rule; a system decline (accept refused for an inviter-side cause, deletion, auto-decline when either links elsewhere) doesn't. `link_device_overlap` is raised at most once per account pair, `partner_hopping` at most once per account per 90 days. V169's backfill rows of already-deleted accounts follow the deletion rule.

   Accepted residuals:
   - Starting Psync refuses when the partner is quarantined or terminated (`PSYNC_NO_LINKED_PARTNER`), which may reveal that state to their own partner.
   - The readiness checks at accept (photo, gender, risk, cooldown) and the activation are not one transaction, so a state change in between (TOCTOU) can let one link through.
   - Declines made before V170 inside the 7-day window are all treated as the target's own.
   - `pairHistory` in the admin review still reads `profile_link_history`, so it no longer names a partner who deleted their account; `unlinks` and `distinctPartnersLast90Days` cover that.
   - Tonight together sessions still read any active link (the partner approves the session themselves).
   - The pair checks at accept still answer a block or the inviter's own link with distinct codes (RT-1 residual).
4. **RT-4 Messaging and like gates** (R5, R7, R8). **Built 2026-12-08** (V171; gates not yet run).
   - R5: a photo sent as the first message passes the first-message rate limit and the link/duplicate hold on its caption, before the asset is prepared. A held photo is queued and shown only to its sender. An empty caption isn't judged, so caption-less photos never trip the duplicate rule. Each chat photo is bound to one message by V171 `message_media_sends` (primary key on the asset, written in the send transaction, earliest message for older rows). The sender's own retry into the same conversation returns the original message.
   - R7: a Pineapple Like's note shows on the target's deck, Likes You and Activity as soon as it is recorded, so "delivered" means recorded. Rewinding a noted Pineapple Like undoes the swipe without a refund, so each repeat note costs another unit (no note cooldown: dropped in review round 2, KISS).
   - R8: a report adds points only when the reporter qualifies. That means contact the reported person took part in (a match, a visible message from them, or a like, Spark or album request from them), or an account 7+ days old and photo-verified. Profile views and the reporter's own messages don't count, because a throwaway can make them alone. Unqualified reports carry zero weight (not a cap: a cap would leave the target one signal from hidden), but they still reach the moderation queue and the ledger. Reporters sharing a device count once (`accountsShareDevice`). Underage reports follow the same rule (founder 2026-12-08: age is confirmed at sign-up, as on Tinder and Grindr). Severe categories lead the admin queue (since the review and the founder's 2026-12-08 call: severe categories, underage included, only from a qualified reporter).

   Accepted residuals:
   - The device check finds a match only when both accounts have a device record (the review's no-device bucket was dropped in round 2: reporters with no device record group only through partner links).
   - The same device gap applies to qualified reporters.
   - Report events from before RT-4 count as before for their 30-day window.
   - A reporter's zero-weight report still counts as their one report for that reason in the window, even if they qualify later.
   - A held photo's reviewer sees the caption but not the photo.
   - An asset sent twice before V171 keeps its extra messages.

   Review fixes (2026-12-08, after a four-area adversarial review; no migration, gates not yet run):
   - A replayed send (an idempotency-key replay of text or a photo, or the sender's own keyless photo retry) publishes nothing: no delta, no push, no act toward the recipient. A retry of a held photo a moderator removed answers with the stored message, never a fresh notification. Replays carry the photo's content type and size.
   - Only first messages store a body fingerprint, so in-chat reuse no longer feeds the first-message duplicate hold (text and captions).
   - A noted Pineapple Like's rewind says the unit stayed spent (`SwipeRewindResponseDto.pineappleRefunded`). Superseded by SEC-4 (2026-12-11): no rewound Pineapple Like is refunded, note or not, and the app notice is now "Your Pineapple Like was already delivered, so it stays used." MONETIZATION_SPEC and SWIPE_IMPLEMENTATION_SPEC match.
   - R8 qualification: a message qualifies a reporter only if they could read it as a participant (no pending or declined invitee, nothing before an invited reporter joined or after they left). Linked partners count as one reporter, as do reporters that share a device. The tenure path needs a reporter outside quarantine and terminate, and at most one tenure-only reporter counts toward quarantine. One reporter's points against one person stop at their largest single report.
   - Admin reports: severe categories first only for a qualified reporter; `?lane=severe|normal` reaches each lane.

   Review round 2 (2026-12-08, KISS: what would Tinder and Grindr do; no migration, gates not yet run):
   - One first-message definition: only the sender's visible user messages open a thread, so a held first message or a disappearing-timer notice (timers retired by MC-VO, 2026-12-14) no longer skips the link/duplicate hold, the FIRST_MESSAGE limit or the fingerprint.
   - A replay of a moderator-removed message answers `deleted`, through one helper shared by both replay lookups.
   - The "stays used" rewind notice is drawn neutral, not in error red.
   - The Pineapple-note cooldown is deleted; the no-refund rule and its notice stay.
   - The no-device reporter bucket is deleted; shared-device and linked-partner grouping stay.
   - The leftover underage carve-out code (`alwaysCountedReasons`) is deleted.
   - System reports (`source = 'system'`, e.g. a severe media-scan flag) in severe categories rank in the severe lane.

   Residuals after the review:
   - The underage carve-out is gone (founder 2026-12-08): an underage report counts only from a qualified reporter, like every category.
   - Device grouping trusts client-supplied ids: a client that sends a fresh random id per account, or a web incognito window, looks like a new device. Session device ids also fade when dead sessions are purged.
   - No selfie dedupe across accounts: one face can verify several aged accounts (each still counts as at most one tenure-only reporter).
   - Report points alone now reach quarantine only from three distinct groups.
   - A noted Pineapple Like rewound by mistake within seconds still costs the unit (the server can't tell whether the note was seen).
   - One reporter's cap uses raw ledger points, not decayed ones, so a victim's later report against the same person in the same 30 days can add nothing (accepted: one reporter can't quarantine anyone, and the report still reaches moderators).
   - Reporter grouping runs one device query per reporter pair (up to 190 for the 20 reporters compared) under the risk row lock (accepted at this scale; batch it if brigades show up).
5. **RT-5 After decisions:** D1 (couple verification), D3 (beneficiary rule), D4 (deletion fingerprint). **Built 2026-12-08** (gates not yet run); see "How RT-5 built them" above.
