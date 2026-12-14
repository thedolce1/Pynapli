# Pynapli Privacy Policy Draft

Last updated: 2026-04-24

## Legal Review Required

This is a product/engineering draft, not final legal text. A privacy lawyer must review before launch.

## Purpose

This draft defines the privacy commitments Pynapli's product and engineering implementation must support.

Core rule:

> Pynapli handles sensitive lifestyle, location, relationship, messaging, and media data. Collect less, protect more, and give users control.

## Data We Collect

Account data:

- Login identifiers
- Display name
- Date of birth / age verification state
- Auth provider IDs
- Device/session data

Profile data:

- Photos
- Bio
- Gender/orientation fields
- Relationship context
- Lifestyle tags users choose
- Discovery preferences

Location data:

- Current approximate discovery location
- Travel/passport location if enabled
- Zone/city information

Interaction data:

- Grid views/profile opens
- Likes/flirts/matches
- Activity events
- Messages metadata
- Album access requests/grants
- Partner link state
- Psync and Playing Tonight sessions

Payment data:

- Subscription status
- Store purchase identifiers
- Entitlements
- Premium inventory

Safety data:

- Reports
- Blocks
- Moderation actions
- Risk/anti-abuse signals
- Verification state

## Sensitive Data Commitments

Pynapli should not:

- Sell sensitive lifestyle data.
- Send exact location to analytics.
- Use verification data for advertising.
- Automatically share private albums with linked partners.
- Treat linked partner status as shared account control.
- Store raw verification media longer than necessary.

## Location

Pynapli uses location to power:

- Grid
- Distance labels
- Travel mode
- Playing Tonight zones
- Safety and abuse prevention

Rules:

- Use while-in-use location by default.
- Do not store long-term exact location history by default.
- Allow users to hide distance.
- Use approximate/zone-based location for maps.
- Do not expose exact coordinates to other users.

## Private Albums And Media

Private albums:

- Are controlled by the owner.
- Require explicit grants.
- Can be revoked anytime.
- Are not automatically shared with linked partners.

Public photos:

- Are moderated before public visibility.

## Messages

Messages are private between participants, subject to:

- Delivery
- Safety controls
- User reports
- Legal obligations
- Abuse detection where applicable

Pynapli should not use message contents for advertising.

## Linked Partners

Linked partners remain separate accounts.

Partner linking may show relationship context depending on settings, but does not grant:

- Account control
- Message access
- Album access
- Activity access
- Settings control

## Analytics

Pynapli may collect privacy-safe analytics to improve the app.

Analytics must not include:

- Message text
- Private album URLs
- Exact location
- Raw verification data
- Sensitive lifestyle labels tied to a user by default

## Data Sharing

Pynapli may share data with service providers for:

- Hosting
- Push notifications
- Payments
- Crash reporting
- Moderation
- Age verification
- Security/anti-abuse

Service providers should receive only what they need.

## User Controls

Users should be able to:

- Edit profile
- Hide distance
- Pause discovery
- Control Grid/Swipe visibility
- Control Viewed list participation
- Revoke album access
- Block users
- Report users/content
- Unlink partner
- Delete account
- Request data export where required

## Data Retention

Retention should be defined by category:

- Account data: while account exists, subject to deletion/legal holds.
- Location: current only by default.
- Activity: product-visible retention windows.
- Messages: retained unless deleted/expired, subject to safety/legal retention.
- View-once photos: shown to each recipient once, for 10 seconds, and never shown again. After every recipient
  has opened one, its file is kept for up to 30 days (longer only while a report or review on it is open) so
  safety reports can be investigated, then deleted. [Founder/legal review]
- Reports/moderation: retained for safety/legal period.
- Verification raw data: deleted as soon as possible after result.
- Psync (couple sync swipe):
  - The profiles shown in a session are reduced to an internal id 7 days after the session ends.
  - A session's cards and its likes and passes are deleted 90 days after the session ends; for a session with a pending Pineapple Like refund, this waits until the refund is processed.
  - Likes both partners made are delivered like ordinary Swipe likes and are kept like them.
  - The session itself, who took part in it, its summary counts and its record of which matches it made are kept, also after an unmatch or an account deletion.
  - When you delete your account, your name, photos and bio are removed from Psync session cards and your own Psync decisions are deleted. An internal id may remain in session records: as a participant, in other members' session cards and decisions until those are deleted, and in a session's match record, which is kept.
- Gender lock record after deletion: when you delete your account, we keep for up to 12 months a one-way coded form of your email address, of a canonical form of that address (so variants of the same mailbox, such as a "+" tag or, for Gmail, added dots, count as the same address), and of your sign-in account, together with the gender on your profile, only to stop the gender lock being reset by re-registering; it cannot be turned back into your email. The record is dated only to the month, not the day or moment you deleted, and is not stored alongside the rest of your deleted account.
- Travel (SEC-7): a Travel point is deleted 30 days after it ended and a planned trip 30 days after its last day. A Travel point that a like sent from it still refers to keeps no place at all (city, region, country and both points are removed) so that like keeps its normal 24-hour limit. A Psync session set up around that Travel point loses the city it showed at the same time.
- Who viewed, liked or flirted with you (SEC-7): deleted 90 days after it last happened (the app shows views for 7 days, flirts for 30 and likes for 90).
- Requests (AC-6, wording for the founder/legal to confirm): private album requests and grants, partner chat invites, Psync invites and recaps and Playing Tonight invites in Activity are deleted 90 days after they last happened, whether or not they were answered. The app shows each only while it is still open.
- Notifications (SEC-7): a notification already sent, skipped or failed is deleted 90 days after it was queued.
- Device record (SEC-7): to spot one phone creating many accounts, we keep for 12 months a keyed one-way code of the device id sent at sign-up (HMAC under a server secret, never the id itself), with the account it created. It is deleted 12 months after it was written, also when the account was deleted.
- Safety record after deletion: for the same up to 12 months, the same one-way coded identifiers are also kept with your account's safety standing (its risk level) and the list of members who had blocked you, sealed so it can only be opened if you sign up again with the same email address or Google / Apple account, which then restores that standing and those blocks.

## Account Deletion

Account deletion should:

- Remove user from discovery.
- Revoke sessions.
- End partner benefits.
- Remove or anonymize profile data where required.
- Retain limited safety/legal records where necessary.

Current MVP implementation:

- Users can request deletion from Profile/Settings by typing `DELETE`.
- The server marks the account deleted, hides the profile, disables discovery flags, clears active travel visibility, and revokes sessions.
- **Right-to-erasure (GDPR/CCPA):** in the same transaction the server now scrubs PII — nulls the account email/phone/Firebase hashes, clears auth credentials and tombstones the provider subject, anonymizes profile fields (display name, bio, birthdate, gender, orientation), hard-deletes the exact stored location, soft-deletes owned media, and ends partner links + linked-partner subscription benefits on both sides.
- Safety/moderation/legal-retention rows (reports, the account-deletion audit event) are preserved as soft-retention records until formal retention schedules are finalized.
- Users can request a data export from Profile/Settings; the server generates a JSON archive and serves an owner-only signed download URL.
- SEC-7: deletion also erases, at once, the member's own likes and passes, all activity they sent or received, every notification to or about them, their saved filters, and their Travel points and trips.

### Data export scope (SEC-7, 2026-12-12)

- The export includes the member's own data in full.
- Activity other people caused (who viewed, liked or flirted with them, requests, matches) is exported only as the app would show it to them: the Activity feed's own read, so someone incognito or hidden from Viewed Me, someone blocked either way, someone hiding from them, and anything the plan keeps locked are not listed. A locked item has no identity; the export says only that more is locked on the current plan. Album requests from blocked people are left out too.
- **Founder action:** have a lawyer confirm this export scope answers a GDPR Article 15 access request (other people's identities are left out where the app withholds them).

## Children

Pynapli is 18+ and not intended for minors.

## Contact

Privacy contact placeholder:

- privacy@pynapli.com

Security contact placeholder:

- security@pynapli.com

## Implementation Checklist

- [x] Privacy controls exist in settings.
- [x] Account deletion exists as a server-authoritative soft-delete path.
- [x] Account deletion erases/anonymizes PII (identity hashes, credentials, profile fields, exact location, owned media) and ends partner links + linked-partner benefits, while preserving safety/legal audit rows.
- [ ] Partial: data export generates and serves a JSON archive covering account, profile, settings, sent messages, received activity, photos/albums and album access, likes/passes, matches, conversations, blocks/hides, reports filed, appeals, partner links, subscriptions/premium items, travel, Playing Tonight, Psync, sign-ins and push devices (secrets, exact location geometry, moderator-internal fields and others' message text excluded). Production download storage (GCS signed URLs) is founder provisioning.
- [x] SEC-7 (2026-12-12, written, not yet run): retention windows for Travel (30 days), interest activity and handled notifications (90 days) and the device ledger (12 months, keyed); deletion erases swipes, activity, notifications, saved filters and Travel at once; the export's incoming activity follows the Activity feed (lawyer review pending).
- [ ] Analytics redaction rules implemented.
- [ ] Crash reporting redaction rules implemented.
- [x] Location retention minimized.
- [x] Private album grants revocable.
- [x] Linked partners do not share data automatically.
