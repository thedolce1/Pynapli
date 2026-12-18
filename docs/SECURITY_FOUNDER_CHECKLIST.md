# Security founder checklist (SEC-1 to SEC-7)

The code side of the security audit (SEC-1 to SEC-7) is merged on main. What's left is cloud setup, store consoles, legal and a Mac, which only you can do. Each item says what it is for and where the detailed steps live. Rows marked `A…` are in [PATH_TO_TESTERS](PATH_TO_TESTERS.md).

## 1. Before the first staging deploy (staging won't boot or won't be safe without these)

- [ ] **Admin MFA and roles** (SEC-2, row A3a). List every admin in `PYNAPLI_ADMIN_ROLES` and give each one a TOTP secret. Staging and production refuse to start without them.
- [ ] **GitHub `staging` environment** (SEC-6, A13). Create it, limit it to the `main` branch and make yourself the required reviewer. Until it exists, the deploy approval gate does nothing.
- [ ] **Workload Identity provider** (SEC-6, A13). Add an attribute condition on this repository and `refs/heads/main`, so only main can deploy.
- [ ] **Runtime service account** (SEC-6, A13). Create a dedicated `pynapli-api` account and pass it as the deploy `service_account` input. The deploy refuses the Firebase Admin account, the default compute account and the App Engine default account.
- [ ] **Memorystore Redis AUTH and TLS** (SEC-6, A13). Create the instance with AUTH and in-transit encryption on (in-transit encryption can only be set at creation). Add the `pynapli-staging-redis-auth` and `pynapli-staging-redis-ca` secrets. Staging refuses plain Redis.
- [ ] **Account-id key secrets** (SEC-4, A2). One for staging and one for production. **Never rotate them**: they tie store purchases to accounts.
- [ ] **Contact-block K2 key** (SEC-7, A2 secrets). The device ledger now uses it too. Rotating it means a deleted account's device can't be recognised for up to 12 months.

## 2. Storage and database (before real member data)

- [ ] **Media bucket** (SEC-3, row A9):
  - CORS that allows `x-goog-content-length-range` and `Cache-Control`;
  - lifecycle rules: `uploads/` deleted after 2 days, exports after 7 days;
  - the service account has delete permission;
  - versioning or soft delete set as A9 says.
- [ ] **Public-access prevention** on the media and export buckets (SEC-6, A13).
- [ ] **Cloud SQL** (SEC-6, A13): point-in-time recovery on, deletion protection on, and one **restore drill** done for real.

## 3. Payments (before Play purchases or refunds go live)

- [ ] **Play verification service account** (SEC-4, A12). Give it the "View financial data, orders, and cancellation survey responses" permission, which voided-purchase checks need.
- [ ] **RTDN push** (SEC-4, A12):
  - authenticated (OIDC) push with the service account's email;
  - remove the old `?token=` from the push URL;
  - Pub/Sub retry backoff of 10–600 s and message retention of at least 3 days.
- [ ] **One real test refund**, end to end (SEC-4).

## 4. Abuse protection (before testers)

- [ ] **App Check providers** (SEC-5): App Attest for iOS and reCAPTCHA Enterprise for web. Then shrink `PYNAPLI_APP_CHECK_EXEMPT_PLATFORMS` to nothing.
- [ ] **Decide:** should venue check-ins for Playing Tonight also require App Check attestation? (SEC-5; off for now)

## 5. Repository hygiene (after this week)

- [ ] **Make the `Secret scan (gitleaks)` check required** on `main`. It has run cleanly on PR #298 and PR #300.
- [ ] **Run one full-history secret scan** by hand (Actions → Secret scan → Run workflow).
- [ ] **Review the Dependabot PRs** as they arrive. The first ones will bump the GitHub Actions that warn about Node 20.
- [ ] If a load balancer is ever put in front of Cloud Run, tell me so I can set the trusted-proxy hop count (SEC-6).

## 6. Legal

- [ ] **Lawyer: data export scope** (SEC-7). The export gives members all their own data. It shows who viewed or liked them only as the app does: incognito viewers stay hidden, a plan's locked items stay anonymous, and blocked people are left out. Confirm this satisfies GDPR access requests. Flagged in `PRIVACY_POLICY_DRAFT.md`.
- [ ] **Lawyer: retention windows** in the privacy policy:
  - trips 30 days after they end;
  - views, likes and notifications 90 days;
  - device record 12 months after deletion (your RT-5 decision);
  - legacy disappearing messages purged 30 days after they expire (timers retired by MC-VO; drains out);
  - opened view-once chat photos: bytes kept up to 30 days after opening for safety reports, never shown again.

## 7. iOS (needs a Mac; Track D)

- [ ] Build the Swift privacy cover. The app switcher must show a brand screen, not the last screen.
- [ ] Build the screen-recording blur.
- [ ] On a device, check the app database is excluded from iCloud backup and file-protected.
  - Steps: `IOS_BRINGUP_PLAN.md` section 4b (SEC-6, SEC-7).

## Earlier, still open

- [ ] Neutral Android app label (so the launcher doesn't out a member).
- [ ] `google-services.json` for FCM push QA.
- [ ] GitHub billing (CI was blocked once before).
