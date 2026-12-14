# Pynapli Testing Strategy Spec

Last updated: 2026-05-21

## Purpose

Testing is part of the product architecture. Grid speed, swipe feel, partner consent, safety, and billing must be verified continuously.

Core rule:

> If a critical path cannot be tested, it is not ready for users.

For production release gates, load targets, security matrices, and CI/CD quality gates, use [PRODUCTION_READINESS_AND_QUALITY_SPEC.md](PRODUCTION_READINESS_AND_QUALITY_SPEC.md) alongside this document.

## Test Layers

- Unit tests: domain rules and pure logic.
- Integration tests: Ktor API with real database containers.
- E2E tests: mobile user journeys.
- Performance tests: grid, swipe, messages, location, battery.
- Security/abuse tests: bots, spam, blocks, moderation.

## Client Concurrency Tests

When a `StateHolder` intentionally starts independent reads together, add a deterministic coroutine test for that contract.

Pattern:

- Use fake repositories with `CompletableDeferred` start gates.
- Start the state-holder load in `async`.
- Assert every independent repository call has started before releasing any of them.
- Use `withTimeout` so an accidental sequential implementation fails quickly.
- Keep dependent mutations out of this pattern unless the server contract explicitly makes them idempotent and order-safe.

## Critical E2E Journeys

- Signup to first grid.
- Login to grid.
- Grid profile view and return to exact scroll position.
- Grid filter apply without blank reload.
- Grid message send/receive.
- Swipe like/pass/match/chat.
- Partner link request/accept/unlink.
- Partner invite to chat accept/deny/leave.
- Private album request/grant/revoke.
- Psync session start/complete/recap.
- Playing Tonight approval/live/expire.
- Subscription purchase/restore/linked partner entitlement.
- Block/report removes visibility.

## Compose Performance Audits

For Grid, Swipe, Messages, and Profile UI changes, include a lightweight Compose performance audit before merge:

- Lazy collections use stable item keys and content types where available.
- Scroll state is remembered at the screen boundary for surfaces that must preserve position.
- Expensive list transforms, sorting, grouping, and label construction are upstream or memoized.
- Image surfaces use the correct size class: thumbnails for grid/rails/card previews, full media only in detail surfaces.
- Presence/realtime updates are scoped to affected rows/cards and do not force full-list replacement unless the server changed ordering.
- Hot card/row composables are split from headers, filters, sheets, and overlays.

## Visual Regression

Current Grid coverage:

- `GridScreenVisualRegressionTest` renders the real shared Compose `GridScreen` in a fixed mobile viewport with the dark Pynapli theme.
- The test captures pixels and checks for the intended visual signature: subdued dark surface, dense card grid, readable text/icons, online indicators, linked-partner/accent color, and filter-sheet surface after opening filters.
- This is a fast shared-UI guardrail that runs in `:composeApp:desktopTest`, so it is included in `scripts/verify-android.ps1` and `scripts/verify-full.ps1`.
- `scripts/android-grid-qa.ps1` runs the installed Android debug app against local Ktor on a connected emulator/device. It seeds dev data, optionally builds/installs the APK, logs in through dev login, captures screenshots, verifies the Grid loads, opens the filter sheet, toggles the Online quick filter, opens a profile, and asserts closing the profile returns to the same visible Grid card sequence.
- `scripts/android-grid-qa-goldens.json` defines connected Android structural golden assertions: required/forbidden UI text, minimum visible Grid-card counts, and screenshot visual signatures for Grid, filter sheet, empty filtered state, profile detail, and return-to-grid.
- `scripts/android-grid-denied-location-qa.ps1` runs the installed Android app with the dev viewer's server-side location removed, exercises the Android location permission denial prompt, verifies the no-location and denied-permission UI states, confirms no Grid cards leak into the denied state, captures screenshots/XML, and restores the dev location afterward.
- `scripts/android-location-policy-check.ps1` verifies the Android Grid location path stays while-in-use only: no background location permission, no foreground location service, no `requestLocationUpdates` in `MainActivity` (continuous updates only in the G3-E foreground watch `AndroidForegroundLocationWatch`, through `LocationManagerCompat` at balanced power with a minimum distance and `removeUpdates`), one-shot `getCurrentLocation`, and cancellation of both the one-shot request and the watch on `MainActivity.onStop`.
- `scripts/android-grid-battery-profile.ps1` captures a repeatable foreground/background Grid battery-location profile bundle through `adb`. It refuses emulator evidence unless `-AllowEmulator` is passed, so real-device evidence stays distinct from harness smoke testing.
- `scripts/android-tonight-battery-profile.ps1` is the Playing Tonight counterpart: it opens the Playing Tonight surface (Grid header moon button) and profiles foreground/background battery + location there (the map-first surface is the new battery-relevant screen). Same emulator-refusal guard as the Grid profiler.

Current Swipe coverage:

- `SwipeScreenVisualInteractionTest` renders the real shared Compose `SwipeScreen` in a fixed mobile viewport with the dark Pynapli theme.
- The test captures pixels and checks for the intended visual signature: subdued dark surface, tonal card body, readable text/icons, Pynapli gold accent, and Like action accent.
- The test also clicks Like and Pass through the real action buttons and verifies the deck advances, then opens the Pineapple Like sheet, types a note and verifies the Pineapple Like is sent with it.
- `SwipeImagePrefetchPlannerTest` verifies the active/near-next Swipe image prefetch window, URL ordering, and deduplication.
- `scripts/swipe-api-load-test.ps1` now exercises the Ktor Swipe API against a dense local dataset, including core deck/action/rewind flows and optional Boost and Travel scenarios.
- `scripts/android-swipe-qa.ps1` runs the installed Android app against local Ktor, captures Swipe screenshots/XML, verifies structural golden signatures, opens filters and travel mode, opens the linked-partner preview, opens the Intro Note dialog, and proves left/right Swipe gestures advance the visible deck. Latest emulator proof: `artifacts/android-swipe-qa/20260518-214507`.
- `scripts/android-swipe-queue-qa.ps1` runs the installed Android app against local Ktor, verifies Swipe opens with real seeded data, checks a linked Swipe card, injects a recoverable Swipe action failure, force-stops/relaunches the app, verifies the pending action survives process death, then retries and clears the queue. Latest emulator proof: `artifacts/android-swipe-queue-qa/20260518-212037`.

Current Activity backend coverage:

- `ActivityServiceTest` covers profile-view/flirt/album request recording rules, Swipe interest event validation, match two-sided Activity writes, partner-chat invite Activity writes, block/risk filtering, entitlement reveal depth, tab filtering, signed cursor continuation, cursor scope rejection, Activity summary DTO mapping, Activity seen marking validation, and Activity dismiss behavior.
- `ActivityRepositoryIntegrationTest` runs against PostgreSQL/PostGIS through Testcontainers and covers profile-view writes, eligibility suppression including recipient Viewed-list opt-out, feed tab filtering, keyset cursor pagination, owned soft-dismiss, row deep-link metadata, Activity summary counts, seen-state badge clearing, and idempotent database writes for Swipe likes, Intro Notes, matches, and partner-chat invites.
- `SwipeServiceTest` covers Likes You Activity creation and duplicate retry suppression, plus two-sided match Activity generation.
- `MessagingServiceTest` covers partner chat invite Activity generation alongside the existing invite notification.
- `KtorPynapliApiClientTest` covers the shared client contract for `GET /v1/activity/summary` and `POST /v1/activity/seen`.
- Latest local proof on 2026-05-20: targeted Activity seen/summary service, repository, shared client, and Compose state tests passed; full `scripts/verify-full.ps1` passed.

Current Messaging coverage:

- `MessagingServiceTest` covers grid conversation creation, swipe match gating, message send/read/pagination, first-message rate limits, held-message review behavior, partner chat invite Activity generation, and partner invite consent ordering.
- `MessagingServiceTest` also covers realtime delta emission for visible message create/delete/read events, Social/Select read receipt entitlement masking, Select-only typing indicator delivery, and Social typing suppression; `MessageStreamRouteTest` covers authenticated stream delivery, recipient filtering, and actor/expiry metadata.
- `ViewOncePhotoIntegrationTest` (MC-VO) covers view-once photos end to end against PostgreSQL: no `mediaUrl` for anyone on any read path, the caption refusal, one open per recipient with the 30-second recovery re-serve then 410, concurrent opens claiming one ledger row, sender/legacy-reveal/block/unmatch/joiner/deleted refusals, "Opened" for the sender only once every eligible recipient opened, the `conversation_updated` delta, spent assets soft-deleted then purged unless a report holds them, the export flag, and the retired timer route (404, nothing stamped).
- `MessageStreamClientTest` covers the shared reconnect/backoff client and emitted message/conversation deltas.
- `ConversationStateHolderTest` covers open-conversation realtime refresh, preserves invited-partner accepted feedback across silent realtime refreshes, verifies typing indicator add/ignore/expiry plus throttled start/stop signal behavior, and (MC-VO) the view-once send flag, caption lock, the 10-second viewer that clears its bytes on close, and the already-opened refresh.
- `MessagingRepositoryIntegrationTest` runs the messaging repository against PostgreSQL/Testcontainers and covers swipe-origin match enforcement, grid message policy gates, held-message visibility/moderation, partner invite partner+third-party consent, and third-party decline cooldown.
- `MessagesStateHolderTest` covers invited-partner filtering, invite accept/decline local state, and third-party decline refresh behavior.
- `MessagesScreenInteractionTest` renders the real Compose Messages screen and verifies a third-party partner-invite approval row can be accepted from the inbox.
- `scripts/android-messages-qa.ps1` runs the installed Android app against local Ktor, logs in through the real app path, opens Messages from the bottom nav, captures structural screenshot/XML goldens, sends and deletes a message, approves a third-party partner invite, and accepts an invited-partner chat. Latest emulator proof: `artifacts/android-messages-qa/20260522-174121`.

Current Activity client coverage:

- `ActivityStateHolderTest` covers silent refresh behavior, entitlement metadata, server-backed tab selection, cursor load-more, deduped append, server-backed summary/badge state, marking loaded visible rows seen, avoiding background seen marking, summary failure resilience, logout reset, and local removal after dismiss.
- `ActivityScreenInteractionTest` renders the real Compose `ActivityScreen` and verifies tab click -> backend tab load, cursor `Load more`, premium reveal row, unseen row state, row dismiss, match Message CTA, partner invite Open invite CTA, and album request Review -> Grant through the UI.
- `scripts/android-activity-qa.ps1` runs the installed Android app against local Ktor, logs in through the real app path, opens Activity from the bottom nav, captures All/Flirts/Likes/Matches/Albums/Invites screenshots and XML, checks structural golden assertions, and verifies loaded badge rows are marked seen in the backend.
- `scripts/activity-api-load-test.ps1` seeds dense Activity feeds and reports summary/feed/tab p50/p95 latency budgets.
- Latest emulator proof: `artifacts/android-activity-qa/20260520-220111`.

Current Store coverage:

- `SubscriptionServiceTest` covers the Free/Social/Select catalog, launch pricing, linked-partner tier flags, dev subscription purchases, and premium inventory product grants.
- `SubscriptionRoutesTest` covers authenticated Store inventory balances and the environment gate for local/dev Store purchases.
- `SubscriptionRepositoryIntegrationTest` covers JDBC premium inventory balance aggregation and dev subscription upsert behavior.
- `KtorPynapliApiClientTest` covers the shared client contract for `POST /v1/subscriptions/dev/purchases`.
- `StoreStateHolderTest` covers subscription purchase, restore, and premium product purchase state transitions.
- `StoreScreenInteractionTest` renders the real Compose Store screen and verifies plan/product rendering plus inventory refresh after a product purchase.
- `scripts/android-store-qa.ps1` runs the installed Android app against local Ktor, logs in through the real app path, opens Store from the bottom nav, captures Store plan/product screenshots and XML, checks structural golden assertions, exercises Restore, performs an environment-gated dev Boost purchase, and verifies the server-backed balance refreshes from 0 to 1.
- Latest emulator proof: `artifacts/android-store-qa/20260521-163009`.
- `scripts/android-tonight-qa.ps1` + `scripts/android-tonight-qa-goldens.json` run the installed Android app against local Ktor, log in through the real app path, open Playing Tonight from the Grid header moon button, and assert the populated zone map + bottom sheet (intent pills, host-mode pills, notes) plus a Social intent filter. `seed-dev-data.ps1` seeds the live solo sessions that populate the feed/map. **Run this for any UI slice touching Playing Tonight (Grid indicator, feed, zone map, start/approval flow).** Latest emulator proof: `artifacts/android-tonight-qa/20260603-174249`.
- `scripts/android-psync-qa.ps1` runs a two-partner Psync session with one emulator: the seeded linked pair's first partner (default `maya@`) uses the real app, the other (`alex@`) is driven over HTTP. `-Role inviter|invitee|both` covers either side starting. It asserts the invite and acceptance reach the device without a refresh, both-start opens the deck, the partner's progress shows without revealing their choices, and the on-screen recap agrees with the server (one card both liked). **Run this for any slice touching Psync.** Writes screenshots and `qa-summary.json` under `artifacts/android-psync-qa/<timestamp>`. Latest emulator proof: `artifacts/android-psync-qa/20261111-170840` (26/26).
- `scripts/android-psync-two-device-qa.ps1` runs the same session with each partner on their own emulator (default `emulator-5554` = `maya@`, `emulator-5556` = `alex@`), both driven only through the app: invite, accept, both Start, both like every card, recap on both without a refresh. A seeded single who was dealt then likes the couple back over the API (P-3b), and the P-8 couple group must appear on both devices, carry messages both ways live, reach the target's inbox, and have no 1:1 opened beside it. For the run it switches off Swipe visibility for every member outside the couple and the seeded singles (members with no known password outrank them locally) and clears the couple's earlier swipes, matches and groups with those singles; switched rows are recorded and restored even on failure. Dev database only. Run it for slices touching Psync sessions, matching or the couple group. Two emulators need about 5 GB of free RAM; stop Gradle daemons first. Latest proof: `artifacts/android-psync-two-device-qa/20261207-215703` (31/31).

Still open before beta:

- Exact-image golden comparisons are still optional future work; current connected Android golden coverage uses structural UI and screenshot-signature checks to avoid status-bar/time false positives.
- Manual device pass on mid-range and low-end Android hardware.
- Visual checks with empty Grid outside the Online-filter empty state and more real-device thumbnail loading still need coverage.
- Broader connected Android Swipe screenshot/gesture/golden QA now has a repeatable emulator path; expand it with real-device runs, slower network profiles, and match-overlay/profile-detail variants before beta.
- Connected Android Activity QA now has a repeatable emulator/device path; expand it with real-device runs and OS notification deep-link coverage before beta.
- Connected Android Store QA now has a repeatable emulator/device path; expand it with real-device runs and production Play Billing sandbox validation before beta.
- Real battery profiling with movement/background/foreground scenarios still needs a device pass.

## Performance Benchmarks

Targets:

- First network grid render: under 1.5s on normal mobile network.
- Grid filter apply: no blank grid; animation under 300ms after response.
- Swipe animation: 60fps target.
- Swipe action: no animation blocked by network.
- Message delivery online: target under 1-2s.
- Push notification: target under 30s.
- Profile update to discovery: within 60s.
- Ban/suspension removal: under 5s.

## Load Tests

Use k6 or equivalent for:

- Grid query.
- Swipe deck.
- Swipe action.
- Message send.
- Activity feed.
- Auth.
- Album grant/revoke.

Use PostgreSQL `EXPLAIN ANALYZE` for slow query regression.

Current local Grid API harness:

```powershell
.\scripts\grid-api-load-test.ps1 -CandidateCount 5000 -ViewerCount 100 -ConcurrentUsers 100 -OnlineCandidateCount 1000
```

The harness exercises real Ktor endpoints with mixed Free/Social/Select viewers, presence heartbeats, first Grid query, filtered Grid query, page-two Grid query where available, and profile opens. Add `-FailOnBudget` when using it as a hard performance gate.

The harness writes `summary.json` and `results.csv` under `artifacts/grid-api-load/<timestamp>` by default. Use `-OutputRoot` for named proof runs and `-ColdCache` to clear Redis before seeding/running the workload.

For endpoint breakdowns, start Ktor with:

```powershell
$env:PYNAPLI_API_PROFILING_ENABLED='true'
$env:PYNAPLI_DATABASE_MAX_POOL_SIZE='32'
$env:PYNAPLI_DATABASE_MIN_IDLE='8'
.\gradlew.bat :server:run
```

Then run:

```powershell
.\scripts\grid-api-load-test.ps1 -CandidateCount 5000 -ViewerCount 100 -ConcurrentUsers 100 -OnlineCandidateCount 1000 -ServerProfile
```

The current profiled 100-concurrent baseline is zero-error after the Grid two-phase SQL optimization, side-query optimization, and V43 covering-index pass. Latest warm 2026-05-13 run with 5,000 candidates / 100 concurrent mixed-tier users / DB pool 32 produced client p95 of Grid initial 450.4ms, Grid filter 354.5ms, Grid page two 477.0ms, profile open 138.8ms, and presence heartbeat 118.0ms. The harness refreshes planner statistics after bulk seeding before timing the API workload.

Latest 500-concurrent local proof runs on 2026-05-14 used 5,000 candidates, 1,000 online candidate presence keys, 500 mixed-tier viewers, and 500-way concurrency:

| Run | Errors | Grid Initial P95 | Grid Filter P95 | Grid Page Two P95 | Presence P95 | Profile Open P95 | Artifact |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| Warm | 0 | 838.3ms | 702.6ms | 943.4ms | 220.3ms | 318.9ms | `artifacts/grid-api-load-500/20260514-083700` |
| Cold Redis cache | 0 | 638.2ms | 492.0ms | 709.8ms | 144.4ms | 167.9ms | `artifacts/grid-api-load-500-cold/20260514-084048` |

Decision: the 500-concurrent API path is stable with zero HTTP errors. One warm local run exceeded the current p95 budgets for Grid initial/filter/page two, while the cold Redis-cleared repeat was inside budget. Do not hide this variance; repeat 500-concurrent runs with server profiling before deciding whether Redis candidate caching is justified.

Current local Swipe API harness:

```powershell
.\scripts\swipe-api-load-test.ps1 -CandidateCount 5000 -ViewerCount 100 -ConcurrentUsers 100 -OnlineCandidateCount 1000 -BoostedCandidateCount 200 -ServerProfile -FailOnBudget
```

The harness uses real Ktor endpoints with mixed Free/Social/Select viewers. Core scenarios cover first deck, filtered deck, relaxed filtered deck, page two, Like, Pass, Rewind, and presence. Extended scenarios add Boosted deck ranking, Travel activation, and Travel deck reads; use `-SkipExtendedScenarios` for a high-concurrency core proof.

Latest 2026-05-18 Swipe API proof runs:

| Run | Errors | Initial P95 | Page Two P95 | Filtered P95 | Relaxed P95 | Like P95 | Top Picks P95 | Travel Deck P95 | Artifact |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 100-concurrent extended | 0 | 284.1ms | 267.7ms | 349.8ms | 302.6ms | 184.5ms | 296.5ms | 256.2ms | `artifacts/swipe-api-load/20260518-210752` |
| 500-concurrent warm core | 0 | 158.9ms | 170.9ms | 259.1ms | 183.8ms | 141.7ms | n/a | n/a | `artifacts/swipe-api-load/20260518-210836` |
| 500-concurrent true-cold core | 0 | 322.2ms | 348.3ms | 431.6ms | 343.3ms | 250.9ms | n/a | n/a | `artifacts/swipe-api-load/20260518-211103` |

For a true-cold Swipe proof, restart Ktor before running `-ColdCache`; the flag clears Redis, while the restart clears the in-process rank cache. The current 500-concurrent core and 100-concurrent extended runs are inside the local p95 budgets with zero unexpected failures.

## Connected Android Grid QA

### Debug APK backend targeting

Android debug builds default to the emulator backend address: `http://10.0.2.2:8080` / `ws://10.0.2.2:8080`. That address is **emulator-only**. A physical Samsung/Android device must use a phone-reachable backend URL:

- Same Wi-Fi local backend: build with `'-Ppynapli.android.apiBaseUrl=http://<PC-LAN-IP>:8080' '-Ppynapli.android.websocketBaseUrl=ws://<PC-LAN-IP>:8080'`, then confirm the phone can open `http://<PC-LAN-IP>:8080/health`.
- Local Android Studio builds can put those same keys in gitignored `local.properties`.
- GitHub Actions preview APKs can be rebuilt from **Run workflow** with `android_api_base_url` and `android_websocket_base_url` inputs. Use this for a tunnel/staging URL or a temporary LAN-IP build.

The shared Ktor client has explicit timeouts, so unreachable backend URLs should return a visible auth/network error instead of leaving login or signup spinning indefinitely.

Run this before and after meaningful Grid/profile/filter UI or API-contract changes:

```powershell
.\scripts\android-grid-qa.ps1
```

Useful faster rerun after the APK is already built:

```powershell
.\scripts\android-grid-qa.ps1 -SkipBuild
```

Requirements:

- Local Ktor must be healthy at `http://127.0.0.1:8080/health/deep`.
- Docker Postgres/Redis must be running for the local server.
- One Android emulator/device must be connected through `adb`, or pass `-DeviceId`.
- Debug builds must expose the `Dev login` button.

The script writes PNG screenshots, UI hierarchy XML, screenshot signatures, visible card sequence, and `qa-summary.json` under `artifacts/android-grid-qa/<timestamp>`. A passing run proves the installed app can complete the current critical Grid loop and preserve visible card order/position through filter clear and profile close, but it is not a replacement for real-device battery/location testing.

## Connected Android Activity QA

Run this before and after meaningful Activity feed, tab, badge, or CTA changes:

```powershell
.\scripts\android-activity-qa.ps1
```

Useful faster rerun after the APK is already built:

```powershell
.\scripts\android-activity-qa.ps1 -SkipBuild
```

Requirements:

- Local Ktor must be healthy at `http://127.0.0.1:8080/health/deep`.
- Docker Postgres/Redis must be running for the local server and deterministic Activity seed.
- One Android emulator/device must be connected through `adb`, or pass `-DeviceId`.
- Debug builds must expose the `Dev login` button.

The script writes PNG screenshots, UI hierarchy XML, screenshot signatures, and `qa-summary.json` under `artifacts/android-activity-qa/<timestamp>`. A passing run proves the installed app can complete login -> Grid -> Activity, render each Activity tab with seeded rows, avoid app error text, and clear loaded unread badge rows through the backend `seen_at` path.

## Connected Android Store QA

Run this before and after meaningful Store, entitlement, subscription, or premium inventory changes:

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\scripts\android-store-qa.ps1
```

Useful faster rerun after the APK is already built:

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\scripts\android-store-qa.ps1 -SkipBuild
```

Requirements:

- Local Ktor must be healthy at `http://127.0.0.1:8080/health/deep`.
- Docker Postgres/Redis must be running for the local server and deterministic Store reset.
- One Android emulator/device must be connected through `adb`, or pass `-DeviceId`.
- Debug builds must expose the `Dev login` button and use the local/dev checkout gateway.
- The server must be started with `$env:PYNAPLI_DEV_STORE_PURCHASES_ENABLED = 'true'` (SEC-4: off by
  default even locally, and served only to direct loopback requests; the emulator's `10.0.2.2` reaches
  the host over loopback). The script asserts it up front. Restart without it before a demo tunnel.

The script writes PNG screenshots, UI hierarchy XML, screenshot signatures, and `qa-summary.json` under `artifacts/android-store-qa/<timestamp>`. A passing run proves the installed app can complete login -> Grid -> Store, render Free/Social/Select plus accelerator products, avoid app error text, exercise Restore, perform the local/dev Boost purchase, and refresh the Store inventory balance through Ktor.

## Connected Android Playing Tonight QA

Run this before and after meaningful Playing Tonight changes (session model, feed, zone map, grid indicator):

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\scripts\android-tonight-qa.ps1
```

Useful faster rerun after the APK is already built:

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\scripts\android-tonight-qa.ps1 -SkipBuild
```

Requirements:

- Local Ktor must be healthy at `http://127.0.0.1:8080/health/deep`.
- Docker Postgres/Redis must be running for the local server and the dev seed.
- One Android emulator/device must be connected through `adb`, or pass `-DeviceId`.
- Debug builds must expose the `Dev login` button.

`seed-dev-data.ps1` seeds a few live solo Playing Tonight sessions (Maya social/hosting, Kai social, Theo event, Nico solo) so the feed and zone map render populated rows/dots. The script logs in through the real app path, opens Playing Tonight from the Grid header **moon button**, asserts the populated map + bottom sheet (intent pills, host-mode pills, notes) via `scripts/android-tonight-qa-goldens.json` (`tonightMap` stage), filters the sheet to Social (`tonightSocialFilter` stage), and returns to the Grid. It writes PNG screenshots, UI hierarchy XML, screenshot signatures, and `qa-summary.json` under `artifacts/android-tonight-qa/<timestamp>`. Latest emulator proof: `artifacts/android-tonight-qa/20260603-174249`.

## Activity API Load QA

Run this after backend Activity feed, summary, tab, retention, or producer-query changes:

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\scripts\activity-api-load-test.ps1
```

Useful tiny harness smoke:

```powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File .\scripts\activity-api-load-test.ps1 -ViewerCount 1 -EventsPerViewer 3 -ActorCount 3 -ConcurrentUsers 1
```

The script writes request CSVs and `activity-load-summary.json` under `artifacts/activity-api-load/<timestamp>`. It proves the Ktor Activity summary, all-feed, likes, flirts, and invites endpoints can handle dense seeded feeds with explicit p95 budgets.

## Connected Android Denied-Location QA

Run this before beta and after any Grid/location permission changes:

```powershell
.\scripts\android-grid-denied-location-qa.ps1
```

Useful faster rerun after the APK is already built:

```powershell
.\scripts\android-grid-denied-location-qa.ps1 -SkipBuild
```

The script seeds dev data, removes only the dev viewer's `user_locations` row, installs/launches the app, dev-logs in, denies notification if prompted, verifies the `LOCATION_REQUIRED` empty state, taps the exact `Use current location` button, denies Android location permission, verifies the app shows `Location permission is required to load nearby profiles.`, confirms Grid card text is absent, writes screenshots/XML/permission dumps under `artifacts/android-grid-denied-location-qa/<timestamp>`, and restores the dev location at cleanup.

## Android Location Policy QA

Run this after Android location or lifecycle changes:

```powershell
.\scripts\android-location-policy-check.ps1 -RunUnitTests
```

The script is also part of `scripts/verify-android.ps1` and `scripts/verify-full.ps1` without `-RunUnitTests`. It protects the Grid battery policy by rejecting background location permission, foreground location service declarations, continuous location updates outside the foreground watch, a watch that is not balanced power or not stopped in `onStop`, or missing one-shot cancellation on app stop. The optional unit-test flag also runs `LocationStateHolderTest`, which covers the 250m no-submit threshold, 250m-1km quiet refresh, and 1km+ normal refresh.

## Android Battery/Location Profile QA

Run this on a physical Android device before beta:

```powershell
.\scripts\android-grid-battery-profile.ps1 -ForegroundMinutes 30 -BackgroundSeconds 7200
```

Use `-DeviceId` when more than one Android device is attached. The script intentionally rejects emulators unless `-AllowEmulator` is provided, because emulator results are only harness smoke evidence. It captures battery dumps, batterystats, location dumps, activity service state, Grid screenshots, foreground observation, background observation, and a `battery-profile-summary.json` under `artifacts/android-grid-battery-profile/<timestamp>`.

The **Playing Tonight** counterpart profiles the map-first surface:

```powershell
.\scripts\android-tonight-battery-profile.ps1 -ForegroundMinutes 30 -BackgroundSeconds 7200
```

It seeds live sessions, dev-logs in, opens Playing Tonight from the Grid header moon button, and runs the same foreground/background battery+location capture (asserting no background location is granted), writing `battery-profile-summary.json` under `artifacts/android-tonight-battery-profile/<timestamp>`. Same `-AllowEmulator` smoke-only guard.

Current local proof:

- `scripts/android-grid-denied-location-qa.ps1 -SkipBuild` passed on emulator on 2026-05-14 with artifacts under `artifacts/android-grid-denied-location-qa/20260514-091231`.
- `scripts/android-grid-battery-profile.ps1 -AllowEmulator -SkipBuild -ForegroundMinutes 0 -BackgroundSeconds 5` completed on 2026-05-14 with artifacts under `artifacts/android-grid-battery-profile/20260514-091341`. This proves the harness, not real battery behavior.
- `scripts/android-tonight-battery-profile.ps1 -AllowEmulator -SkipBuild -ForegroundMinutes 0 -BackgroundSeconds 5` completed on 2026-06-03 with artifacts under `artifacts/android-tonight-battery-profile/20260603-200302` (no background location granted). Harness smoke only — a **physical-device** Playing Tonight battery/notification pass is still required before beta.

## Security/Abuse Tests

- Mass first-message bot throttled.
- Duplicate-message spam held.
- Album request spam blocked.
- Swipe automation rate-limited.
- Scraping profile views throttled.
- Quarantined account hidden from discovery.
- Blocked users removed from Activity/Messages/Grid/Swipe.
- False-positive recovery through verification/support.
- Partner subscription cycling triggers cooldown.

## Release Checklist

- [ ] Critical E2E tests passing on Android.
- [ ] Critical E2E tests passing on iOS.
- [ ] Partial: Ktor/server integration tests with Testcontainers exist and pass locally; full release-grade DB container coverage is not complete.
- [ ] Partial: Performance benchmarks are under current local 100-concurrent Grid budgets; 500-concurrent proof exists with zero errors, but warm-run p95 variance still needs repeat profiling.
- [x] Grid API load harness exists and runs zero-error locally for the current 5,000-candidate / 100-concurrent warm workload.
- [ ] Partial: Grid API profiling exists, the two-phase Grid SQL optimization is implemented, entitlement/rate-limit/profile-view side-query pressure has been reduced, V43 covering indexes are in place, and 500-concurrent proof artifacts exist; remaining hot-path work is repeat server-profiled 500-concurrent runs and larger dense metro datasets.
- [ ] Partial: Grid shared-UI visual-signature regression, connected Android Grid structural golden QA, denied-location QA, battery-profile harness, and Android location policy checks exist and run locally; real-device screenshot and battery coverage is still open.
- [ ] Partial: connected Android Activity structural golden QA, OS notification deep-link plumbing, Activity realtime stream tests, and Activity API load harness exist; real-device Activity notification and battery passes remain open.
- [ ] Partial: connected Android Store structural golden QA exists and covers Restore plus local/dev purchase; production Play Billing sandbox validation and real-device Store passes remain open.
- [ ] Partial: connected Android Playing Tonight structural golden QA (`scripts/android-tonight-qa.ps1`) exists and passes on emulator with seeded live sessions (populated zone map + feed + Social filter); real-device passes and a together/approval-flow variant remain open.
- [ ] Partial: core abuse/risk tests exist and pass; release-grade abuse suite is not complete.
- [ ] Manual QA on mid-range Android and older supported iPhone.
- [x] Location denied path tested on connected Android emulator/device through `scripts/android-grid-denied-location-qa.ps1`.
- [ ] Real-device Grid battery/location profile completed and reviewed.
- [ ] Real-device Playing Tonight battery/location + notification-delivery pass completed and reviewed. (`scripts/android-tonight-battery-profile.ps1` is harness-ready and emulator-smoke-passed; needs a physical device, and push delivery needs FCM/`google-services.json`.)
- [ ] Partial: notification denied logic has unit coverage; manual device QA is not complete.
- [ ] Low-network path tested.

## Do Not Implement

- Do not release without tested block/report.
- Do not release without tested partner consent flows.
- Do not release if grid scroll state is lost after profile view.
- Do not release if subscription entitlement is client-trusted.
