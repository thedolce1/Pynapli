# Pynapli Profile And Settings Spec

Last updated: 2026-05-12

## Purpose

This document defines the profile icon/header menu, account management, profile editing, privacy controls, and app settings.

Pynapli should follow the Grindr-style pattern:

- Bottom navigation is for doing.
- Profile avatar is for managing.

Core rule:

> The avatar menu is the user's control center. Do not turn it into another discovery surface.

## Product Role

The profile icon/header menu should provide access to:

- Profile editing
- Partner linking
- Private albums
- Subscription and Store
- Privacy and visibility
- Grid settings
- Swipe/discovery settings
- Activity settings
- Message settings
- Notifications
- Verification
- Safety center
- Blocked/hidden users
- Discreet app icon
- Data/export/delete account
- Logout

It should not compete with Grid, Swipe, Activity, Messages, or Store as a primary engagement surface.

## Header Avatar Behavior

The avatar appears in the compact top header across primary app surfaces.

Header pattern:

- Left: user avatar
- Center: current context pill
- Right: context action

Avatar tap opens the profile/settings hub.

Avatar long press can optionally open quick privacy actions later:

- Go incognito
- Hide distance
- Pause discovery
- Open discreet mode

Do not put too many quick actions on long press in MVP.

## Profile / Settings Hub

The hub should be a clean management screen, not a feed.

Recommended top section:

- User avatar/photo
- Display name
- Verification badge
- Subscription badge
- Linked partner preview, if visible
- Edit profile button

Recommended sections:

- Profile
- Partner
- Albums
- Subscription
- Privacy
- Discovery
- Messages
- Activity
- Notifications
- Safety
- App settings
- Account

Keep section labels plain.

## Profile Section

Profile management includes:

- Edit public profile
- Manage public photos
- Bio (up to `ProfileTaxonomies.BIO_MAX_LENGTH` = 255 characters, lowered from 500; the editor shows
  "N of 255". A bio stored before the change is kept and shown in full, and re-sending it unchanged never
  blocks saving other fields, on client or server; once edited it must fit)
- Display name
- Age display controls, where legally/product-wise appropriate
- Gender/orientation fields
- Relationship context
- Discovery style
- Interested in
- Lifestyle tags
- Logistics tags
- Social links, if supported later
- Preview profile

Canonical gender/orientation taxonomies (founder decision 2026-06-10: Grindr's
structured-chips-plus-self-describe pattern, with option lists tuned for the
swingers lifestyle community; accounts stay individual — couple dynamics come
from partner linking and discovery style, never a "couple" gender):

- Gender (required, founder decision 2026-12-03, S2-4c): Man, Woman, Trans Man,
  Trans Woman, Non-Binary. No self-describe and no "unset": every member has one
  of the five, because filters, Swipe "Looking for" / "Who can like me" and
  Playing Tonight all read member kinds from it, and a member with no kind could
  only be matched by "anyone". New members pick it on the sign-up "Your profile"
  step (Done stays off until one is picked); an existing member without one (or
  with a legacy self-described gender, cleared by V150) gets a full-screen,
  non-dismissable "Pick your gender" screen before the main app on Android, iOS,
  web and desktop. The server refuses any other key (`INVALID_GENDER`) and refuses
  clearing a gender once set; `profiles.gender_detail` is no longer read or written
  (the column stays).
- Orientation: Straight, Heteroflexible, Bicurious, Bisexual, Pansexual, Gay,
  Lesbian, Queer, + free-text self-describe (unchanged).

Orientation stores the structured key for filtering; self-describe stores the
custom label (`orientation_detail`) alongside a `self_describe` key and is
excluded from structured filters.

Gender change lock (founder decision 2026-12-03, Bumble-style but stricter):

- Setting a gender from none (sign-up step or the Pick-your-gender screen) is free.
- After that the member gets exactly one change in the app, from the profile
  editor. The editor shows "You can change this once. After that, contact support."
  and a save that changes it asks first: "Change your gender to X? You can't change
  it again in the app."
- Once used, gender is read-only in the editor with "Contact support to change your
  gender." and a Contact support link. The server refuses any further member change
  with `GENDER_CHANGE_LOCKED` (409); re-saving the same gender is not a change.
- Why: gender drives who sees whom (filters, member kinds, "Who can like me"), so a
  member cycling it could probe other people's preferences or dodge their filters.
  One change covers a genuine correction or transition; anything after that goes
  through support (`POST /v1/admin/users/{userId}/gender`, senior admin + MFA +
  reason, audited).
- Every set or change is a row in `profile_gender_changes` (V151: from, to, source
  `onboarding` / `gate` / `editor` / `support`, plus `restored` since V153, the admin id for support). One
  `editor` or `restored` row means locked; a support change does not give the member a new one.
  The history goes with the account on deletion and is shown in the admin user
  lookup (a moderation signal: TRUST_AND_SAFETY_SPEC).
- The own profile (`GET /v1/me`) carries `genderChangeAvailable`; public profiles
  never do. The rule is enforced atomically (the profile row is locked for the
  write), so two concurrent changes cannot both use the one change.
- A real change (the editor change or a support change; never a first set)
  withdraws what was banked under the old gender, in the same transaction: the
  member's unanswered likes and Pineapple Likes are retired (they leave the
  other person's Likes You; Pineapple Likes are not refunded), their live Psync
  session is cancelled exactly as account deletion cancels it (a cancelled session
  never resolves, so likes swiped in it are never delivered; a Pineapple Like spent
  in it is refunded by the usual sweep because it was never delivered; the linked
  partner's shared session ends too), and their live or scheduled Playing Tonight
  session ends, deleting only the check-in on a session ending now (anyone's
  check-in on any other session is untouched). Likes that already became matches
  stay.
- Deleting and re-registering does not reset the lock (founder decision
  2026-12-03): on deletion the server keeps, for 12 months, a keyed one-way code
  of the account's email address, of the address's canonical form, and of its
  Google / Apple sign-in, each with its gender (`gender_lock_fingerprints`, no
  user id). The canonical form (V155 `users.email_canonical_hash`, set at sign-up)
  strips a `+tag` on every domain and, for gmail.com / googlemail.com, the dots in
  the local part (googlemail.com reads as gmail.com), so `alex.smith+2@googlemail.com`
  matches a deleted `alexsmith@gmail.com`; dots on other domains are kept. A new
  account (or a first Google / Apple link to an account with no gender yet) that
  matches starts with that gender, recorded as `restored`, which uses the one
  in-app change.
- The restore is silent (privacy: an address can be recycled or shared). The
  sign-up "Your profile" step shows the gender picked and read-only with the
  standard locked copy, "Contact support to change your gender.", and never asks
  again; nothing in the app, the API or the data export says the gender came
  from another account (the export labels a `restored` row "Set by Pynapli").
  Only support and account deletion may ever clear or rewrite a stored gender
  outside these rules (a stored value outside the five reads as none).
- Fingerprint rows are not linkable to the deleted account: `created_at` is the
  start of the deletion's UTC month and `expires_at` that plus 12 months (never
  the instant, which would equal `users.deleted_at`, nor the day, which could
  single out a quiet day's one deletion); the row id is random; and the rows are
  written in their own transaction before the deletion's, so they share no
  transaction id (`xmin`) with the anonymised account.
- Accepted residuals (S2-4c review): a brand-new address or a new Google / Apple
  account starts fresh (photo verification and reports are the backstop); a like
  sent concurrently with one's own gender change may survive it (the retirement is
  set-based, without the per-pair lock); rotating K2 (the contact block target key)
  silently invalidates every fingerprint, so the lock resets for everyone deleted
  before the rotation; and a fresh account that later links a previously deleted
  Google / Apple subject is not reconciled when it already has a gender (a link
  restores only into an account with none).

Rules:

- Profile fields should use structured data for filters.
- Do not rely on bio text for filtering.
- Lifestyle tags should be optional.
- High-sensitivity lifestyle terms should be age-gated.
- Users should be able to preview how others see them.

## Partner Section

Partner management includes:

- Link partner
- View linked partner
- Partner visibility
- Invite partner
- Unlink partner
- Partner chat invite settings
- Linked-partner subscription benefit status

### Partner Link Rules

- Both users must consent to link.
- Either user can unlink.
- Link does not merge accounts.
- Link does not grant chat/media access.
- Link does not automatically mean looking together.
- Link visibility is user-controlled.

### Partner Visibility Options

- Show partner publicly
- Show partner to matches only
- Show partner to verified users only
- Hide partner

"Verified users" means viewers whose selfie photo verification was approved (`profiles.verified_at`);
revoking a viewer's verification closes it again. The couple verified badge follows the same
visibility: a hidden partner is never revealed through it.

**Verify as a couple (RT-5 D1, 2026-12-08).** While linked, the Profile Hub "Partner" section shows a
"Verify as a couple" row on both partners' hubs. It opens the photo verification sheet in couple mode:
"Take one selfie together, both faces in the pose." Either partner can do it; the row shows the shared
status (one selfie, both of you / under review / verified couple / not accepted). The couple badge comes
only from this joint selfie (TRUST_AND_SAFETY_SPEC "Couple verification"); it is cleared on unlink and
relink, and when either partner's main photo changes. The row is hidden where the shell has no selfie
picker.

### Partner Chat Invite Settings

- Allow partner invites from my chats
- Ask every time
- Never allow partner invites

Do not allow silent partner adds.

## Albums Section

Album management includes:

- Public photos
- Private album
- Upload media
- Reorder media
- Request/grant history
- Active grants
- Timed grants
- Revoked grants

### Private Album Rules

- Private album belongs to one individual user.
- Linked partner access is not automatic.
- Access can be granted per user or chat.
- Access can be revoked anytime.
- Timed access should show expiration.
- Signed URLs should be short-lived.
- Public photos require moderation.

Album settings:

- Who can request access
  - Everyone
  - Chats only
  - Matches only
  - Verified only
  - No one
- Default grant duration
- (No view-once setting: view-once is chosen per photo in the chat composer, MC-VO.)

## Subscription Section

Subscription management includes:

- Current tier
- Benefits
- Renewal/expiration
- Restore purchases
- Manage subscription
- Linked partner benefit
- Boost inventory
- Pineapple Like/Super Like inventory
- Intro Note inventory

### Linked Partner Subscription Benefit

Show:

- Beneficiary linked partner
- Whether benefit is active
- What tier is shared
- When benefit ends
- Cooldown/eligibility warnings

Rules:

- Server-authoritative.
- One active linked partner beneficiary at a time.
- Benefit ends when link ends.
- Cooldowns prevent abuse.

## Privacy Section

Privacy settings include:

- Show me in Grid
- Show me in Swipe
- Show me in Explore/Travel searches
- Show distance
- Hide exact distance
- Incognito
- Show me in Viewed lists
- Show linked partner
- Profile visibility
- App lock / PIN
- Discreet app icon

### Met in person badge

"Show my Met in person badge" (`DiscoverySettingsDto.showMetInPersonBadge`, stored in
`discovery_settings.show_met_in_person_badge`) is off by default. With it on, the profile sheet shows the
server-computed "Met in person" badge (and "Met in person as a couple" when both partners have it on),
with the helper "Confirmed by several members who've met them. Not checked by Pynapli." Turning it off
hides the badge at once; nothing else changes. It sits in Privacy with one line explaining it. Rules:
[TRUST_AND_SAFETY_SPEC.md](TRUST_AND_SAFETY_SPEC.md) "Met in person".

### Visibility Controls

Recommended controls:

- Visible in Grid
- Visible in Swipe
- Visible in Events
- Visible while traveling
- Pause discovery

Pause discovery should:

- Stop showing user to new people.
- Preserve existing matches/chats.
- Preserve account.

### Hide From People You Know

Built 2026-11-20. Privacy has a "People you know" section with **Hide from people you know**, which
opens a sheet (`HideFromPeopleYouKnowSheet`, `ContactBlocksStateHolder`): an email field and **Add**
(typing is the only way in; the OS contacts picker is a follow-up, it needs platform code per shell),
the count ("N addresses added"), **Remove an address** (type it again) and **Remove all** (with a
confirmation saying A shows up again from now on and what A did before stays hidden). The client only
calls the API and shows the count; confirmations are the same for every address. Sheet copy
(revised 2026-11-23 with the narrower exemption):

> Add email addresses of people who should never come across you here. If one of them has an account
> with a confirmed email, or joins later, you won't show up for them in Grid, Swipe, Playing Tonight,
> Psync or Activity, and your likes, views and messages won't reach them. We will never tell you
> whether an address belongs to a member, and nothing you see changes.
>
> This can't undo what someone has already seen. It also does not hide you from someone who has already
> liked, messaged, matched or otherwise reached out to you (block them from their profile), or from
> someone using a different email or a second account.
>
> It does not hide your partner (they can add the address too). It does not hide them from you, and it
> doesn't affect reports or blocks.
>
> We store a scrambled code, not the address, so we can't show you the list. To remove one, type it
> again, or remove them all.

Rules, storage, surfaces and residuals: [TRUST_AND_SAFETY_SPEC "Contact Blocks"](TRUST_AND_SAFETY_SPEC.md#contact-blocks-hide-from-people-you-know).
It only binds members whose address is verified; members who joined before verified sign-up are not
covered yet (no verify-on-sign-in step).

### Viewed List Tradeoff

If user disables "Show me in Viewed lists":

- They stop appearing in other users' Viewed lists.
- Their own Viewed list is disabled.
- Existing product-visible Viewed history is deleted.

## Discovery Section

Discovery settings are cross-mode preferences.

Include:

- Current location
- Travel mode location
- Age range
- Distance
- Interested in
- Discovery style
- Dealbreakers
- Saved filters

Grid-specific settings should link to Grid filters.

Swipe-specific settings should link to Swipe filters.

Do not duplicate every filter inside settings. Settings are defaults; filters are working controls.

## Grid Settings

Grid settings include:

- Default radius
- Default filters
- Show distance
- Online status visibility
- Grid message permissions
- Hide users
- Unhide users
- Recently hidden profiles

Rules:

- Grid filters remain on Grid.
- Settings define defaults and privacy.
- Hidden profiles are not the same as blocked users.

## Swipe Settings

Swipe settings include:

- Discovery on/off
- Age range
- Distance
- Dealbreakers
- Who to see
- Solo/together/social preference
- Verified preference
- Travel mode
- Rewind availability
- Intro Note receiving rules

Rules:

- Swipe messaging remains match-gated.
- Intro Notes are exceptions and can be disabled/restricted.

## Activity Settings

Activity settings include:

- Show me in Viewed lists
- Allow flirts
- Allow repeat-view signals
- Allow Likes You reveal
- Activity notification detail
- Viewed list visibility tradeoff explanation

Flirt controls:

- Everyone
- Verified only
- People matching my intent
- No one

## Message Settings

Message settings include:

- Grid message permissions
- Allow media messages
- Allow voice messages
- Read receipts, if premium
- Typing status, if premium
- Saved phrases, if supported
- Message request filtering
- Partner invite settings

Grid message permissions (who may send me a first message from the Grid; `grid_message_policy`):

- Everyone (`everyone`)
- Verified members only (`verified_only`): the sender must be photo-verified (`profiles.verified_at`,
  the same verification behind the verified badge and the "Verified only" filters)
- Matches only (`matches_only`)
- No one (`no_one`, shown as "No first messages")

The server validates the value and enforces it when a Grid conversation is opened; a refused sender
gets `MESSAGING_NOT_ALLOWED`, whichever option refused them. The setting gates opening only: a thread
that already exists keeps working. Swipe and Psync match chats remain match-gated regardless of this
setting.

## Notification Settings

Notification categories:

- Messages
- Matches
- Activity
- Flirts
- Album requests
- Partner invites
- Safety/account

Detail levels:

- Private: generic only
- Standard: names for messages/matches
- Detailed: names and activity types

Default should be privacy-conscious.

Avoid explicit lifestyle terms in push notifications by default.

## Verification Section

Verification includes:

- Age verification
- Photo verification
- ID + photo verification, if supported
- Linked partner verification state
- Verification badge explanation

Rules:

- Verification improves trust but does not guarantee safety.
- Verification status should be clear but not overpromised.
- Verification can gate sensitive features where required.

Current MVP slice:

- The Safety section in Profile Hub includes an Age verification row.
- The dialog explains the gate, blocks start until profile DOB exists, sends explicit adult confirmation, and shows pending/verified/rejected status.
- Admin/provider completion is server-side; mobile never receives raw provider data.
- The Profile section has a **Photo verification** row ("Get verified" / "Under review" / "Verified" /
  "Not accepted, try again"). Its sheet loads the server status, asks for a pose only when the person
  taps "Get my pose", then "Take or choose selfie" opens the platform photo picker (Android system
  picker, browser and desktop file pickers; no camera library). The selfie is uploaded as-is (no crop,
  so the pose stays in frame) and submitted once; a failed submit refetches the status instead of
  retrying. Rejections show the reviewer's reason and when a retry is allowed. iOS hides the selfie
  action until its picker is wired.

## Safety Center

Safety center includes:

- Community guidelines
- Consent and boundaries
- Block/report explanation
- Scam awareness
- Meeting safety
- Location privacy explanation
- Private album safety
- Partner linking safety
- Contact support

Safety center should be accessible from profile/settings and relevant flows.

## Blocked And Hidden Users

Separate:

- Blocked users
- Hidden profiles

Blocked:

- Removes mutual visibility where possible.
- Prevents contact.
- Removes or restricts Activity visibility.
- Applies across grid/swipe/activity/messages.

Hidden:

- Removes profile from user's grid/deck.
- Does not necessarily imply abuse.
- Can be undone.

Settings should include:

- View blocked users
- Unblock user
- View hidden profiles
- Unhide profile

## App Settings

App settings include:

- Units: miles/km
- Language
- Accessibility
- App lock / PIN
- Biometric unlock
- Discreet app icon
- Cache/media storage
- Help/support
- About

Discreet app icon should be considered a free privacy feature.

There is no Theme setting: Pynapli is dark-only (founder 2026-12-18, like Grindr; UI-1b removed the
Dark/Light/System section). The local settings store still accepts a stored `themeMode` so older
rows load, but the client resolves every value to dark and writes dark back on the next save.

## Account Section

Account settings include:

- Email/phone/login methods
- Password/auth provider
- Restore purchases
- Data export
- Delete account
- Logout

### Data Export

Data export is a server-backed account control.

Current MVP behavior:

- User can request an export from Profile/Settings.
- Server records the request in `account_data_export_requests`.
- UI shows the latest request status.
- A worker builds the archive and the app downloads it from `/v1/account/data-export/{requestId}/download`.

### Delete Account

Delete account must be clear and compliant.

Rules:

- Explain what is deleted.
- Explain what may be retained for safety/legal reasons.
- Confirm intentionally.
- Revoke sessions.
- Remove profile from discovery.
- Preserve safety/legal retention records where required.
- Clear active travel visibility and discovery participation.

### Logout

Logout should not delete account.

Offer:

- Logout
- Logout and keep local media cache, if safe
- Logout and clear local cache

## Copy Guidelines

Use:

- Link partner
- Unlink partner
- Partner visible
- Partner hidden
- Private album
- Request access
- Grant access
- Revoke access
- Hide distance
- Pause discovery
- Incognito

Avoid:

- Couple account
- Merge profiles
- Add your other half
- Naughty album
- Secret pics
- Hot settings
- Spice up profile
- Bring partner into the fun

## Implementation Notes

Settings should be server-backed where they affect discovery, privacy, messaging, Activity, or safety.

Server-authoritative:

- Visibility
- Distance privacy
- Viewed list opt-in
- Partner link settings
- Album request settings
- Grid message permissions
- Swipe discovery settings
- Notification detail level
- Subscription state
- Blocked users
- Hidden users

Client-local:

- App lock/PIN, with secure storage
- Biometric unlock
- Cache controls
- Local notification presentation preferences, where applicable

## Implementation Checklist

- [x] Header avatar opens profile/settings hub.
- [x] Bottom nav does not include Profile.
- [x] Profile editing exists.
- [x] `PATCH /v1/me/profile` is partial for every field: an unsent field keeps its stored value; an empty string or empty list clears an optional one; a name or birthdate can be changed but not cleared; a self-describe detail is kept only while its key is unchanged.
- [x] Birthdate lock (SEC-1, 2026-12-10; written, not yet built or run): a first birthdate and re-sending the stored one are free; after age verification any change is `409 BIRTHDATE_LOCKED` (support fixes a wrong one); before it, one change per 30 days (`409 BIRTHDATE_CHANGE_COOLDOWN`, `profiles.birthdate_changed_at`, V176). Decided on the locked profile row, so concurrent saves can't both use a change; a refused save writes nothing. `BirthdateLockIntegrationTest`. SEC-1 review: after verification the editor shows the birthdate read-only ("Contact support to change your birthdate") and never sends it; `BIRTHDATE_LOCKED` / `BIRTHDATE_CHANGE_COOLDOWN` show under the field, with only the date put back (`ProfileHubStateHolderTest`).
- [x] Gender is required, one of five, with no self-describe (S2-4c, 2026-12-03; V150 clears legacy `self_describe`): sign-up Profile step requires it, existing members without one get the "Pick your gender" screen (`GenderGateStateHolder`), the server refuses other keys and clearing (`INVALID_GENDER`). Written, not yet built or run.
- [x] Gender change lock (S2-4c, 2026-12-03; V151 `profile_gender_changes`): first set free, one editor change with a confirm, then `GENDER_CHANGE_LOCKED` and read-only with a support link; support can change it (`POST /v1/admin/users/{userId}/gender`, audited in the change's transaction; the same gender writes nothing). `GenderLockIntegrationTest`, `ProfileServiceTest`, `AdminUserLookupServiceTest`, `ProfileHubStateHolderTest`. Written, not yet built or run.
- [x] Gender change consequences (S2-4c review, 2026-12-03; V152): a real change retires unanswered likes / Pineapple Likes (`retired_reason = 'gender_changed'`, out of Likes You, no refund) and ends live Tonight sessions; matches untouched; first set retires nothing. `GenderChangeConsequencesIntegrationTest`. Written, not yet built or run.
- [x] Deletion fingerprint (S2-4c review, founder decision 2026-12-03; V153 `restored`, V154 `gender_lock_fingerprints`, 12 months, purged by `DataRetentionService`): re-registering with the same address or Google / Apple sign-in restores the gender, already locked; the sign-up Profile step shows it read-only. `GenderLockFingerprintIntegrationTest`, `OnboardingStateHolderTest`. The data export lists the gender history (`genderChanges`). Written, not yet built or run.
- [x] Deletion safety record (RT-5 D4, 2026-12-08, V172; gates not yet run): the fingerprint also carries a sealed risk score (50+) and live blockers, restored at re-sign-up or first Google / Apple link; carried blocks are hidden from the blocker.
- [x] Verify as a couple (RT-5 D1, 2026-12-08, V173; gates not yet run): Profile Hub > Partner row on both hubs while linked, couple-mode verification sheet, shared status; the couple badge is the joint selfie only.
- [x] Fingerprint review fixes (S2-4c, 2026-12-03; V155): month-truncated UTC timestamps, random ids and their own transaction (not joinable to the deleted account); a canonical-address fingerprint kind (`email_canonical`, `+tag` / Gmail-dot aliases; `CanonicalEmailTest`); a silent restore (standard locked copy, export "Set by Pynapli"); a change also cancels live Psync and deletes only the check-ins of the Tonight sessions it ends (`GenderChangeConsequencesIntegrationTest`). Written, not yet built or run.
- [x] Profile editor Lifestyle section is swinger-first and optional: one Experience level, Swap, Room, other terms (age-gated), plus a Boundaries section (ask first / not for me per curated item, not age-gated). Profile detail shows a grouped Lifestyle block; the partner preview shows the linked partner's own orientation, experience and swap/room (profile detail only, never Grid cards or the Tonight feed).
- [x] Partner management exists.
- [x] Private album management exists.
- [x] Subscription and linked-partner benefit management exists.
- [x] Privacy controls exist.
- [x] Grid defaults and message permissions exist.
- [x] Swipe discovery settings exist.
- [x] Activity settings exist.
- [x] Notification detail levels exist.
- [x] Verification flow entry exists.
- [x] Safety center exists.
- [x] Blocked-user management exists in Safety Center.
- [x] Hidden-profile management remains separate from blocking.
- [x] Report history and support contact exist in Safety Center.
- [x] Discreet app icon exists on Android (launcher aliases); web hides the toggle; iOS later.
- [x] Logout exists.
- [x] Data export request + async archive generation (`AccountDataExportWorker`: claim → build JSON archive of the user's own data → store → mark ready/expiry, or failed) and account deletion exist. Storage is pluggable (`AccountExportStorage`); local-dev writes + serves via an owner-only download route. Only the production GCS storage swap remains (tracked under the GCS/signed-storage slice D1).
- [x] Server-authoritative settings are not only local.

## Do Not Implement

- Do not make Profile a bottom nav tab.
- Do not put discovery feeds inside the avatar menu.
- Do not merge profile settings with Store only.
- Do not treat hidden users as blocked users.
- Do not let linked partners manage each other's account settings.
- Do not make private album access automatic for linked partners.
- Do not bury block/report controls.
- Do not make notification copy explicit by default.
- Do not make safety controls premium.
- Do not store server-authoritative privacy settings only on device.
