# Pynapli Data Model Spec

Principles and rules for the backend data model. **The schema itself is the Flyway migrations**
(`server/src/main/resources/db/migration/V*.sql`); read them for columns, indexes and constraints.
This file keeps only what the migrations don't say: why the model is shaped this way and the rules
every change must keep.

> Model autonomous users first. Partner links, sessions, chats, subscriptions and discovery are
> relationships around users, never replacements for them.

## Storage

- **PostgreSQL + PostGIS** is authoritative.
- **Redis** is ephemeral/cache only (presence, grid candidate cache, rate limits, realtime relay,
  short-window risk counters). It never holds permanent product state.
- **Object storage** (GCS) holds originals and private media; a CDN serves only public thumbnails and
  approved public variants. Private media is never a public CDN asset.
- Analytics is a privacy-safe pipeline and is never authoritative product state.

## IDs and timestamps

- Primary keys are server-generated random `UUID`s. Never expose sequential ids.
- Tables carry `created_at` / `updated_at`; use `deleted_at` / `status` where soft deletion or a
  lifecycle applies.

## Domains and their tables

| Domain | Tables |
| --- | --- |
| Accounts and auth | `users`, `auth_identities`, `user_sessions`, `password_reset_codes`, `pending_email_signups`, `account_device_links`, `account_data_export_requests`, `account_deletion_events` |
| Profile and discovery | `profiles` (incl. structured lifestyle/logistics/intent tags), `discovery_settings`, `saved_grid_filters`, `saved_swipe_filters` |
| Location and travel | `user_locations`, `travel_locations`, `travel_trips`, `travel_places`, `travel_places_dataset` |
| Partner linking | `user_profile_links`, `linked_partner_benefits` (no writer; the partner benefit is computed live from links + subscriptions) |
| Swipe | `swipe_deck_sessions`, `swipe_deck_cards`, `swipe_actions`, `matches` |
| Psync | `psync_sessions` (P-5 retention markers `cards_minimised_at`, `decisions_purged_at`, V163), `psync_session_participants` (frozen `final_dropped_unanswered`, `final_reviewed`, `final_both_liked`), `psync_session_cards` (snapshots cut to the target id 7 days after the session ended; deleted after 90), `psync_session_actions` (deleted 90 days after the session ended, or at the actor's account deletion), `psync_session_matches` (V164: partial index on `target_user_id` where `kind = 'together'`, for the together-trio lookup) |
| Playing Tonight | `tonight_sessions`, `tonight_session_participants` |
| Messaging | `conversations` (origin `psync` added by V164), `conversation_participants`, `direct_conversations`, `messages`, `message_media_reveals`, `message_review_queue`, `partner_chat_invites`, `psync_match_conversations` (V164, P-8: the Psync couple group of a together match; unique per couple + target, cascades with the conversation and each user, `session_id` set null when the session goes), `psync_group_rail_acknowledgements` (V164: per person, whether the group left their new-matches rail) |
| Media and albums | `media_assets`, `media_albums`, `media_album_items`, `media_album_access_grants`, `media_album_access_requests` |
| Activity | `activity_events` |
| Monetization | `subscriptions`, `entitlements`, `premium_inventory`, `boost_activations`, `play_store_rtdn_events`, `play_store_product_purchases` |
| Safety and moderation | `user_blocks`, `user_hidden_profiles`, `contact_blocks`, `safety_reports`, `moderation_appeals`, `account_risk_states`, `account_risk_events`, `age_verifications`, `admin_audit_log` |
| Notifications | `push_devices`, `notification_preferences`, `notification_outbox` |

## Rules

### Accounts and auth

- A user is always one autonomous adult. **Never model a couple as a user**; there is no `couples`
  table as an identity.
- Account-level age, terms and privacy acceptance live on `users`; profile DOB and display age live
  on `profiles`.
- Access and refresh tokens are opaque random values (not JWTs). **Only their hashes are stored**, so
  a leaked database can't be replayed as sessions. For the 60 s refresh replay grace, `user_sessions`
  also holds the hash of the refresh token the last rotation consumed and the tokens it issued,
  sealed with AES-256-GCM under a key derived from that consumed token (never stored), so the blob is
  useless without the old token; revocation clears it. Password-reset codes are stored only as
  `SHA-256(userId:code)`.
- **Email sign-up is verified first** (V118, [ONBOARDING_AUTH_SPEC.md](ONBOARDING_AUTH_SPEC.md#email-sign-up-membership-privacy)).
  `pending_email_signups` holds a started sign-up for an address with no account: **one row per
  sign-up token** (unique `signup_token_hash`; at most 20 live per `email_hash`, never replaced or
  evicted), the password hash, birthdate, acceptance time and Terms/Privacy versions,
  `SHA-256(id:code)`, the code's expiry (30 min), `codes_issued` (at most 3), `attempts` (the lifetime
  guess budget, 5, spent before each comparison, never reset; a resend refuses once it is spent) and
  `expires_at` (24 h). A pool of 64 permanent **placeholder rows** (ids `UUID(0, 0..63)`, `expires_at`
  infinity, hashes in the real format of fixed strings that match nothing) takes the attempt write of
  every verify that matches no live sign-up, one picked at random; they are exactly the rows that
  never expire, and retention, the on-write sweep, verify's per-address delete and the per-address
  count all leave them alone. No plaintext address, no location, no
  profile, no device labels. Verify deletes the row and creates the account in one transaction;
  verify deletes every row of the address; expired rows go on the next sign-up write and in the
  data-retention job. A pending row can't sign
  in and belongs to no account (out of export and deletion). `users.email_verified_at` is set for
  accounts created through it; older accounts stay NULL and nothing is gated on it yet.
- **Contact blocks** (V119, [TRUST_AND_SAFETY_SPEC](TRUST_AND_SAFETY_SPEC.md#contact-blocks-hide-from-people-you-know)):
  `contact_blocks(id, blocker_user_id, email_token, target_token NULL, created_at)`, unique on
  (blocker, email_token); `email_token = HMAC(K1, normalised address)`, `target_token` NULL (pending),
  `HMAC(K2, "target:" + member)` (bound) or `HMAC(K2, "exempt:" + member)` (exempt). No plaintext and no
  plain `email_hash`. `users.contact_token = HMAC(K2, "member:" + email_token)` for verified members
  (written at verify and sign-in), so the tables can't be joined without K2. Deletion deletes the
  blocker's rows, sends rows pointing at the deleted member back to pending, and clears their token;
  export shows the blocker only the dates added. V120 adds `released_at`: removing a bound address
  keeps the row as a tombstone (nothing the blocker did before it ever reaches the person it pointed
  at); uniqueness and the count apply to rows with `released_at` NULL only; `contact_block_job_state`
  records the resolver's daily full sweep. At most five tombstones are kept per (blocker, target) pair.
  V121 adds `conversation_participants.first_written_at` (set by trigger
  `trg_messages_mark_participant_written` on every visible message, backfilled; durable evidence for
  the exemption after a retention purge), `conversations.updated_by_user_id` (who caused the last
  bump, so a hidden person's acts don't reorder a viewer's inbox) and
  `contact_block_job_state.last_success_at` (a failed sweep is retried within the hour).
- **Last activity** (`user_last_active(user_id PK, last_active_at)`, V106): written at most once a
  minute per user from every authenticated request, realtime socket open and presence heartbeat
  (plan G2); read only server-side, never returned. V127 backfills it from each account's newest live
  `user_sessions.last_seen_at` (only where later), so the Grid's rank tier, Fresh rule and card
  `activeAgo` (GRID_IMPLEMENTATION_SPEC "Presence States") read this one primary-key row instead of
  scanning sessions; the profile's `lastActive` reads the same row too (2026-12-01). No schema change.
- **Account deletion** soft-deletes `users` (`status='deleted'`, `deleted_at`) and keeps the row for
  the integrity of retained safety/legal records. In the same transaction, GDPR/CCPA erasure nulls
  identity hashes (`email_hash`, `phone_hash`, `firebase_uid`), clears `auth_identities` credentials
  and tombstones `provider_subject`, anonymizes profile PII (display name, bio, birthdate, gender,
  orientation), **hard-deletes the `user_locations` row**, soft-deletes owned `media_assets`, and ends
  `user_profile_links` (and any `linked_partner_benefits`) on both sides. Reports and the
  `account_deletion_events` audit are retained where required.
- **Gender lock (S2-4c, 2026-12-03).** `profile_gender_changes` (V151; sources `onboarding`, `gate`,
  `editor`, `support`, `restored` since V153) holds every gender set or change and is purged on
  deletion. Before deletion anonymises the identifiers, a member with a valid gender leaves one
  `gender_lock_fingerprints` row (V154) per identifier: `kind` (`email` | `email_canonical` (V155) |
  `google` | `apple`), a keyed `fingerprint` (HMAC-SHA256 with the contact block target key K2 over
  `gender-lock:<kind>:<value>`, the value being `users.email_hash`, `users.email_canonical_hash` or the
  provider subject; never the address or subject), the `gender`, `created_at` (the start of the
  deletion's UTC month, so it can't be joined to `users.deleted_at` nor single out a quiet day's one
  deletion) and `expires_at` (that + 12 months); a random `id`; written in its own transaction committed
  before the deletion's, so it shares no transaction id (`xmin`) with the anonymised rows. No user id; unique `(kind, fingerprint)`, a later deletion overwrites.
  `users.email_canonical_hash` (V155, nullable, not unique) is the SHA-256 of the address's canonical
  form (`+tag` removed, Gmail dots removed, googlemail.com = gmail.com), set at account creation with
  `email_hash` and nulled with it at deletion; never returned or logged. Account creation restores a matching unexpired row's gender as a `restored` change;
  `DataRetentionService` purges expired rows. RT-5 D4 (V172): `gender` is nullable, and a row is also
  written for a member with a risk score of 50+ or live blockers, with `safety_seal` (BYTEA, AES-GCM under
  HMAC(K2, `deletion-seal:<kind>:<value>`), padded): the score (only when 50+) and the blocker ids.
  Restoring it raises `account_risk_states` and inserts `user_blocks` rows with `carried = true` (V172,
  default false; hidden from the blocker's list and export; an explicit block sets it false). A later
  deletion on the same identifier (a shared canonical alias) merges with the row's unexpired seal
  (higher score, every blocker), never wiping or lowering it. `idx_users_banned_email_canonical` (V172,
  partial) keeps the sign-up ban-alias check an index lookup. A gender-less row never overrides an
  older gender. A gender change retires the member's unanswered likes
  with `swipe_actions.retired_reason = 'gender_changed'` (V152).
- Data export requests are created synchronously and server-side; the archive is built and delivered
  asynchronously.

### Profiles and filters

- **Bio is never a filter source.** Everything filterable is a structured, indexed column or tag.
- Saved filter presets may be JSON; live filterable profile data may not.
- Public photos need moderation approval before public visibility. The Grid uses thumbnails only.
- Grid thumbnails (V130, G2-2): `media_assets.thumbnail_variant` (only `v1-thumb-480`; set as a claim
  before the object at `media/{id}/v1-thumb-480.jpg` is written, so a crash leaves a row to clean),
  `thumbnail_ready_at` (set only after the write, in a statement that re-checks the photo is still an
  approved, live profile photo; the only column read paths trust), `thumbnail_claimed_at` (a 5-minute
  generation lease), `thumbnail_attempts` and `thumbnail_failed_at` (terminal: keep the original).
  Partial indexes serve the backfill scan and the reconciler walk. The media purge skips rows whose
  `thumbnail_variant` is still set. Never set for private, chat or verification media.
- Card renditions (V148, S2-5b): `media_assets.card_variant` marks that `media/{id}/v1-card-1080.jpg`
  MAY exist (set by the claim before any card write, cleared only by the new reconciler's retire once
  both objects are deleted, or by a terminal failure when nothing was ever written; a pre-V148 replica
  never touches it, so its sweep can't orphan a card mid-deploy). `card_ready_at` is set in the same
  statement as `thumbnail_ready_at` once the card is written (CHECK: needs `card_variant`) and is served
  only with a ready thumbnail (no CHECK ties the two readiness columns, so a pre-V148 replica's sweep
  never fails). The reconciler walk lists rows with `thumbnail_variant` or `card_variant` set
  (`idx_media_assets_rendition_present`, same predicate) and the purge waits for both to be NULL. A
  retire that finds the photo eligible again keeps both markers and clears only readiness and the
  claim, so the backfill remakes both. `thumbnail_failed_at` is terminal for both. The backfill scan
  (rows missing a ready card or a ready thumbnail) uses `idx_media_assets_card_backfill`; V130's
  `idx_media_assets_thumbnail_backfill` and `idx_media_assets_thumbnail_present` stay for pre-V148
  replicas during a deploy (a later migration may drop the backfill one).
- `profiles.verified_at` / `face_photo_verified_at` are written only by an admin approving a selfie
  photo verification (`photo_verifications`, V103) and cleared by an admin revoke, or (RT-5 D1, V173) when
  the main photo they were approved against (`profiles.verified_photo_id`) is no longer the main photo.
  Filters, badges and `partner_visibility = 'verified_only'` read them. `age_verified_at` is written by
  age verification.
- `pynapli_main_profile_photo(user_id)` (V173) is the Grid thumbnail rule as a function. Deferred
  constraint triggers on `media_album_items` and `media_assets` (profile kind) re-check the pins at
  commit and clear what no longer matches.
- Couple verification (V173): `user_profile_links.couple_verified_at` and `couple_verified_photo_id`
  (each row pins its own user's main photo), written on both rows by approving a couple selfie, cleared by
  a status change away from `active` (trigger), by `acceptInvitation`, and by either main photo changing.
  It is the couple badge's only source. A status change away from `active` also expires the pair's open
  couple attempts (trigger; `decided_at` set so the selfie purges).
- `photo_verifications` keeps each attempt (pose, status, decision, reviewer id, reason, timestamps)
  for audit. V173 adds `kind` (`single` | `couple`) and `partner_user_id` (the partner a couple selfie
  was taken with); one open attempt per `(user_id, kind)`. The selfie is a `media_assets` row with `intended_album_kind = 'verification'`, never in
  an album and never ready/approved; it is deleted 7 days after the decision (1 hour if never submitted).

### Location

- Store the current, eligible discovery location, not long-term location history.
- **Exact location is never exposed to clients**, in any DTO or log.
- **Exact location is never stored either.** `user_locations.geom` holds only the 0.01-degree cell
  centre (`pynapli_location_cell`). The single writer, `JdbcLocationRepository`, snaps in SQL whatever it
  is given. `accuracy_meters` is always NULL (the column stays; old clients may still send the field,
  which is validated and discarded). `geohash` is the cell label `"lat:lon"` to two decimals,
  rounded to nearest (`pynapli_location_cell_label`), and nothing reads it. V116 backfilled existing rows.
  Earlier precise points remain in backups and WAL until rotated.
- **Public cell vs own cell (V134).** `user_locations.geom` is the PUBLIC cell (what everyone else
  sees, GiST-indexed); `own_geom` (NOT NULL) is the member's latest reported cell, read only where the
  member is the viewer; `public_pending_since` (nullable, partial index) marks a newer own cell that
  becomes public after 5 minutes in it. A first-ever location is public at once. The trigger
  `user_locations_store_public_cell` (`pynapli_user_locations_public_cell`) enforces this for every
  writer, and `PublicLocationPromotionWorker` sweeps due rows every minute. Both columns are cells;
  `geohash` labels the public cell. See GRID_IMPLEMENTATION_SPEC "Location privacy".
- `travel_locations.geom` and `travel_trips.latitude/longitude` are picked places, not device fixes.
  They are stored as given; every reader goes through the cell helpers.
- PostGIS `geography(Point, 4326)` with a GiST index backs proximity queries.

### Partner linking

- One active link per user (partial unique index). A link never merges accounts.
- **A link never grants chat, album or media access by itself.**

### Swipe, matches, Psync, Tonight

- Together matches still reference individual users, and **target consent is required for
  together-mode matching**.
- Psync: no compatibility score; recaps are aggregate; only likes both partners made are delivered (a lone like stays in `psync_session_actions`); legacy solo pass-through matches stay private by default.
- Swipe mutual match (V149, S2-4a): `profiles.looking_for text[] NOT NULL DEFAULT '{}'` ("Looking
  for") and `discovery_settings.likes_from text[] NOT NULL DEFAULT '{}'` ("Who can like me"), each with a
  CHECK that every element is a member kind (`couple`, `single_woman`, `single_man`, `single_other`);
  empty = anyone. A member's own kinds are derived, never stored (for "Who can like me" a linked member is a
  couple to a target only when their partner is shown to that target, contact blocks included, read from
  `contact_blocks` through the keyed tokens, never stored anywhere new). Account anonymisation clears
  `looking_for`; the data export carries both. Never on another member's payload, never logged.
- Playing Tonight: linked-together mode needs **both partners' approval**; no couple grid cards; no
  precise map pins.

### Messaging and albums

- A partner joins a conversation only after **both the partner and the third party approve**
  (`partner_chat_invites`).
- Album access is an explicit, revocable grant. A linked partner gets no automatic access.
  **Revocation is free and immediate.**
- Activity events are separate from messages; Activity is not a message table.
- A capped plan's reveal window (Free 1, Social 10, ACTIVITY_SPEC "What the reveal cap applies to") reads
  `activity_events` whatever `deleted_at` and `visibility_status` say, so a row the member removed keeps its
  slot. V174 `idx_activity_recipient_type_recent (recipient_user_id, event_type, occurred_at DESC, id DESC)`,
  not partial, serves it (the V11/V55 timeline indexes are partial on visible, undeleted rows).
- A thread's pages read tombstones too, so `messages` keeps one non-partial page index, V197
  `idx_messages_conversation_page (conversation_id, created_at DESC, id DESC)` (MC-8 P7; it replaced V5's
  `idx_messages_conversation_created` and V7's partial `idx_messages_conversation_created_id`). V6's
  `idx_messages_unread_lookup` (visible, undeleted) stays for unread counts, V196 `idx_messages_view_once_live` for
  the spent view-once sweep.

### Monetization

- Entitlements are server-authoritative. **Never trust client subscription state.**
- One active beneficiary per subscriber for the linked-partner benefit; it ends when the link ends.

### Safety and moderation

- Blocks and hides are separate. Hidden is a one-way discovery exclusion; blocked is bidirectional.
- One open or under-review appeal per user/action/target. User-facing appeal history **never exposes
  `admin_reason` or audit metadata**. Severe legal/CSAM decisions are non-appealable by policy above
  the table.
- "Met in person" (V122): `vouches` holds no user, conversation or link id: the unique directed
  `pair_token` and `subject_token`, `partner_token`, `link_token` are HMAC-SHA256 values under K3
  (`PYNAPLI_MET_IN_PERSON_TOKEN_SECRET`), one domain prefix per kind; dates are whole UTC days;
  `voided_at` is an admin void. `met_in_person_key` holds the key check value (writes and the batch refuse
  a different key). `vouch_badges` (by user id: published booleans and a freeze only, deleted when both are
  off), `vouch_badge_states` (pending crossings, by subject token), `vouch_link_ends`, and
  `vouch_batch_schedule` (with the pass in progress and its cursor, V125, and failures at that cursor, V126). V123 adds
  `vouches.voided_with_voucher` (which void voided a row). Deletion removes the person's rows by
  recomputed tokens and, like export, refuses under a key that does not match. Any database that ran this
  feature's earlier V120 must be reset. Details: TRUST_AND_SAFETY_SPEC "Met in person".
- `profile_link_history` (V124): per directed `user_profile_links` pair, the first invite sent and the
  first acceptance, kept by a trigger and cleared only by account deletion (both directions; the
  data export lists the person's own rows by the partnerLinks hide rule), so a re-invite (which resets `accepted_at`) or a
  decline cannot erase that two people were linked. Read by the Met in person evaluator.
- Age verification never stores raw ID or biometric data unless legally required and reviewed. A
  successful verification sets `profiles.age_verified_at`; discovery reads that timestamp, not
  provider data.

## Discovery exclusion rules

Every discovery query (Grid, Swipe, Psync, Tonight) must exclude:

- Deleted, suspended and banned users.
- Blocked users, in both directions.
- Users the viewer has hidden.
- Users outside their own visibility settings.
- Users failing age or safety requirements.
- High-risk quarantined users.

## Do not store

Unless legally reviewed and required: long-term exact location history, raw biometric data, raw
government ID images, private media as public CDN assets, message contents in logs, sensitive
lifestyle tags in analytics payloads.

## Do not

- Create a couple account table as a primary identity.
- Make a partner link imply media or chat access.
- Use bio text as a filter source.
- Trust client subscription state.
- Expose raw exact location.
- Make Activity a message table.
