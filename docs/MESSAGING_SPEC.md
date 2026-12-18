# Pynapli Messaging Spec

Last updated: 2026-12-17

## Purpose

Messaging is where Grid immediacy, Swipe matching, partner invites, private albums, and safety controls meet.

Core rule:

> Grid can start conversations. Swipe unlocks conversations through matches. Partners are invited, never silently added.

## Messaging Rules By Origin

| Origin | `ConversationDto.origin` | Gate | Messaging |
|---|---|---|---|
| Grid | `grid` | Recipient's first-message setting, blocks, risk and rate limits | Open messaging |
| Swipe match | `swipe` | Mutual match | Match-gated; a match opens it for both people (server-made, `MatchConversationOpener`) |
| Psync group | `psync` | Target consent + both linked partners liked (a together match) | One group of the couple and the target (P-8), server-made only |
| Partner invite | none of its own | The linked partner and the third party accept | The partner joins an existing chat, which becomes a group and keeps its origin |

A client opens a conversation (`POST /v1/messages/threads`) with `grid` or `swipe` only; any other value is
`INVALID_CONVERSATION_ORIGIN` (400). MC-7 (P1): the retired `intro_note` origin is gone (its open was already
refused, as `MESSAGING_NOT_ALLOWED`); the V164 CHECK still lists it, unused. Clients treat `origin` as an open string:
an unknown value renders as a plain inbox row with no chip, never an error. A Pineapple Like note shows on the
like in Activity and never opens a chat.

Grid first-message settings (the recipient's `grid_message_policy`, server-enforced when a Grid
conversation is opened): everyone, verified members only (sender photo-verified, `profiles.verified_at`),
matches only, or no one. Blocks and risk gates apply first. Every refusal is the same
`MESSAGING_NOT_ALLOWED`, so it never reveals which option refused. The setting gates opening, and (RT-1,
red team R10) the first user message of an empty direct Grid thread re-reads it (text and photo), so an
empty thread opened earlier never pre-authorises a message the recipient no longer allows; a match since
the open lets the pair talk. Once a thread has a user message (not unsent) it keeps working from the inbox. Swipe and Psync match chats (`swipe` origin, and the P-8 `psync` couple group) never read
it. The public profile's `allowGridMessages` applies the same rule for the viewer, so the Message
button matches what the server allows.

MC-4 (M19, 2026-12-14): the setting is about starting a conversation, not reaching one that exists. Opening
looks the pair's direct thread up first; a thread already under way (a visible user message from either
person that was not unsent, or the pair has matched) reopens from the profile as it does from the inbox, even after the target
chose "No one" or turned Grid messages off (`directThreadAlreadyStarted`). An empty thread, or no thread,
still reads the setting. The profile's `allowGridMessages` mirrors this. Blocks, hides and unmatches still
refuse first (`requireNoDirectBlock`). A thread whose only message was unsent counts as empty for the opener
who unsent it, in the open, the profile button and RT-1's first-message re-read alike (`deleted_at IS NULL`),
so after Sam chooses "No one", Alex can neither reopen it from the Grid nor post into it; a matched pair still
can. The other person received that approach (the thread stays in their inbox), so the re-read does not apply
to them (Option A, 2026-12-14): Sam can still reply whatever Alex's own setting says now, incognito or "No one"
included. A non-opener posting into a thread the other person never wrote in (one they reopened from the Grid)
is still re-read. The open and profile-button gates stay as they are: they govern starting from the Grid, and
Sam reaches Alex's thread from his inbox.

### Starting from a profile (2026-11-24, Section 2, plan G6)

On a Grid profile that allows grid messages, the first message is typed in the profile's
"Say something…" composer instead of behind a Message button. Sending calls the same two endpoints
the conversation screen uses: get-or-create the Grid direct conversation (`POST
/v1/messages/threads`, origin `grid`, so the recipient's first-message setting still decides),
then the normal message send with a client idempotency key. The key is made once per (recipient,
body) and reused when the viewer taps send again after a failure; nothing retries on its own. On
success the profile closes and the conversation opens by id, refetched over HTTP. The draft belongs
to the person it was typed for: paging to the next profile clears it, and the pager does not move
while a send is in flight. Message bodies are never logged. When the profile carries
`messagingUnavailableReason = "VERIFY_TO_MESSAGE"` the profile shows "Verify to message" (opens
photo verification) instead; other refusals keep the disabled Message button and the server's
uniform `MESSAGING_NOT_ALLOWED`.

## Thread Types

- Solo thread: two individual users.
- Match thread: created from Swipe match.
- Partner-invited thread: one or both linked partners have joined by consent.
- Psync couple group (P-8, founder decision F2): made only by a valid together match (below).

### Psync couple group (P-8)

A Psync together match (a `psync_session_matches` row of kind `together`: both linked partners liked the
target in one session and the target answered as together-open, answered the couple's card, or liked one
partner in Swipe while together-open) opens ONE group conversation holding partner A, partner B and the
target T, instead of a 1:1 per partner. The together match is the consent, so this is the one place people
start in a group without an invite.

- **Shape:** `conversations` kind `group`, origin `psync`, created by T; three active
  `conversation_participants` (nobody invited); no `direct_conversations` row; `psync_match_conversations`
  (V164) names the trio and is unique per (couple, target), so the same three matching together again reuse
  it. Never keyed on a side effect's `pairSessionId`, which ordinary Psync matches carry too.
- **Creation:** in match side-effect delivery (`MatchSideEffectDelivery`), get-or-create under both Swipe
  pair locks of the trio; idempotent whichever MATCH effect arrives first, or if only one does (a
  like-back or the R2 mirror). Gates, read in that transaction: both matches exist; no block among the
  three; no unmatch between T and either partner; no "Hide from people you know" between T and either
  partner, either way; the couple still actively linked to each other (`user_profile_links`, by their
  user ids); all three active, not deleted, visible and outside quarantine/terminate. When a gate fails,
  each pair whose match still exists gets its ordinary swipe 1:1 instead, so a valid match always reaches
  Messages (a couple who unlinked before delivery gets two 1:1s). A group made earlier stays after a later
  unlink: everyone in it already knew the three of them matched. An existing group is reused as it is:
  someone who left is never brought back (that pair then falls back to its 1:1). An existing 1:1 between a
  partner and T is left alone. When several together matches name the same pair (a partner relinked with
  someone else and matched the same target together again), delivery opens the newest one's group.
- **Alive:** visible and usable only while T and at least one partner are active participants. A member's
  account hard-deleted later cascades away the `psync_match_conversations` row, so the group is hidden for
  the other two as well (accepted: deletion is rare and the two can still match or message 1:1).
- **Listing and rail:** listed for each of the three while empty. The partners are listed through their
  match with T, an active participant (`PSYNC_GROUP_FOR_VIEWER_CLAUSE`, with the matched 1:1's
  hidden-from rule); T is listed as the group's creator (`created_by_user_id` is T), as any creator is.
  For everyone the ordinary "Hide from people you know" group rule still applies on top: a conversation
  in which every other active participant hides from the viewer is not the viewer's. ONE rail item per
  person (T has two matches in it, one item; `psync_group_rail_acknowledgements`, V164), cleared by the
  first message the person can see: a message from someone hiding from the viewer never clears the
  viewer's item (nor does opening the group when only such messages are in it). The clearing is stored
  for all three when the sender hides from nobody; while the sender has any active hide rule (tokens are
  per viewer, so the write can't tell whom), it is stored only for the sender, and the others' items
  clear on their own read mark or the next message from someone else.
- **Opening it:** the swipe/like-back response (`MatchDto.conversationId`), the match moment
  (`MatchCelebrationDto.conversationId`), the Psync recap (`PsyncMatchDto.conversationId`) and the
  Activity match row (`ActivityEventDto.conversationId`) name the group, only to an active member of it,
  and when several groups hold the pair, the newest live one the viewer is in. If the group is still
  owed (a MATCH effect of the trio not yet delivered: the fast path failed and the drainer hasn't run;
  and no pair of the trio has a 1:1, which a fallback delivery that failed a later step would have opened),
  the response, moment and recap lookups first run the same idempotent, locked opener (and its gates),
  so "Send a message" never mints a 1:1 beside a group the drainer makes a moment later; once delivery
  ran, a lookup never re-decides (it never makes a group beside 1:1s delivery opened). Delivery opens the
  conversation before it writes the Activity match row, so that row never exists ahead of the group.
  Clients open by id and fall back to the 1:1 when the id is absent (older servers, or a refused group).
- **Not counted as chatting:** the Grid "Haven't chatted" filter and the destination-reach tie check read
  only direct conversations, so messages in a psync group don't count there (accepted residual).
- **A partner-to-target 1:1 stays possible (deliberate):** the group never stops either partner and the
  target from having their own 1:1 by the ordinary rules (the Grid with the recipient's first-message
  setting, or the swipe-origin match route); it is just never opened automatically for a together match.
  A Grid 1:1 they already had is never touched or moved.
- **Blocks:** a block between two of the three closes the group for those two (the ordinary group rule:
  a blocked participant closes it for both sides); the third person keeps it. Accepted residual: B keeps
  a group in which T, blocked by A or blocking A, can no longer read B.

No thread type is a shared account. Participants are always individual accounts.

## New-Matches Rail

The rail at the top of Messages is the only persistent place a new match shows (matches are not in
the Activity badge, and the Messages badge counts unread messages). The server decides it, per viewer,
as `ConversationDto.newMatch`; clients render it and do not infer it from origin or last message.

- A direct conversation is a new match for the viewer when the pair has a match, the viewer's rail
  item for it has not been cleared (`match_inbox_acknowledgements.rail_cleared`, V115), and nothing the
  viewer can see has been posted since the match.
- **Fresh match (no messages):** in both people's rails until the first message, opened or not (the
  behaviour before the flag). Both people see it: a matched pair's conversation is listed for both even
  while empty (before, only its creator, the person whose swipe made the match, saw it).
- **Match with people who had already talked** (a Grid conversation reused by the match): in each
  person's rail until that person opens the conversation. Opening marks it read
  (`POST /v1/messages/threads/{id}/read`), which clears the opener's item only (opening an empty match
  is recorded but clears nothing). The match moves the reused conversation up to the match time so it
  is on the first inbox page.
- **A message ends it for both, for good.** When a message becomes visible in a matched pair's
  conversation (a text or photo message sent visible, or a held message
  released from review), both people's items are cleared in that same transaction. The clearing is
  stored, not inferred from the messages still present, so a message purge never brings an
  item back. A held message clears only its sender's view until it is released.
- Opening means marking read, so a match on a thread that is already open (the open-thread refresh
  marks it read) is cleared without a separate tap: a thread on screen counts as seen.
- Blocks drop the whole conversation from the inbox, rail item included. An unmatch deletes the match,
  which ends it. Deleted, banned and hidden counterparts are handled exactly as for the conversation.
- The rail reveals only that the two matched, which both already know. Matches made before V115 whose
  conversation has any message are cleared for both; those without messages show as before.
- The hint under a rail-only inbox says "Say hi" only when every rail match is still empty; with a
  match that already has messages it says "Tap a new match to open your conversation."
- Clients refetch the inbox after opening a rail item; WebSocket deltas stay a refetch hint.

## Unmatch (S2-1, 2026-12-01)

Either person in a match can unmatch from the conversation's overflow menu ("Unmatch", after a
confirmation). The menu item appears only when the server names the match counterpart on the
conversation (`ConversationDto.matchedUserId`, per viewer; null for a chat without a match, after an
unmatch, and from older servers). `POST /v1/swipe/unmatch` (SWIPE_IMPLEMENTATION_SPEC "Unmatch").

- Silent: no push, no system message, no realtime hint and no Activity row for the other person.
- The match row is deleted (new-matches rail item and acknowledgements go with it) and the pair is
  recorded in `swipe_unmatches` (V143).
- The conversation is handled exactly like one with a blocked person (`MessagingConversationGuard`),
  for both people: not listed, `CONVERSATION_NOT_FOUND` / `MESSAGING_NOT_ALLOWED` on every call, no
  sends, and no new direct conversation between them (`MESSAGING_NOT_ALLOWED`, also from the Grid; the
  profile's `allowGridMessages` is false for the pair, `messagingUnavailableReason` null). Nothing is
  deleted: messages and participant rows stay server-side under the normal retention rules, so a
  message or profile report can still be filed and moderators still see the text. A group (a partner
  was invited in) that holds the unmatched pair is hidden from both of them, as with a block; the other
  people in it keep it.
- Psync couple group (P-8): a together match is two matches in one group. Unmatch from the group sends
  the group's `conversationId` (`UnmatchRequestDto.conversationId`): T ends the matches with every
  partner still an active participant and still matched (both, normally) atomically (the pair locks,
  sorted; participation read under them), they leave, and the group is gone for all three; a partner ends
  only their own match with T and leaves, so the other partner and T keep talking. A partner who already
  left the group is never named and keeps their match (and any 1:1) with T, even when a stale request
  names them; someone outside the group passing its id only ends their own pair. The server says per
  viewer what the menu does: `matchedUserId` names an active matched counterpart, and
  `ConversationDto.unmatchEndsPsyncMatch` is true for T while both partners are in it. Then the client
  asks "Unmatch this couple?" (it ends the match with both and closes the chat for everyone, silently)
  and offers no combined "Unmatch and report", which would report one partner T did not pick; reporting
  one person stays on the message and profile report paths. With one partner left, T sees the ordinary
  named copy and report. Without the id (older
  clients) only the named pair's match ends; in a psync group the partner of that pair always leaves,
  whoever unmatched, so T unmatching A leaves B and T talking. Matches made before P-8 keep their two 1:1s,
  and an unmatch there ends only the viewer's own.

## Partner Invite Flow

Rules:

- A user can invite their linked partner into an existing chat.
- The linked partner must accept.
- The existing third party/parties must accept before the partner joins.
- No silent adds.
- Denial should be neutral.
- Anyone can leave anytime. MC-3 (M4): "Leave chat" sits in the conversation's overflow menu for any group the
  viewer is an active member of, on the Messages tab's full-screen chat and in the overlay sheet alike (the
  inline Leave button is gone), behind the "Leave this chat?" confirmation; while the request runs the header
  reads "Leaving…" and the item is disabled ("Leaving…"); on success the chat closes and the inbox refetches. An
  invited viewer answers the invite instead.
- MC-3 (M8): when one of the original pair leaves a 1:1 that grew into a group, the leave transaction deletes
  its `direct_conversations` row, so the pair's next open (either side) creates a fresh 1:1; the old group's
  history stays sealed for the leaver and readable for those who stayed. A third person (an invited partner)
  leaving keeps the mapping, so the pair are never split across two threads. An unmatched pair is still refused
  before any lookup. Pairs stranded by a leave before this fix stay locked out (no backfill). The fresh 1:1
  follows the empty-thread rule even for a matched pair: it lists for its opener only until a message is
  visible (the match was already cleared from both rails, so it is no new match). Decided: the deleted mapping
  also ends the pair's reach "chat tie" (`DestinationReachSql.visibleTie`, SWIPE_IMPLEMENTATION_SPEC), though
  the group stays in the stayer's inbox: the leaver walked out.
- Album access does not transfer to the partner.

Recommended cooldown:

- If the third party or the invited partner denies a partner invite, require a 24-hour cooldown before re-inviting that same partner to that same thread (implemented for both, 2026-11-19).

### Several invites at once (2026-11-19)

Each side can invite their own partner while another invite is still open; every open invite is
answered on its own (`partner_chat_invites` already allowed one open invite per partner per thread).

- `ConversationDto.partnerInvites` lists every open invite the viewer is party to, newest first: all of
  them for an active participant, only their own for an invited person. The single `partnerInvite`
  stays for older clients and is the invite the viewer answers first (their own as invitee, else one
  awaiting their approval, else the newest); with one open invite it is that invite, as before.
- Accept and decline resolve the invite on the server. An invitee answers their own invite (they have
  at most one open per thread) and nothing else. Anyone else approves or declines as the third party
  the invite named by the optional `inviteId` query parameter (an id from another conversation is
  refused). Without an id (older clients): a repeat by someone whose own invite here was resolved after
  a still-open invite was created is a retry of their own answer (a lost response): an accept succeeds
  without changing anything, a decline is refused; otherwise the call acts only when exactly one open
  invite awaits this caller's approval, and is refused (`PARTNER_INVITE_NOT_FOUND`) when there are none
  or several. So a retry never approves someone else's invite.
- **Approval rule:** in an ordinary thread the third-party approval of an invite comes from any one
  active participant who is not that invite's inviter. In a Psync couple group (RT-1, 2026-12-08, consent
  default) EVERY active participant other than the inviter must approve (`partner_chat_invite_approvals`,
  V165, read live at each accept, so someone who became active since must approve too); any one decline
  declines. Invited people are not active, so an invited person never approves another invite, and two
  partners invited at the same time cannot approve each other in. Open: the client still shows Approve
  to a group member who already approved while others have not (the server makes a repeat a no-op).
- **History for someone joining (RT-1, red team R1, founder decision D2, 2026-12-08).** An invited
  person reads no messages at all (thread, pagination, inbox preview, unread count) until they are
  active, even after their own yes. Someone who joined by invite (`invited_at` set: a partner brought in,
  or anyone re-invited after leaving, including a P-8 group member) reads only messages created at or
  after their `joined_at` (set at activation); leaving and rejoining never brings back the gap. The people
  a thread was made with (Grid open, match, Psync together match) read all of it. The same window gates
  photo reveal. Not covered: an invited person's inbox row still moves up when the others write (no
  content).
- **An acceptance is for the group as it was.** An invitee who said yes and is still waiting for the
  chat's approval is set back to pending, in the same transaction, whenever the people already in the
  chat change: someone else becomes active (an invite completes) or an active person leaves. They must
  accept again, seeing who is there now, or decline. A new invite alone does not reset anyone: invited
  people are not shown to other invitees (below), so it does not change what they agreed to.
- **No joining blocked people.** The transaction that makes an invitee active re-checks blocks, either
  way, between them and every active participant and every other open invitee, and refuses with the
  generic `MESSAGING_NOT_ALLOWED` (nothing changes) if there is one.
- **What an invited person sees.** Until they are active, an invited person sees only the active
  participants and their own invite: never the other open invitees, nor who invited anyone else
  (`invitedByUserId` is omitted for others). This holds for the thread detail, the read mark, the inbox
  row and the `partnerInvites` list; Activity rows and pushes only ever name their own inviter. Once
  active they see everyone, including "Riley, invited by Sam": that is intended, since inviting a
  partner into a chat is the inviter's own choice to show the link to the people in it.
- **Cooldown after either decline.** A decline by the invited partner or by the third party starts a
  24-hour cooldown for that partner in that thread; re-inviting is refused with
  `PARTNER_INVITE_COOLDOWN`. The read mark tells the inviter's client
  (`ConversationDto.ownPartnerInviteCoolingDown`) to hide the manual Invite button meanwhile.
- **Leaving ends your invites (AC-6 fix).** When the invited partner leaves the thread from the invited
  seat, or the inviter leaves (by hand or through an unmatch), every open invite between them in that
  thread is resolved in the leave's transaction as the unlink does: `partner_status = 'declined'`,
  `resolved_at = now()`, no third-party decline. When the inviter leaves, the invitee's `invited` seat is
  declined too, so the thread leaves their inbox and their Activity Requests row and badge go at once.
  As a decline by the invited partner it starts the 24-hour cooldown above for that partner in that thread.
- Blocks, `RISK_RESTRICTED` and the switch to a group conversation work per invite exactly as for a
  single invite; declining one invite leaves any other open invite untouched. A person a block hides
  the thread from cannot accept, approve or decline in it.

### Bring your partner (shortcut, 2026-11-18; parallel 2026-11-19)

A server-decided offer that makes the invite above obvious on a match; it is not a second consent
path. The read mark every client open and refresh ends with (`POST /v1/messages/threads/{id}/read`)
carries `ConversationDto.partnerOffers` for the viewer, computed in one query
(`JdbcMessagingPartnerOfferSql`); the plain detail read and the inbox list do not. The conversation
chrome renders it in place of the small "Invite partner" button, beside any open invite's status, so
each side can bring their own partner while the other side's invite is still open (no new surface,
notification or badge; without the field the chrome is as before). The match moment keeps its two
actions (Send a message, Keep swiping): partner invites live in the conversation.

- **Own partner (`bringPartner`):** "Bring Jo into this chat?" with one "Invite Jo" button, which is the
  ordinary `POST .../partner-invite`. The partner and a third party still accept exactly as above.
  Nobody can invite someone else's partner: the server invites only the caller's own active link.
- **Another participant's partner (`participantPartners`):** a note, "Sam is linked with Riley. Ask Sam
  if Riley would like to join.", shown only where Sam's `partner_visibility` already shows Riley to the
  viewer (public; verified-only to a photo-verified viewer; matches-only to a match; hidden never),
  and Riley is active, visible, not incognito, not quarantined/terminated, not hidden by the viewer and
  not blocked either way with the viewer (the Grid/Swipe partner-mini rule). No action: only Sam can
  invite Riley.
- **Only on a match:** the conversation's direct pair has a `matches` row (it survives the switch to a
  group), and the viewer is an active participant.
- **In parallel:** another open invite does not hide the offer; see "Several invites at once".
- **Final once used:** a partner who has had any invite to the thread (pending, accepted or declined)
  is never offered or named there again. Declining stays quiet, and for 24 hours after a decline the
  manual button is hidden too (server-decided, `ownPartnerInviteCoolingDown`).
- **Blocks:** a block in either direction between any two of the people who would be in the thread
  (current active and invited participants plus every partner this viewer would be offered or shown)
  removes the whole offer for that viewer, without saying who blocked whom. A partner the viewer may
  not see (hidden, incognito, blocked with the viewer, and so on) is left out of every check, so their
  blocks never change what the viewer sees. The chrome then falls back to exactly what a viewer with no
  offer for any other reason sees (the small Invite partner button), and an invite that a block refuses
  gets the same generic `MESSAGING_NOT_ALLOWED` as before.
- **What the offer reveals.** It names only partners the viewer could already see on that person's card.
  Its absence on a match is shared by several ordinary reasons (the viewer is risk-restricted, the
  partner was invited before or is already in the thread, or a block), so it does not say
  which. What stays inferable, and was before this feature: a viewer who knows none of the other reasons
  applies can conclude that some block exists among the people involved, never who; and the manual
  invite's `MESSAGING_NOT_ALLOWED` still tells the inviter that their partner and someone in the chat
  are blocked, as it always has (the refusal itself cannot be hidden without inviting silently).
- **Risk:** a quarantined or terminated viewer is not offered their partner (the invite would be refused
  with `RISK_RESTRICTED`).
- **Psync couple group (P-8):** a together match opens one group already holding both partners, so
  neither partner is offered the other; the target is offered their own partner (couple + couple reaches
  four through the ordinary invite and approval). Offers there need the viewer to be an active participant
  with a match with another active participant. The earlier "second Psync conversation offers nothing"
  dedupe is gone: together matches made before P-8 keep their two 1:1s, and each offers like any match
  (both couples could then build two groups of four; accepted for those legacy pairs). One partner's
  private solo match never changes the other partner's offers.

Four people (couple + couple) after a match, both invites sent in parallel: Alex opens the match (1)
and taps Invite Jo (1); Sam opens it (1), approves Jo (1) and taps Invite Riley (1); Alex approves Riley
(1, in the thread already open); Jo opens the invite (1) and accepts (1); Riley opens it (1) and accepts
(1): 10 taps in two rounds (invites, then answers). Before, invites ran one after the other: 11 taps in
three rounds, with Alex reopening the thread to approve Riley. Of the 10, six are decisions that must
stay (two invites, two approvals, two accepts) and four are navigation (each person opening). If an
invitee says yes before the other partner has joined, their yes is reset when that partner joins and
they accept once more (one extra tap, deliberately: they now see who is there).


## Media And Private Albums

Private album access is not the same as sending a photo.

Message media rules:

- Sent photos use consent-tap reveal where feasible. An ordinary photo, once revealed, stays revealed
  for that recipient; a view-once photo (MC-VO, see "View-Once Photos") never gets a URL and opens once.
- Full media loads only after recipient action.
- Private album grants are explicit and revocable.
- Each participant reveals (or, for a view-once photo, opens) media independently in multi-person threads.
- Linked partner does not inherit photo or album access.
- Photos are not saved to device by default.
- **A photo as a first message (RT-4, red team R5, 2026-12-08)** passes the same first-message gates as
  text: the first-message rate limit, and the link / contact-handle / duplicate hold on its caption (a
  held photo is queued for review and shown to no one but its sender until released, exactly like held
  text). An empty caption is not judged or fingerprinted, so caption-less photos never trip the
  duplicate rule. All before the asset is prepared, so a refused send changes nothing.
- **A chat photo goes out once (RT-4, R5).** An uploaded chat photo is bound to the one message that
  sent it (V171 `message_media_sends`, primary key on the asset, written in the send transaction); any
  other send of it is `MEDIA_ALREADY_SENT` (409), while the sender's own retry into the same conversation (any idempotency key)
  gets the original message back. Rows sent before V171 bind each asset to its earliest message. A purged
  message leaves its asset spent.
- **A replay publishes nothing (RT-4 review).** Any send answered with an earlier message (an
  idempotency-key replay of text or a photo, or the sender's own keyless retry of a photo) returns that
  message as stored, with the photo's content type and size, and sends no delta, no push and records no
  act toward the recipient: the original send already published whatever it could. A replay of a held,
  moderator-removed or deleted message is answered the same way (the sender's own message; the canonical
  refetch shows what is left of it), never as a fresh notification.
- **Only first messages are fingerprinted (RT-4 review).** `body_fingerprint` is stored only on a first
  message (text or caption), so reusing words inside started chats never feeds the 24-hour
  first-message duplicate hold.

## Message States

Base states:

- Sending (client-only "Sending…" bubble, MC-6)
- `MessageDto.deliveryStatus`: `sent` or `read` on the viewer's own messages (`read` is server-masked, below),
  `received` on everyone else's, plus `held_for_review` (shown to the sender only) and `deleted`
- Failed (client-only "Not sent" with Retry, MC-6)

Paid states:

- Social/Select: read receipts, visible only when both sender and active recipient participants are receipt-eligible. The `message_read` socket delta follows the same rule (SEC-5): it goes to the reader and to participants whose plan includes read receipts, never to a Free member.
- MC-4 (M1, 2026-12-14): a read mark only moves forward, to the newest visible message (with nothing newer
  than the mark set on joining, an empty thread's mark doesn't move; it used to take a fresh now() on every
  call), and one that moves nothing publishes no `message_read`. A client answers `message_read`
  by refetching the open thread with no read mark of its own. Together these end the loop where two open
  chats answered each other's receipt with another `POST .../read` until the rate limit.
- MC-4 (M9): a hidden app (web: a hidden tab, whose socket stays open) never refetches or marks the open chat
  read; the resume refresh does on return. Nobody saw it, so the sender never sees Read. A refetch skipped while
  hidden is owed: a return inside the resume throttle (a quick tab switch) still refetches the open chat, marks it
  read and quietly refreshes the inbox (`AppResumeRefresher.catchUp`, `ConversationStateHolder.catchUpAfterHidden`).
- MC-4 (M10): a successful read mark clears the inbox row's unread at once. The in-app message banner never
  names the chat open on screen, and the inbox refetch of an app resume or a socket reconnect is quiet: it
  re-baselines the banner instead of announcing what the push already told (Activity's A6 rule). A delta
  refetches the open thread before the inbox, so the row never flashes unread.
- Select: typing status, delivered as a short-lived realtime hint.

Trust/safety internal states:

- Held for review
- Removed
- Blocked

Client copy can stay minimal, but server state must be honest.

## Deletion

Default:

- Users can delete their own sent messages.
- Deletion removes the message for everyone.
- A placeholder appears: `[Name] deleted a message`.
- MC-1 (M2, 2026-12-13): a photo deleted for everyone is never served again, to anyone (a recipient who
  revealed it and the sender included): the thread page, inbox preview and reveal reads return no media
  for a deleted message (`MESSAGE_MEDIA_SELECT_COLUMNS`), and `MessagingDtoMapper` drops `mediaAssetId`
  and `mediaUrl` whenever `deletedAt` is set (nor do the account export's sent-message rows). Deleting
  it soft-deletes its `media_assets` row in the same transaction, unless something still shows it: a live
  album placement or another message still showing it. The media cleanup sweep (`JdbcMediaCleanupRepository`,
  soft-deleted branch) then deletes its storage objects after the soft-delete retention (30 days) and keeps
  the row, stamped `storage_purged_at`, for the message. Evidence holds are the sweep's, checked at purge
  time: while a message showing it is under an open review (`message_review_queue`) or an open report, or
  the media itself is under an open report (filed before or after the delete), the bytes are kept; they are
  purged once the hold ends. A moderator can still take reported media down after its owner deleted it.
  There is no moderator viewer for chat photos today: the kept bytes are reachable only from storage.

Unlinking:

- SEC-7: unlinking, or blocking your linked partner, resolves every open partner chat invite between the
  two (either direction) and declines the invited seats. Accepting a partner chat invite re-checks the
  active link under the link lock (`PARTNER_INVITE_NOT_FOUND` once it has ended). Sending one does too
  (`LINKED_PARTNER_NOT_FOUND` once it has ended), so no invite or invited seat is written after an unlink.

## View-Once Photos

MC-VO (founder decision 2026-12-13): view-once chat photos are the only ephemeral messaging feature. Free
for everyone: no plan gate, no counter, no upsell.

- **Sending.** After picking a photo the sender can switch on "View once" (off by default). A view-once
  photo carries no caption (`VIEW_ONCE_NO_CAPTION`, 400), so no text sits outside the guarantee in the inbox,
  push or export. `SendMediaMessageRequestDto.viewOnce` (defaulted false for older clients) is stored on
  `messages.view_once` (V195, photo-only by CHECK). The usual upload, SEC-3 re-encode, optional Cloud Vision
  `CHAT_MEDIA` scan, first-message gates and send limits apply.
- **No URL, ever.** `MessagingDtoMapper` returns `mediaUrl = null` for a view-once photo to everyone, the
  sender included, on every read path (thread page, inbox `lastMessage`, send and replay). The asset id, type
  and size stay so the client can draw a tile; `mediaRevealed` stays false. No signed or CDN URL for the asset
  ever exists, so nothing can be replayed or edge-cached. The sender can't view their own view-once photo
  (they have the original).
- **Opening is the single enforcement point.** `POST /v1/messages/{messageId}/view-once/open` returns the
  bytes (the stored `image/jpeg` or `image/png`, `Cache-Control: no-store`, `Content-Disposition: inline`),
  never a URL. The bytes are read first, then the open is claimed in the per-recipient `message_media_reveals`
  ledger (a row on a view-once message means "this recipient opened it"; `revealed_at` is the open time) with
  the same guards as a reveal: an active participant who joined before the message (RT-1), not deleted, not
  sent by the caller, conversation open for them (no block, unmatch or hide), and not a photo the thread read
  leaves out for them ("Hide from people you know": the sender hides from them). A storage failure never spends
  the view.
  - Limits: `RateLimitedAction.VIEW_ONCE_OPEN`, 120 opens an hour per member (a 30-second re-serve counts),
    checked before the route reads anything; and one open per (member, photo) at a time per instance, so
    parallel opens of one photo never each hold a copy of the bytes.
  - `VIEW_ONCE_NOT_AVAILABLE` (404): not view-once, deleted, the caller is the sender, not an eligible
    participant, or the asset is gone.
  - A second open within 30 seconds of the first returns the same bytes again (a recovery window for a
    dropped response; the same viewer already has these bytes). The client never offers a re-open; it retries
    once, only on a network error.
  - After that, `VIEW_ONCE_ALREADY_OPENED` (410): "This photo was view once and has been opened."
- **"Opened".** For a recipient, they have opened it. For the sender, every eligible recipient (an active
  participant other than the sender who joined at or before the message, and whom the sender does not hide
  from: the thread never shows them the photo) has opened it, and at least one has. No "1 of 2" count. Every
  read path the sender gets the photo on (thread, the thread's own conversation row, inbox `lastMessage`, read
  mark, send replay, single-message read) applies this hide-aware rule in one place (`JdbcMessagingRepository`),
  so they all agree. A winning open publishes `conversation_updated` (ids only) so the sender's thread
  refetches and flips to "Opened".
- **Spent.** When the open makes the photo opened by every eligible recipient, the same transaction
  soft-deletes its asset. Eligibility can also shrink without an open: when an active member leaves (the
  thread's Leave, or an unmatch making one of the pair leave a group), the leave transaction soft-deletes the
  asset of every photo in the conversation that is now spent. Any other shrink (a "Hide from people you know"
  rule bound after the last open, from the last member who had not opened it) is caught by
  `DataRetentionService`'s spent view-once sweep on its usual cadence: every opened view-once photo with a live
  asset is re-checked, one conversation at a time under the same conversation lock as the open, and a spent
  one's asset soft-deleted (V196 indexes the candidates). Until that run the sender may read "Opened" while the
  asset is still live; nobody can open it meanwhile. MC-1's media cleanup
  sweep then purges the bytes after the 30-day soft-delete
  retention, unless an evidence hold applies (an open review or report on the message, or a media report
  naming the owner), so a recipient can still report after opening. Those 30 days are not a serving window:
  the open route refuses. Unopened photos never expire; "Delete for everyone" and account deletion work as for
  any photo.
- **The legacy reveal refuses.** `POST /v1/messages/{messageId}/reveal` returns `VIEW_ONCE_NOT_AVAILABLE`
  for a view-once photo and writes no ledger row, so an old or modded client gets neither a URL nor a spend.
  Ordinary photos keep tap-to-reveal unchanged.
- **Push and previews.** The push stays "Someone sent you a message." (no body, no URL, no "photo" hint). An
  uncaptioned photo previews as "Photo", a view-once one as "View-once photo".
- **Reports and export.** Report evidence reads `[view-once photo <id>]`. The data export lists `view_once`
  on sent messages, never bytes.
- **Viewer.** A full-screen secure sheet (`PynapliSheet(secure = true)`: its own window is FLAG_SECURE from
  creation via `SecureFlagPolicy.SecureOn`, also when it opens inside the overlay conversation sheet, and the
  Activity window is held secure too) shows a spinner, then the image with a 10-second countdown. It closes at
  zero, on dismiss, on any trip to the background or loss of focus (closed synchronously by the shells, not by
  a Compose effect), when another conversation opens, and on sign-out; the view is spent at the server claim,
  not at close, and a load or countdown still running never shows the photo again. It fails closed: a load or
  countdown that still owns the viewer but finds the open conversation changed, or is cancelled, closes it
  rather than leaving the photo up without its countdown, and a slow thread fetch from an earlier open never
  replaces the conversation opened after it. The image is decoded by
  Coil from the `ByteArray` with memory and disk caches off, and the bytes are released on close.

| Platform | Screen capture | Notes |
|---|---|---|
| Android | Blocked (FLAG_SECURE: screenshots, recording, casting, Recents thumbnail) | Closes on `onPause` and `onStop` |
| iOS | Blocked via a secure text-field layer hosting the image; blurred while `UIScreen.isCaptured`. Fails closed: if the secure layer isn't there, "Can't show this photo securely on this device." and no photo, and the composer doesn't claim screenshots are blocked | Closes on `sceneWillResignActive` (`appWillResignActive`) and `stopRealtime`. Compile-verified only: QA pending a Mac |
| Web | Not blockable: the composer says "Browsers can't block screenshots." | Canvas-drawn (no `<img>`), bytes from a no-store POST, closes on `visibilitychange`/`blur` |
| Desktop (dev-only) | Not blockable | Same as web |

A second camera always works, so copy only ever says "screenshots are blocked", never "can't be saved".

**Legacy drain.** The old disappearing-message timers (removed in MC-VO, V195; the expiry route is 404) leave only already-stamped `expires_at` rows, still filtered and purged until a contract migration drops the columns (IMPLEMENTATION_AUDIT "MC-VO follow-ups"). Purges run after `PYNAPLI_EXPIRED_MESSAGE_GRACE_DAYS` (default 30; TRUST_AND_SAFETY_SPEC). Old "Disappearing messages set to …" system notices (`message_type = 'system'`) still render in the thread as history.

## Blocking And Reporting

Blocking:

- Immediate.
- Bidirectional visibility removal where possible.
- Archives or disables the thread.
- MC-1 (M6, 2026-12-13): realtime fan-out follows the inbox rule. A member for whom the conversation is
  closed (a block either way with anyone else still in it, or nobody left in it for them but people hiding
  from them or unmatched with them: `MessagingConversationGuard.isClosedFor`) gets no delta of any kind
  (`message_created`, `conversation_updated`, typing, read, `message_deleted`) and
  no message push when someone else acts there, so a member who blocked another member never hears of a
  group the app shows as gone. Whoever acted always gets their own delta. `MessagingRealtimePublisher`
  applies the rule to every recipient set (callers hand it the conversation, not a participant list) and
  message pushes reuse the delta's recipients, so nobody the sender hides from gets a push either.
- Offers to also block a visible linked partner (opt-in; never reveals a hidden link). MC-2 (M14,
  2026-12-13, founder decision): the profile's Block confirmation shows an "Also block {partner}" tick,
  unticked every time, only when the profile carries a `linkedPartner` for this viewer (never the viewer
  themselves). `BlockUserRequestDto.alsoBlockLinkedPartner` asks the server, which re-resolves the partner
  with the same rule that fills the profile's `linkedPartner` (`ProfileService.visibleLinkedPartnerUserId`:
  block, risk, contact-hide and own-hide gates, the profile's discovery gates, the partner-visibility
  SQL), read before the main block. A partner it would not show is ignored silently: same response, same
  Blocked list. A shown partner gets a second ordinary block in the main block's transaction, only while
  the target and partner are still linked (that link and the blocker's own link rows are locked FOR UPDATE
  first, in one id-ordered statement, so two couples blocking each other at once can't deadlock), with the
  SEC-7 sever path; each row is undone on its own from the Blocked list. The client keeps "the viewer"
  from the auth session, not the Profile Hub's `me` (absent on a cold start or offline). One request, so one rate-limit hit. Never automatic: it would
  reveal hidden links and punish a partner who did nothing.
- MC-2 (M7): a 1:1 chat's overflow menu offers Block and Report (the profile's dialogs; a profile report).
  No "Also block" tick there: the chat has no profile loaded, and fetching one would record a profile
  view. Groups reach each member through their profile: MC-3 (M7), a group header shows its title with no
  presence line, and its people icon (also the avatar and title) opens a member sheet (`PynapliSheet`) listing
  the active members other than the viewer; each opens that member's profile, where Block, Report and Hide
  live. The 1:1 header opens the other person only when exactly one other active seat is there, so a pending
  partner invite never makes it open the viewer's own partner. A block there removes the person's Grid and
  Favorites tiles at once, through the same path a profile-sheet block takes.
- MC-3 (M3): in a group, the first incoming bubble of each run from one sender carries a small name label
  (view-once tiles too); a day divider, a system notice or the viewer's own message ends a run. A 1:1 never
  labels.
- No notification sent to blocked user.
- MC-4 (M11, 2026-12-14): the blocked side gets no delta, so the chat closes on its next canonical fetch: a
  refresh of the open chat (a delta, the open-chat poll, resume or reconnect) or a send answered
  `CONVERSATION_NOT_FOUND` closes it and drops its inbox row, and so does opening a stale row of such a chat. A send answered `MESSAGING_NOT_ALLOWED` (a
  block, but also a first Grid message the recipient no longer accepts) refetches and closes only if the
  chat is gone; otherwise the refusal stays on the chat. The same holds after an unmatch or a leave.
- MC-4 (M20): an unmatch, leave or block from the chat, and a chat the server no longer serves, drop the
  inbox row locally, so a row from an older inbox page (which a refresh keeps) never lingers. Each action names
  the chat it ended, read before its request: the row of that chat leaves even if the person has closed it or
  opened another chat meanwhile, and only that chat closes if it is still open (a slow leave never closes the
  chat opened since). A block from a profile sheet (Grid, Swipe, Activity, a chat header) ends every chat with
  that person for the viewer, groups included, so each row with them leaves (the "Also block" partner's too) and an
  open chat with them closes at once (`ProfileDetailStateHolder.blockedUsers`; a hide or report ends no chat).

Reporting:

- Separate from blocking.
- Available from profile, thread, message, media, and album contexts.
- Can be used with or without blocking.

## Monetization

Free:

- Grid messaging.
- Swipe match chat.
- Partner invite.
- Basic media, including view-once photos.
- Basic deletion.
- Block/report.

Social/Select:

- Read receipts.

Select:

- Typing status.

Do not paywall:

- Partner invite.
- Leaving a chat.
- Blocking/reporting.
- Revoking album access.

## Implementation Notes

Current implementation note:

- A counterpart whose account was deleted reads "Deleted member", and any other non-active account reads "Unavailable member" (labelled by the server in place of the display name).
- The inbox is cursor-paged (`nextCursor`; a bad cursor is `400 INVALID_CONVERSATION_CURSOR`).
- Deleting a message and leaving a chat both ask for confirmation first.
- Linked-partner chat invites emit `partner_chat_invite` Activity rows for the invited partner after the messaging repository creates the invite.
- Partner invite consent is tracked in `partner_chat_invites`: the linked partner can accept first, but remains an invited participant until the existing third party also approves.
- If the existing third party declines, or the invited partner declines, the invited partner is removed from the thread context and a 24-hour cooldown blocks re-inviting that same partner to that same thread.
- Messages inbox rows and the conversation sheet surface the correct state: Accept/Decline, waiting for chat approval, waiting for partner response, or pending.
- Own-message deletion uses the existing retained message row: `deleted_at` is set, the original body is not returned to normal clients, and every participant sees a neutral deleted-message placeholder.
- Message/conversation realtime now uses authenticated `/v1/messages/stream` WebSocket deltas for `message_created`, `message_deleted`, `message_read`, `conversation_updated`, `typing_started`, and `typing_stopped`.
- Message create/delete/read/conversation-update deltas are convenience signals; clients refetch canonical thread/list state over HTTP.
- Typing deltas are lightweight UI hints only: `POST /v1/messages/threads/{threadId}/typing` is Select-only, emits only to active Select recipients, includes actor display metadata, and expires client-side after a short TTL.
- Read receipt visibility is server-masked. Free viewers never see `read`; paid senders see `read` only when every active recipient participant is Social/Select eligible.
- Connected Android Messages QA covers login -> Messages -> open thread -> send -> delete placeholder -> third-party partner approval -> invited-partner acceptance with structural screenshot/golden checks.
- View-once photos (MC-VO, 2026-12-14): `POST /v1/messages/{messageId}/view-once/open` returns the photo's bytes once per recipient (30-second recovery re-serve, then 410), never a URL; see "View-Once Photos".
- Per-recipient media reveal (2026-06-13): a chat photo is uploaded as a one-off image asset (`intended_album_kind='message'`, never an album asset — sending a photo is not album access) via `POST /v1/messages/media/uploads`, then sent with `POST /v1/messages/threads/{threadId}/media` (`messages.media_asset_id`, V76; moderation runs before send, SEVERE refuses). The sender always sees their own photo; each recipient sees a locked "tap to reveal" placeholder until `POST /v1/messages/{messageId}/reveal` records their row in the per-recipient `message_media_reveals` ledger — only then does the listing populate the (signed/local) `mediaUrl`. A view-once photo is refused there (`VIEW_ONCE_NOT_AVAILABLE`) and never gets a `mediaUrl`: it opens through `POST /v1/messages/{messageId}/view-once/open` only. Image-only, one photo per message. Messaging stays decoupled from the media stack behind a `MessageMediaGateway` seam implemented in the media module.

### Push and realtime robustness (MC-5, 2026-12-17)

- **Push collapse (M21).** A `message` push's APNs `apns-collapse-id` is `message:<conversationId>`, so pushes from two chats no longer replace each other on iOS, and one chat keeps one entry. On Android a `message` push is non-collapsible: FCM keeps at most four collapse keys per device, so a key per chat would crowd out the other kinds (`FirebaseMessageConfigTest.messageCollapseIdIsPerConversation`). Every other kind keeps its kind key on both platforms.
- **Android tray (M22).** `PynapliFirebaseMessagingService` posts a message under the tag `message:<conversationId>` with one fixed id (`PushNotificationRules.trayTagFor`), so two chats show two entries and a chat's newer push replaces its older one. Each chat keeps its own PendingIntent request code. When a chat is read or ends on this device, `PynapliCommonGraph` clears its entry, and the missed-notifications entry below, through the `MessageNotificationTray` platform seam (`AndroidMessageNotificationTray`; web, desktop and iOS take the no-op; clearing iOS by its collapse id is a shell follow-up). A read on another device does not clear this device's tray.
- **Busy chat (M23).** A delta that arrives while the open chat is opening, sending or loading older messages queues one trailing refetch, run when that ends. The read-mark flags OR together, so a queued `message_read` alone still posts no read mark (M1). An open by id queues for its own chat before the detail is there.
- **Socket buffer (M24).** Each socket filters deltas to its viewer before its 64-delta buffer (`forRecipient`), so other people's traffic never pushes out a slow socket's own deltas. It applies to the message, Activity and Psync streams.
- **Typing expiry (M25).** The indicator lasts its TTL (6 s) from when the delta arrives, on the device's own clock. The server's `expiresAt` is ignored, so a skewed device clock no longer hides the indicator or keeps it up.
- **Long absence (M26).** When the refetched newest page shares no message with the thread on screen and has older pages behind it, it replaces the thread and its cursor. Scrolling up loads the messages in between.
- **Stale results (M27).** An open's answer that lands after a newer open (or a close) is dropped and marks nothing read (the MC-VO open generation). A refetch whose chat closed or changed while it ran marks nothing read either.
- **Banner tap (M28).** The in-app message banner carries its `conversationId`, and a tap opens that chat, not just the inbox.
- **Polls (P6).** While the app is visible and the message socket is down, the inbox polls every 15 s and the open chat every 7.5 s. While the socket is up they slow to a safety net, not off: the inbox every 60 s (`INBOX_SAFETY_NET_INTERVAL_MS`) and the open chat every 30 s (`OPEN_CONVERSATION_SAFETY_NET_INTERVAL_MS`). The net repairs a delta the server dropped (a full socket buffer, a lost relay publish), changes the server sends no delta for (a block or unmatch by the other side, so M11 still closes the chat; a block from another of the viewer's devices; a released held message), and a half-open socket that still looks up. Hidden, nothing polls. The open-chat tick is `refreshOpenConversation`, so it keeps M9 (no fetch or read mark while hidden) and marks read only after a real fetch; a repeat mark publishes no `message_read` (M1). Resume and reconnect refetches stay. The mobile shells stop the stream in the background, so a restarted stream refetches the inbox and open chat quietly on its own first socket. That covers a quick return inside the resume throttle. Only the current stream run moves the socket flag, so an old run torn down by a restart never marks the new socket down, or up (`MessagesRealtimeCoordinatorTest`, `AppPollingTest`).
- **Push expiry and dropped pushes.** An Android `message` push has an FCM TTL of 4 hours (`PushDeliveryConfig.MESSAGE_ANDROID_TTL_MILLIS`), so stale ones expire before they pile up. FCM stores at most 100 non-collapsible messages for an offline device and drops them all past that; it also deletes everything held for a device offline about a month. When it does, `PynapliFirebaseMessagingService.onDeletedMessages` draws one kind-neutral entry, "New notifications" / "Tap to open" (the discreet alias's label and "New update" under the alias), because the lost pushes may be likes, Tonight or safety and message notifications may be off. It is posted under the fixed tag `missed` (a second drop replaces it), opens the Messages tab (message pushes are the only non-collapsible kind), and reading any chat clears it. It is gated like every push (notification permission, the SEC-7 registration snapshot) and skipped while the app is in front past the resume grace, since the app refetches every surface itself. The data, tag and copy are `PushNotificationRules.missedNotificationsData` (`PushNotificationRulesTest.droppedPushesDrawOneKindNeutralMissedNotificationsEntry`); the service override itself has no unit test (androidApp has no test source set).
- **Sign-out clears the tray.** `PushRegistrationCoordinator.forgetRegistration` (sign-out, an invalidated session) clears the registration store and then `MessageNotificationTray.clearAccountNotifications()`: Android cancels every notification the app posted (`NotificationManager.cancelAll`: messages, likes, Tonight, partner link, safety, the missed entry), so the next account or whoever holds the phone never sees the last account's entries (`PushRegistrationCoordinatorTest.signingOutClearsEveryAccountNotification`). The store clears first, so the SEC-7 gate stops new draws before the sweep; a push already being drawn at that moment can still land after it. Reading a chat keeps the message-only `clear(conversationId)`. iOS has no tray clearing yet (no-op).
- **QA.** `scripts/android-messages-qa.ps1` checks the banner tap (Kai sends while the viewer is on the Grid). The tray needs a real FCM push, which the local dev server does not send, so it is a manual step with FCM configured: send from two chats with the app in the background, and check there are two tray entries. Open one chat, and check only its entry clears. Tap the other, and check that chat opens.

### Messages UX polish (MC-6, 2026-12-17)

- **Sending (M31).** Send moves the draft into the thread at once as a dimmed "Sending…" bubble
  (`ConversationUiState.pendingMessages`) and clears the composer; the server's message replaces the bubble by
  id. Sends go out one at a time per chat in the order typed (one mutex per conversation in
  `ConversationMessageActions`, dropped when idle), so two quick lines never swap and a send hung in one chat never
  holds up another. Pending sends are kept per conversation and outlive one open: one still waiting when the chat
  closes or another opens is still sent, never shows in the other chat, and its outcome lands on its own chat, so
  reopening it shows "Sending…" or "Not sent" again. A refused or unanswered send stays as "Not sent" with Retry
  (the same idempotency key, so a send whose answer was lost never posts twice) and Delete (local only). The server
  echoes `MessageDto.clientIdempotencyKey` on the viewer's own messages only (never on anyone else's); a refetch,
  delta refetch, open or send answer carrying a pending bubble's key retires it, so a lost answer resolves to the
  delivered message instead of a duplicate "Not sent". A chat that ended (unmatch, leave, block, gone) drops its
  pending sends. Each picked photo carries its own key (`SendMediaMessageRequestDto.clientIdempotencyKey`, already
  honoured by the server). The client never retries by itself.
- **Sign-out.** Sign-out (or a session that died) closes the open chat and drops every pending bubble; a send still
  queued is never made under the next account's session, and an answer landing afterwards is ignored. The inbox
  empties at once (`MessagesStateHolder.clearForSignOut`, a fetch for the old account is dropped), so the web tab
  title, the PWA badge and the nav badge never carry the last account's unread count.
- **Composer (M15).** The field stays enabled while a send is in flight, so focus and the phone keyboard stay for
  the next line; the send button never spins or locks.
- **Message menu (M30).** Delete (own) and Report (theirs) moved from an icon under every bubble to a menu opened by
  a long press, a secondary click, or the accessibility long-click action. A locked or view-once photo tile opens
  the same menu on a long press, so a photo can be reported without revealing it. "Reported" still shows under a
  reported message. Each bubble with a menu is one focusable, merged node (TalkBack and VoiceOver read it as one
  item with a "Message options" action, also a custom action); Tab reaches it on web and desktop with a focus ring,
  and Enter, the context-menu key or Shift+F10 opens the menu (on key-up, so the same stroke never picks an item).
  Tablets and computers also show a small "⋮" beside the bubble on hover or focus (pointer only: not focusable and
  hidden from screen readers, its space kept so the bubble never moves).
- **Scroll (M30).** A new message scrolls the thread to the bottom only when it is the viewer's own (sent or
  pending), on the first load, or when the viewer was already at the bottom (read from layouts with an unchanged item
  count, so any scroll input counts); reading history is never yanked. A layout whose viewport changed height (the
  keyboard opening, a resized browser window) never turns following off: a list that was at the bottom is pinned
  back there, so a reply that lands while the viewer types still scrolls into view.
- **Times (M12).** Bubble times ("HH:mm") and day dividers ("Today", "Yesterday", "MAY 21", "DEC 30, 2025" for
  another year) are in the device's own time zone, not UTC. An open chat relabels its dividers at the next local
  midnight (re-checked at least hourly), so last night's messages stop reading "Today".
- **Header and chrome (P3, P4, M29).** The inbox header shows no running count. The thread lost its origin strip
  ("FROM GRID", "Updated …"), and a 1:1 shows "Online" only when the other person is online: no "Active recently"
  fallback (groups already worked that way).
- **Inbox (M16, M17).** Pull-to-refresh on every inbox state (the header Refresh icon stays on wide windows
  only). A failed refresh, or a failed invite accept, with chats already listed shows a dismissable error banner
  over the list. An empty inbox offers "Browse the Grid". The chat open in the two-pane layout is the selected row.
  Rows show the other person's photo, and a group a group icon; the new-matches rail shows photos too.
- **Photo previews (M13).** "Photo" / "View-once photo" in the inbox preview (already done in MC-VO).
- **Web unread.** The tab title reads "(n) Pynapli" ("(99+) Pynapli" past 99; plain "Pynapli" at zero or signed out)
  and an installed PWA shows the count as its icon badge where the Badging API exists (`unreadTabTitle`,
  `unreadBadgeCount`; web shell only). Unread message counts are fine to show; a people count never is. Web Push is
  post-v1.

### Messages perf (MC-8, 2026-12-17)

- **Inbox (M18).** A page of the inbox costs a fixed number of SQL statements whatever its size (at most 12 for
  the rows, plus the cursor's id list and the viewer's token): `loadConversations` reads each fact (members,
  invites, last message by LATERAL, unread by GROUP BY, sort time, match rail, matched person, Psync trio, alive,
  unmatch and rail) once for the page's ids. The thread header and the read mark go through the same function with
  one id. The viewer's hide rules are read once per page (`MessagingDtoMapper.toDtos`). On the client, a delta only
  marks the inbox stale: one refetch runs 500 ms after the first delta of a burst (one more if a delta lands during
  it); load, pull to refresh, resume and reconnect still refetch at once. That refetch and the open chat's refresh
  (with its read mark) share a lock, so the inbox fetch never starts while the open chat's read is in flight and the
  row never flashes unread (M10 kept). Tests: `MessagingPerfIntegrationTest.inboxPageQueryCountBounded`,
  `MessagingServiceTest.inboxPageReadsTheViewersHideRulesOnce`, `MessagesRealtimeCoordinatorTest.burstDeltasCoalesceToOneFetch`,
  `.aDeltaDuringAnInFlightFetchEarnsExactlyOneMore`, `.anInboxFetchNeverStartsWhileTheOpenThreadsReadIsInFlight`.
- **Page index (P7, V197).** One non-partial `idx_messages_conversation_page (conversation_id, created_at DESC,
  id DESC)` serves the thread page (tombstones included), the inbox's last message and the Grid's "Haven't chatted"
  lookup; V5's and V7's overlapping indexes are dropped, V6's unread index stays. The page cursor is a row
  comparison, `(created_at, id) < (?, ?)`. Test: `MessagingPerfIntegrationTest.threadPageQueryWalksTheConversationPageIndex`
  (no Seq Scan on messages, no Sort).
- **Reloads.** Send, typing, reveal, view-once open and delete load the members only
  (`getConversationParticipants`: the same seat, Psync-alive and invited-viewer rules, no message page) for the guard
  and the sender's DTO. The send, delete and view-once fan-out (deltas and pushes) re-read the members the same way
  after the write commits, so a member who left, or a Psync group that ended, in between hears nothing; a
  conversation that no longer loads publishes nothing. Recipients are unchanged
  (`MessagingPerfIntegrationTest.fanOutAndTypingRecipientsLeaveOutLeftAndInvitedMembers`,
  `.fanOutRereadsMembersAfterTheWrite`, `GroupFanOutIntegrationTest`).

## Implementation Checklist

- [x] Open grid messaging respects recipient settings (everyone, verified members only, matches only, no one; 2026-11-18).
- [x] Swipe messaging requires mutual match.
- [x] Only `grid` and `swipe` open from a client; the retired `intro_note` origin is refused and unknown origins render as plain rows (MC-7 P1; `MessagingServiceTest.createDirectConversationRefusesRetiredAndServerOnlyOrigins`, `ConversationOriginDtosTest`, `MessagesScreenInteractionTest.retiredOrUnknownOriginRowsRenderWithoutAChip`).
- [x] Partner invite requires linked partner and third-party consent.
- [x] Partner invite appears in invited partner Activity.
- [x] Bring your partner: a matched conversation offers each person their own linked partner and names another participant's visible partner, server-decided, through the existing invite only (`ConversationDto.partnerOffers`; `BringPartnerOfferIntegrationTest`, `ConversationPartnerOfferTest`).
- [x] Album access is separate from chat membership.
- [x] Media reveal is per-recipient.
- [x] Own-message deletion returns a visible placeholder.
- [x] Social/Select read receipts are server-masked by entitlement and participant reciprocity.
- [x] Read marks never loop: a mark that moves nothing publishes nothing, and `message_read` never triggers a read mark (MC-4; `ReadMarkLoopIntegrationTest`, `ConversationStateHolderTest.messageReadDeltaDoesNotPostRead`).
- [x] A hidden app never marks the open chat read; the open chat never banners (MC-4 M9, M10).
- [x] A chat that ended under the viewer (block, unmatch, leave) closes and leaves the inbox (MC-4 M11, M20).
- [x] An existing chat reopens from the profile whatever the target's first-message setting (MC-4 M19, Grid opens only: a swipe open still needs a match; `FirstGridMessagePolicyIntegrationTest`).
- [x] Select typing indicators use recipient-scoped realtime hints.
- [x] Push and realtime robustness (MC-5, 2026-12-17; see "Push and realtime robustness (MC-5)"): per-chat push collapse and tray entries cleared on open (M21, M22), a busy chat's trailing refetch (M23), recipient filter before the socket buffer (M24), device-clock typing expiry (M25), a long absence's gap replaced (M26), stale opens/refetches never mark read (M27), the message banner opens its chat (M28), a slow safety-net poll while the socket is up and the fast one while it is down (P6), a 4-hour Android message TTL with one kind-neutral "New notifications" entry when FCM drops pushes, sign-out clears every notification the app posted.
- [x] Messages UX polish (MC-6, 2026-12-17; see "Messages UX polish (MC-6)"): optimistic sends with "Not sent" + Retry under the same key and a key per photo (M31), the composer keeps focus (M15), a long-press/right-click message menu and bottom-only auto-scroll (M30), local-clock times and day dividers (M12), no running count, origin strip or "Active recently" (P3, P4, M29), pull-to-refresh, an error banner, "Browse the Grid", the selected two-pane row and photo avatars (M16, M17), web tab-title unread and PWA badge.
- [x] Messages perf (MC-8, 2026-12-17; see "Messages perf (MC-8)"): the inbox in a fixed number of queries and one refetch per delta burst (M18), one non-partial page index (P7, V197), the send/typing/reveal reloads folded.
- [x] Block archives/disables thread.
- [x] Report is separate from block.
- [x] View-once photos: server-spent, no URL, FLAG_SECURE (MC-VO; `ViewOncePhotoIntegrationTest`).
- [x] Server owns message permissions.
- [x] Message/conversation realtime refetches canonical HTTP state.
- [x] A new match appears in both people's Messages straight away. (Swipe and Psync matches get-or-create the swipe-origin direct conversation (`MatchConversationOpener`, implemented by `MessagingService`) and push a `conversation_updated` delta to both, so the match shows in the new-matches rail without anyone tapping Message first. A conversation that already exists is reused; a blocked pair gets none. P-8: a Psync together match opens ONE `psync` group of the couple and the target instead, falling back to the 1:1s when a gate fails.)
- [x] P-8 Psync couple group: V164 tables, creation in match delivery (resolution, like-back, R2), listing and one rail item per person, group-aware Unmatch (`UnmatchRequestDto.conversationId`), partner offers without the old dedupe, group id on the match response, moment, recap and Activity, client open-by-id. Tests: `PsyncGroupChatP8IntegrationTest`, `BringPartnerOfferIntegrationTest`, `PsyncSessionServiceIntegrationTest`, `ConversationStateHolderTest`.
- [x] The server decides the new-matches rail (`ConversationDto.newMatch`, per viewer): a fresh match shows for both people until the first message, and a match that reuses an existing Grid conversation shows for each person until they open it; any visible message clears it for both, durably, so a message purge never brings it back (V115 `match_inbox_acknowledgements`; `MatchInboxRailIntegrationTest`, `NewMatchesRailTest`). Before this, the non-creator never saw an empty match conversation, and a match with an existing Grid thread never reached the rail.

## Do Not Implement

- Do not silently add linked partners.
- Do not auto-share albums with partners.
- Do not let Swipe bypass match gating.
- Do not paywall safety controls.
- Do not make deleted messages misleading for safety/moderation.
