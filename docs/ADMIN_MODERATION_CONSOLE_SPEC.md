# Pynapli Admin and Moderation Spec

The server-only admin API used to moderate Pynapli, and the rules any admin tool must follow. There
is **no console UI** and none is planned now; operators call `/v1/admin/*` directly. Policy:
[MODERATION_AND_AGE_VERIFICATION_SPEC.md](MODERATION_AND_AGE_VERIFICATION_SPEC.md),
[TRUST_AND_SAFETY_SPEC.md](TRUST_AND_SAFETY_SPEC.md).

> Admin tools exist to protect users, enforce policy and resolve edge cases. They are audited,
> role-limited and privacy-conscious, and never a casual user-browsing tool.

## Scope (2026-11-17)

- **Active:** moderation queues: reports, held-message review queue, appeals, risk review, age
  verification review, photo verification review, pending profile photos, and entitlement grant/revoke.
- **Frozen** (no consumer, no further investment): dashboard counts, user lookup, subscription support
  view, partner-link review, product and notification metrics endpoints.

## Access model

- Admin routes are server-only and disabled unless `PYNAPLI_ADMIN_API_TOKEN` is set. Calls send
  `X-Admin-Token`, `X-Admin-Id` and, for sensitive actions, `X-Admin-Reason`.
- **Roles** (`PYNAPLI_ADMIN_ROLES` = `id:role,...`, `admin/AdminRoles.kt`): operator and senior.
  Sensitive actions (PII reveals, entitlement grant/revoke and the per-user entitlement listing, appeal
  decisions, reported-media removal, risk set-tier, clear and mark-reviewed, account lock and ban, age
  verification review, photo verification review and revoke) need the senior role
  (`requireSeniorAdmin`, 403 otherwise). Unconfigured (local dev only) = every admin is senior.
- **Configured actors only (SEC-2):** once roles are configured, `X-Admin-Id` must be one of the listed
  ids; anything else is `ADMIN_FORBIDDEN` (403), checked right after the token
  (`requireAdminActor`, `requireSubscriptionAdminActor`). A token holder can't act or be audited under
  an invented name.
- **Step-up MFA** (`admin/AdminMfa.kt`, `AdminMfaGuard`): with `PYNAPLI_ADMIN_MFA_ENFORCED`, the same
  sensitive set needs a per-admin TOTP code in `X-Admin-MFA`, verified against
  `PYNAPLI_ADMIN_MFA_SECRETS` (`ADMIN_MFA_REQUIRED` → 403). SEC-2 made it stateful, in Redis per actor:
  - **Replay:** the last accepted time-step is remembered; a code at or below it is refused
    (`ADMIN_MFA_CODE_REUSED`, 403). One code buys one sensitive action; the next waits for the next
    30-second code.
  - **Lockout:** 5 wrong codes in 15 minutes lock the actor (`ADMIN_MFA_LOCKED`, 429) until the window
    ends, even with a right code. Each presented code reserves an attempt atomically before the
    compare and a right code gives it back, so parallel guesses can't pass the cap; a missing code or
    a replay is not counted. Logs name the actor only. Anyone holding the token can lock a named admin
    out for 15 minutes this way (accepted trade-off).
  - **Fail closed:** if Redis is unreachable, staging/production refuse (`ADMIN_MFA_UNAVAILABLE`,
    503); local/test fall back to the stateless check.
  - Gate order on every MFA-gated route: token, configured actor, senior role, the reason, path ids
    and body (parse and field checks), then MFA last, right before the service call. Where the reason
    is the `X-Admin-Reason` header it must be 2..500 characters; where it comes from the body (lock,
    ban, set-tier, resolve-remove-media, appeal decide, photo decisions) the owning service's rule is
    checked (non-blank, ≤ 500; optional for photo approve). A refused role, a bad reason or a
    malformed body never spends a code; only failures that need the database (not found, wrong
    state) can come after it.
- **Production-like startup (SEC-2):** staging/prod refuse to boot unless `PYNAPLI_ADMIN_MFA_ENFORCED=true`,
  `PYNAPLI_ADMIN_ROLES` is non-empty, uses only the roles `senior` and `operator` and names at least
  one `senior`, and every actor in roles has a usable base32 TOTP secret (≥ 16 characters) in
  `PYNAPLI_ADMIN_MFA_SECRETS` (`ADMIN_MFA_ENFORCEMENT_REQUIRED`, `ADMIN_ROLES_REQUIRED`,
  `ADMIN_ROLES_INVALID` (names the actor ids), `ADMIN_SENIOR_REQUIRED`, `ADMIN_MFA_SECRETS_REQUIRED`). Founder provisioning: infra/cloud-run/README.md, "Admin MFA and roles".
- **Audit:** sensitive handlers write rich reason/target rows to `admin_audit_log`, and
  `AdminAuditPlugin` records every successful admin mutation under `/v1/admin` as an `admin_request`
  row. Listing held messages writes an audit row because it shows message bodies.
- Rules: least privilege; no shared admin accounts; audit every lookup and mutation; a reason code on
  severe actions; audit logs append-only. Full per-admin identity and enrollment is future work.
- **Admin routes and UI are never bundled into the consumer apps.**

## Queues and actions

| Queue | Routes | Actions (all audited) |
| --- | --- | --- |
| Reports | `/v1/admin/reports` | list, mark under review, resolve, resolve + remove reported media, dismiss |
| Held messages | `/v1/admin/messages/review-queue` | list (needs reason), release, remove |
| Appeals | `/v1/admin/appeals` | list, mark under review, decide: `upheld`, `reduced`, `restored`, `verification_required`, `escalated` |
| Risk | `/v1/admin/risk` | list states and events; clear and mark reviewed (senior + `X-Admin-Reason` + MFA, SEC-2); set tier, lock, ban (senior + MFA; lock/ban also end the account's sessions and close its sockets at once) |
| Age verification | `/v1/admin/verification/age/{id}/review` | review (senior + `X-Admin-Reason` + MFA, SEC-2; `age_verification.review` audit row in the same transaction) |
| Pending profile photos | `/v1/admin/media/pending` | list photos the scanner held, oldest first (paged); approve (ready/approved, now public) or reject with a reason (removed; owner gets a system-safety push). Operator-level |
| Photo verification | `/v1/admin/verification/photo` | list pending selfies oldest first (needs reason; audited view), approve, reject with a user-visible reason, revoke a user's verification (all senior + MFA) |
| Entitlements | `/v1/admin/subscriptions/entitlements`, `/v1/admin/subscriptions/users/{id}/entitlements` | grant, revoke (senior + MFA); per-user listing (senior + `X-Admin-Reason` + MFA, `subscription_entitlement_list_view` audit row, per-IP `ADMIN_PERSON_LOOKUP` limit; SEC-2) |

Moderation priority: (1) underage / CSAM / imminent harm, (2) threats, violence, doxxing,
(3) non-consensual content, (4) explicit public content, (5) spam and scams, (6) impersonation,
(7) other.

## Rules per area

- **Reports:** protect the reporter's identity from the reported user. Moderators see enough evidence
  to act, no more. **Lanes (RT-4, 2026-12-08):** within each status the list puts the severe lane first:
  `underage_user`, `harassment_or_threats` and `non_consensual_content`, only when the
  reporter qualified for risk points (contact or tenure, TRUST_AND_SAFETY_SPEC; reports from before RT-4
  count as qualified). An unqualified "severe" report sorts by age with the rest, so a throwaway flood
  can't jump the queue. `GET /v1/admin/reports?lane=severe|normal` lists one lane only (omitted: both;
  anything else is `INVALID_REPORT_LANE`, 400), so a flood in one lane never hides the other.
- **Held messages:** only suspicious or risky messages are held; clean users' normal messages are
  never delayed by the queue.
- **Risk:** don't expose detection thresholds widely; show tiers rather than exact scores where
  possible; high false-positive patterns should raise an engineering alert.
- **Appeals:** reviewed by a senior moderator not involved in the original decision; target response
  7 business days; CSAM and confirmed severe fraud may be non-appealable per policy/legal review.
- **Photo verification:** the reviewer compares the selfie's pose with the issued instruction and its
  face with the profile photos. Selfie URLs are short-lived signed URLs; selfies are deleted 7 days after
  the decision. Rejections and revokes need a reason the user sees. RT-3 (red team C3, 2026-12-08): each
  queue item also carries the declared gender key, the active linked partner's latest unpurged selfie and
  profile photos (`partnerUserId`, `partnerSelfieUrl`, `partnerProfilePhotoUrls`; one face verifying both
  accounts shows here), and `sharesDeviceWithOtherAccount`, a yes/no from the signup device ledger, never
  a count. RT-5 D1: each item carries `kind` (`single` | `couple`); a couple selfie (both faces, one pose)
  names the partner it was taken with as `partnerUserId` and leads with both partners' main photos
  (`mainPhotoUrl`, `partnerMainPhotoUrl`, the photos the couple badge is pinned to). Approving a couple
  selfie verifies the link only, and is refused (409 `COUPLE_VERIFICATION_NOT_LINKED`) once the pair has
  unlinked. API only: no admin UI exists in the repo.
- **Age verification:** never show raw ID documents, raw biometric media, or provider data beyond
  what is needed.
- **Billing:** no silent permanent paid entitlements without elevated permission; every billing action
  needs a reason and an audit row.
- **Partner links:** admins don't change relationship state casually; users keep their own ability to
  unlink. No force-unlink action exists. RT-3 (red team C2, C4, 2026-12-08): the review
  (`GET /v1/admin/partner-links/{userId}`) shows `deviceOverlap` per link and `currentLinkDeviceOverlap`
  (shared device at activation), `pairHistory` (every partner on record from `profile_link_history`:
  first invite each way, first acceptance), `unlinkedAts` and `unlinksLast90Days` (from
  `profile_link_unlinks`). `pairHistory` loses a partner who deleted their account, so the review also
  shows `unlinks` (each ended link with its partner, null once deleted) and `distinctPartnersLast90Days`,
  the survivor-safe count `partner_hopping` reads.
- **Private albums:** sensitive; never browsed without report/flag context; every access audited.
- **Playing Tonight:** show zone, never exact location.
- **Psync:** never show a partner's swipe-by-swipe history by default.
- **Notifications:** never send fake engagement notifications from admin tools.

## Privacy rules for any admin view

Private data hidden by default; a reveal reason for sensitive data (message content, private media,
verification data); no bulk export of sensitive content; watermark sensitive media views where
feasible; no exact location; no album media, message bodies, exact location or raw verification data
in lookups by default.

## Open items

- [ ] Senior-review separation for appeals beyond the role check.
- [ ] Reveal-reason flow for sensitive data outside the held-message queue.
- [x] Production requires enforced MFA, roles and a TOTP secret per actor; X-Admin-Id must be a
  configured actor; TOTP replay protection and lockout (SEC-2, 2026-12-11).
- [ ] Per-admin credentials (e.g. IAP/OIDC identity) instead of a shared token plus a configured id;
  separated admin API deployment.
- [x] `POST /v1/admin/subscriptions/play-store/sync` takes senior + `X-Admin-Reason` + MFA, a per-IP
  limit (`ADMIN_PLAY_STORE_SYNC`, 6 an hour) and writes a `subscription_play_store_sync` audit row
  (SEC-2 review, 2026-12-11).

## Do not

- Allow shared admin accounts or unaudited admin actions.
- Expose private albums casually or exact user location by default.
- Let moderators change relationship links casually.
- Bundle admin routes or UI in the consumer app.
- Send fake notifications from admin tools.
