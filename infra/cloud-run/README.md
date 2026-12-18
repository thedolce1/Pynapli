# Pynapli Cloud Run Deployment

How to stand up the Ktor API on Google Cloud: Artifact Registry, Cloud Run, Cloud SQL
PostgreSQL/PostGIS, Memorystore Redis, Secret Manager and Cloud Storage. Local Docker Compose stays
local. Includes the former GCP provisioning checklist (merged 2026-11-17). The ordered
founder path across all targets is [docs/PATH_TO_TESTERS.md](../../docs/PATH_TO_TESTERS.md); infra
rules are in [docs/DEVOPS_INFRA_SETUP_SPEC.md](../../docs/DEVOPS_INFRA_SETUP_SPEC.md).

## Rules

- **Staging first.** Do not create production resources until billing alerts, backups, branch
  protection and a rollback procedure are in place.
- These steps create **billable** resources. Set budget alerts (step 9) early, not last.
- The scripts require the project id explicitly, so a wrong project can't be targeted by accident.
  Replace `PROJECT_ID` below with the chosen project. Region is `us-central1` throughout. Run `gcloud`
  after `gcloud auth login`; run `.ps1` scripts from the repo root.
- Machine sizes below are small defaults; check cost against the official docs before committing.

## Step 0: decisions only the founder can make

- [ ] **Project naming.** The existing Firebase project is `pynapli` (number `209241465883`; mobile FCM
  and App Check). Recommended: use `pynapli` as staging now; create a separate `pynapli-prod` (own
  Firebase app + `google-services.json`) before real users. The isolation that matters is prod ≠
  everything else. (A temporary console project id, `project-1899348f-bca3-49fd-8aa`, also exists;
  don't deploy to it by mistake.)
- [ ] **Billing account** attached (founder-owned, recovery enabled).
- [ ] **API hostname.** The PWA defaults to `https://api.pynapli.com`; to use another, set
  `window.__PYNAPLI_API_BASE__` in `webApp/src/wasmJsMain/resources/index.html` at deploy.

## Local container proof

```powershell
.\scripts\docker-server-build.ps1 -ImageName pynapli-api:local
.\scripts\docker-server-run.ps1 -ImageName pynapli-api:local -StartDependencies
Invoke-WebRequest http://127.0.0.1:18080/health
Invoke-WebRequest http://127.0.0.1:18080/health/deep
```

## Step 1: project, billing, APIs

```bash
gcloud config set project PROJECT_ID
gcloud services enable run.googleapis.com artifactregistry.googleapis.com sqladmin.googleapis.com \
  secretmanager.googleapis.com redis.googleapis.com vpcaccess.googleapis.com \
  cloudresourcemanager.googleapis.com --project PROJECT_ID
```

Confirm billing is linked (Console → Billing).

## Step 2: build and push the image (Artifact Registry)

```powershell
.\scripts\gcp-server-image-push.ps1 `
  -ProjectId PROJECT_ID `
  -Region us-central1 `
  -Repository pynapli `
  -ImageName pynapli-api `
  -CreateRepository
```

Produces `us-central1-docker.pkg.dev/PROJECT_ID/pynapli/pynapli-api:<git-short-sha>`.

## Step 3: Cloud SQL (Postgres + PostGIS)

The first Flyway migration runs `CREATE EXTENSION IF NOT EXISTS postgis;`.

```bash
gcloud sql instances create pynapli-postgres --database-version=POSTGRES_16 \
  --region=us-central1 --tier=db-custom-1-3840 --storage-size=10GB \
  --backup-start-time=03:00 --enable-point-in-time-recovery --deletion-protection \
  --project PROJECT_ID
gcloud sql databases create pynapli_staging --instance=pynapli-postgres --project PROJECT_ID
gcloud sql users create pynapli --instance=pynapli-postgres --password='STRONG_DB_PASSWORD' --project PROJECT_ID
```

SEC-6 (#58): point-in-time recovery bounds data loss to minutes rather than the last daily backup, and
deletion protection stops one mistaken `gcloud sql instances delete`. For an instance that already
exists: `gcloud sql instances patch pynapli-postgres --enable-point-in-time-recovery
--deletion-protection --project PROJECT_ID`. Before production, run and write down one restore drill
(clone to a point in time, point a scratch server at it). (SEC-6: confirm each flag against the current `gcloud` reference when you run it.)

The server reaches Cloud SQL through the Java PostgreSQL socket factory:

```text
PYNAPLI_DATABASE_URL=jdbc:postgresql:///pynapli_staging
PYNAPLI_DATABASE_CLOUD_SQL_INSTANCE=PROJECT_ID:us-central1:pynapli-postgres
PYNAPLI_DATABASE_CLOUD_SQL_UNIX_SOCKET_PATH=/cloudsql/PROJECT_ID:us-central1:pynapli-postgres
PYNAPLI_DATABASE_CLOUD_SQL_REFRESH_STRATEGY=lazy
```

## Step 4: Memorystore Redis + VPC connector

Cloud Run reaches Memorystore through a Serverless VPC Access connector (or Direct VPC egress) in the
same region and VPC.

```bash
gcloud compute networks vpc-access connectors create pynapli-staging-connector \
  --region=us-central1 --range=10.8.0.0/28 --project PROJECT_ID
gcloud redis instances create pynapli-redis --size=1 --region=us-central1 \
  --redis-version=redis_7_0 --enable-auth --transit-encryption-mode=SERVER_AUTHENTICATION \
  --project PROJECT_ID
gcloud redis instances describe pynapli-redis --region=us-central1 --project PROJECT_ID \
  --format='value(host,port)'
# The AUTH string and the server CA certificate, each into its own secret (step 6):
gcloud redis instances get-auth-string pynapli-redis --region=us-central1 --project PROJECT_ID
gcloud redis instances describe pynapli-redis --region=us-central1 --project PROJECT_ID \
  --format='value(serverCaCerts[0].cert)'
```

Then `PYNAPLI_REDIS_URL=rediss://MEMORYSTORE_PRIVATE_IP:PORT` (`rediss`, TLS; with in-transit encryption
Memorystore serves TLS on its own port, 6378 at the time of writing: use the port `describe` prints),
with **no password in the URL**. SEC-6 (#57): staging and production refuse to start on plain
`redis://` (`REDIS_TLS_REQUIRED`), on `verifyPeer=NONE`, without `PYNAPLI_REDIS_PASSWORD`
(`REDIS_AUTH_REQUIRED`) or with a password in the URL (`REDIS_URL_CREDENTIALS_FORBIDDEN`). The AUTH
string goes in the `pynapli-staging-redis-auth` secret and the CA PEM in `pynapli-staging-redis-ca`
(`PYNAPLI_REDIS_TLS_CA_CERT`), so the server trusts exactly that CA. The CA is required too
(`REDIS_TLS_CA_CERT_REQUIRED`): Memorystore signs with a per-instance CA the JVM trust store doesn't
hold, so without it every connection would fail the TLS handshake at boot. Transit encryption can only be
chosen when the instance is created: an instance made without it must be recreated. If the handshake
fails on hostname verification (the certificate may not name the private IP), append
`?verifyPeer=CA` to the URL, which still checks the chain against the pinned CA; `NONE` is refused.
(SEC-6: confirm each flag against the current `gcloud` reference when you run it.)

## Step 5: Cloud Storage media bucket

```bash
gcloud storage buckets create gs://pynapli-staging-media --location=us-central1 \
  --uniform-bucket-level-access --public-access-prevention --project PROJECT_ID
```

SEC-6 (#58): public-access prevention makes a stray `allUsers` / `allAuthenticatedUsers` grant fail
instead of publishing every private photo. Media is only ever read through signed URLs, which it does
not affect. Existing bucket (and the data-export bucket, if separate):
`gcloud storage buckets update gs://BUCKET --public-access-prevention`. (SEC-6: confirm each flag against the current `gcloud` reference when you run it.)

## Step 6: Secret Manager (14 secrets)

Values must be strong and unique per environment (`openssl rand -base64 32`). The media signer JSON
is a service-account key with signing rights for the bucket: the current GCS V4 signing code needs it
and fails fast without it (a later change could use IAMCredentials `signBlob` instead).

```bash
printf 'STRONG_DB_PASSWORD' | gcloud secrets create pynapli-staging-db-password            --data-file=- --project PROJECT_ID
gcloud secrets create pynapli-staging-media-signer-json --data-file=path/to/signer.json    --project PROJECT_ID
openssl rand -base64 32 | gcloud secrets create pynapli-staging-admin-api-token          --data-file=- --project PROJECT_ID
openssl rand -base64 32 | gcloud secrets create pynapli-staging-discovery-cursor-secret  --data-file=- --project PROJECT_ID
openssl rand -base64 32 | gcloud secrets create pynapli-staging-activity-cursor-secret   --data-file=- --project PROJECT_ID
openssl rand -base64 32 | gcloud secrets create pynapli-staging-swipe-deck-token-secret  --data-file=- --project PROJECT_ID
# "Hide from people you know" keys (TRUST_AND_SAFETY_SPEC "Contact Blocks"); never rotate casually.
openssl rand -base64 32 | gcloud secrets create pynapli-staging-contact-block-email-key  --data-file=- --project PROJECT_ID
openssl rand -base64 32 | gcloud secrets create pynapli-staging-contact-block-target-key --data-file=- --project PROJECT_ID
# K3 for "Met in person" tokens: never rotate or delete once confirmations exist (they could no longer be matched).
openssl rand -base64 32 | gcloud secrets create pynapli-staging-met-in-person-token-secret --data-file=- --project PROJECT_ID
# Admin step-up MFA (SEC-2): see "Admin MFA and roles" below. Staging will not boot without these two.
printf 'founder:senior' | gcloud secrets create pynapli-staging-admin-roles --data-file=- --project PROJECT_ID
printf 'founder:BASE32_TOTP_SECRET' | gcloud secrets create pynapli-staging-admin-mfa-secrets --data-file=- --project PROJECT_ID
# SEC-4: key for Play obfuscatedAccountIds (binds each Play purchase to the buying account). Never rotate.
openssl rand -base64 32 | gcloud secrets create pynapli-staging-play-store-account-id-key --data-file=- --project PROJECT_ID
# SEC-6: Memorystore AUTH string and server CA (step 4). Never put the AUTH string in PYNAPLI_REDIS_URL.
printf '%s' 'MEMORYSTORE_AUTH_STRING' | gcloud secrets create pynapli-staging-redis-auth --data-file=- --project PROJECT_ID
gcloud secrets create pynapli-staging-redis-ca --data-file=path/to/memorystore-server-ca.pem --project PROJECT_ID
```

### Google Play verification service account (founder ops, SEC-4)

Play purchase verification, the sync worker and refund handling call the Google Play Developer API
with the service account in `PYNAPLI_PLAY_STORE_SERVICE_ACCOUNT_JSON` (or `_PATH`). In Play Console >
Users and permissions, give it access to the app with the order/subscription permissions and the
permission the Voided Purchases API needs: we believe it is **"View financial data, orders, and
cancellation survey responses"** (confirm the exact name in Google's `purchases.voidedpurchases`
docs when granting). Every voided-purchase RTDN is confirmed through that API before anything is
revoked or clawed back, so without the permission the lookup answers 401/403, the server logs an
ERROR ("service account lacks voided-purchases permission"), the RTDN retries until Pub/Sub drops
it, and no refund is ever applied. `docs/PATH_TO_TESTERS.md` A12.

Give the RTDN Pub/Sub push subscription an exponential-backoff retry policy and at least 3 days'
retention, with no dead-letter topic that gives up sooner. A void the API does not list yet is
answered 503 for 3 days from its event time; immediate redelivery could spend the 6000-a-day Voided
Purchases quota:

```bash
gcloud pubsub subscriptions update PLAY_RTDN_SUBSCRIPTION \
  --min-retry-delay=10s --max-retry-delay=600s --message-retention-duration=7d --project PROJECT_ID
```

### Admin MFA and roles (founder ops, required: staging and production will not boot without them)

The admin API is one shared token plus a self-declared admin id. Since SEC-2 the server refuses to
start in staging or production unless all three hold:

1. `PYNAPLI_ADMIN_MFA_ENFORCED=true`. The deploy script sets it for staging/prod.
2. `PYNAPLI_ADMIN_ROLES` lists every admin, e.g. `founder:senior,helper:operator`. An `X-Admin-Id` that
   isn't listed is refused (403), so nobody can act, or be audited, under an invented name. The only
   roles are `senior` and `operator`, and at least one admin must be `senior`; startup refuses anything
   else (`ADMIN_ROLES_INVALID`, `ADMIN_SENIOR_REQUIRED`).
3. `PYNAPLI_ADMIN_MFA_SECRETS` has one TOTP secret per admin listed in roles, e.g.
   `founder:JBSW...,helper:KRSX...`. Each secret is base32, at least 16 characters (32 recommended).

To provision:

- Make one secret per admin: 20 random bytes in base32, for example
  `python -c "import base64,os;print(base64.b32encode(os.urandom(20)).decode())"`. Add it to an
  authenticator app (Google Authenticator, 1Password: "enter a setup key", time-based, 6 digits).
- Store the two lists above as the Secret Manager secrets `pynapli-staging-admin-roles` and
  `pynapli-staging-admin-mfa-secrets`. They are secrets, not env vars: they hold commas, and the MFA
  list is sensitive. To change one later, add a version
  (`gcloud secrets versions add ... --data-file=-`) and redeploy.
- Sensitive admin calls then need the current 6-digit code in `X-Admin-MFA`. Each code works once: the
  next sensitive call waits for the next 30-second code. Five wrong codes lock that admin out for
  15 minutes. If Redis is down, sensitive admin calls are refused (503) rather than skipping the check.

Startup names what is missing: `ADMIN_MFA_ENFORCEMENT_REQUIRED`, `ADMIN_ROLES_REQUIRED`,
`ADMIN_ROLES_INVALID` (with the admin ids whose role is not `senior`/`operator`), `ADMIN_SENIOR_REQUIRED`,
`ADMIN_MFA_SECRETS_REQUIRED` (with the admin ids that lack a usable secret).

## Step 7: Cloud Run service account + IAM

```bash
gcloud iam service-accounts create pynapli-api --project PROJECT_ID
```

SEC-6 (#52): Cloud Run must run as this account. Never use the Firebase Admin SDK account
(`firebase-adminsdk-*`): it has project-wide Firebase admin rights (Auth, Remote Config, App Check,
Hosting, FCM to every device), which any server compromise would inherit through the metadata server.
The deploy script refuses it, and the staging workflow has no default for the account. Nor the
default Compute Engine account (`PROJECT_NUMBER-compute@developer.gserviceaccount.com`) or the App
Engine default account (`PROJECT_ID@appspot.gserviceaccount.com`), which usually hold the broad Editor
role: the script refuses those too (SEC-6 review).

Grant (one `add-iam-policy-binding` per role): `roles/cloudsql.client`,
`roles/secretmanager.secretAccessor`, `roles/storage.objectAdmin` (scoped to the media bucket), and
`roles/firebasecloudmessaging.admin` so ADC covers push. No JSON key: the org policy blocks key
creation, and ADC comes from the attached service account.

### GitHub Actions deploy identity (founder ops, SEC-6 review)

The Deploy Staging API and Staging Tester APK workflows sign in to GCP with GitHub's OIDC token
through Workload Identity Federation (secrets `GCP_WORKLOAD_IDENTITY_PROVIDER`, `GCP_CI_SERVICE_ACCOUNT`).
Both are `workflow_dispatch`, which runs on whatever branch the dispatcher picks, and that branch's
copy of the workflow (or of a Gradle build script) could ask for the token. Two gates, both needed:

1. **GitHub environment `staging`** (Settings > Environments > New environment, named exactly
   `staging`): deployment branches and tags = **Selected branches**, `main` only; **Required
   reviewers** = the founder. Both deploy jobs declare `environment: staging`. Create and protect it
   before the first run: GitHub creates a missing environment on first use with no protection at all.
2. **Provider attribute condition** on this repository AND `refs/heads/main`, so a token minted for any
   other ref is refused by Google even if the environment were misconfigured. Confirm every flag
   against the current `gcloud iam workload-identity-pools` reference before running:

```bash
gcloud iam workload-identity-pools create github --location=global --project PROJECT_ID
gcloud iam workload-identity-pools providers create-oidc github-main \
  --location=global --workload-identity-pool=github --project PROJECT_ID \
  --issuer-uri="https://token.actions.githubusercontent.com" \
  --attribute-mapping="google.subject=assertion.sub,attribute.repository=assertion.repository,attribute.ref=assertion.ref" \
  --attribute-condition="assertion.repository=='OWNER/REPO' && assertion.ref=='refs/heads/main'"
gcloud iam service-accounts add-iam-policy-binding CI_SERVICE_ACCOUNT_EMAIL --project PROJECT_ID \
  --role=roles/iam.workloadIdentityUser \
  --member="principalSet://iam.googleapis.com/projects/PROJECT_NUMBER/locations/global/workloadIdentityPools/github/attribute.repository/OWNER/REPO"
```

`OWNER/REPO` is the GitHub repository (e.g. `owner/PynapliMVP`). An existing provider gets the
condition with `providers update-oidc ... --attribute-condition=...`. With `environment:` set, the
token's `sub` becomes `repo:OWNER/REPO:environment:staging` (GitHub's documented format; confirm),
so never bind on `sub` with a branch in it; the `ref` claim is still `refs/heads/main`.

## Step 8: deploy the API

```powershell
.\scripts\gcp-cloud-run-deploy.ps1 `
  -ProjectId PROJECT_ID `
  -Region us-central1 `
  -ServiceName pynapli-api `
  -Repository pynapli `
  -ImageName pynapli-api `
  -Environment staging `
  -FirebaseProjectId pynapli `
  -AppCheckProjectNumber 209241465883 `
  -CloudSqlInstance PROJECT_ID:us-central1:pynapli-postgres `
  -DatabaseName pynapli_staging `
  -DatabaseUser pynapli `
  -DatabasePasswordSecret pynapli-staging-db-password `
  -MediaStorageBucket pynapli-staging-media `
  -MediaGcsSigningServiceAccountJsonSecret pynapli-staging-media-signer-json `
  -AdminApiTokenSecret pynapli-staging-admin-api-token `
  -DiscoveryCursorSecretName pynapli-staging-discovery-cursor-secret `
  -ActivityCursorSecretName pynapli-staging-activity-cursor-secret `
  -SwipeDeckTokenSecretName pynapli-staging-swipe-deck-token-secret `
  -ContactBlockEmailKeySecretName pynapli-staging-contact-block-email-key `
  -ContactBlockTargetKeySecretName pynapli-staging-contact-block-target-key `
  -MetInPersonTokenSecretName pynapli-staging-met-in-person-token-secret `
  -AdminRolesSecretName pynapli-staging-admin-roles `
  -AdminMfaSecretsSecretName pynapli-staging-admin-mfa-secrets `
  -PlayStoreAccountIdKeySecretName pynapli-staging-play-store-account-id-key `
  -RedisUrl rediss://MEMORYSTORE_PRIVATE_IP:6378 `
  -RedisPasswordSecretName pynapli-staging-redis-auth `
  -RedisTlsCaCertSecretName pynapli-staging-redis-ca `
  -VpcConnector pynapli-staging-connector `
  -ServiceAccount pynapli-api@PROJECT_ID.iam.gserviceaccount.com
```

Or run the **Deploy Staging API** GitHub workflow.

- The script deploys with `--allow-unauthenticated` because the apps must reach the API over HTTPS;
  Pynapli still enforces app-level auth, object authorization, rate limits and App Check on
  state-changing routes. Use `-RequireIam` only for internal/admin-only services.
- The script uses `--update-env-vars` / `--update-secrets`, which merge into the service's existing
  values. Anything set by hand (console or `gcloud run services update`) survives a redeploy. To remove
  a value, run `gcloud run services update pynapli-api --remove-env-vars=NAME` (or `--remove-secrets`)
  yourself; dropping it from the script no longer removes it.
- Verify `/health` and `/health/deep` both return `200`, and that the logs show Flyway migrations
  applied at startup. `/health/deep` reports only `ok`/`degraded` per dependency; the failure detail is
  in the server logs.
- **CORS:** non-local environments allow `https://app.pynapli.com` by default.
  `PYNAPLI_CORS_ALLOWED_ORIGINS` **replaces** the default, so include that origin when you set it.
  Startup rejects any entry that is not `scheme://host[:port]`, and in staging/prod any entry that is
  not `https`, contains a wildcard, or is a loopback host. An empty list is allowed (mobile-only).

### Config pre-flight (read before the first deploy)

The server **refuses to start** on unsafe staging/prod config and names the problem (issue codes such
as `ADMIN_API_TOKEN_REQUIRED`, `GCS_MEDIA_STORAGE_REQUIRED`, `APP_CHECK_ENFORCEMENT_REQUIRED`). Every
variable it reads is in `.env.example`, which is the source of truth.

Silent defaults to set on purpose:

- [ ] `PYNAPLI_ACTIVITY_RETENTION_ENABLED` defaults ON for local and OFF elsewhere. Unset on
  staging/prod, the activity table grows without bound. Set `true`.
- [ ] `PYNAPLI_MEDIA_MODERATION_PROVIDER` defaults to `cloud_vision` on staging/prod (photo
  pre-screening). Enable the Cloud Vision API with billing first (docs/PATH_TO_TESTERS.md A9), or
  every new photo waits for a person. Production refuses `manual` unless
  `PYNAPLI_MEDIA_MODERATION_ALLOW_MANUAL_IN_PRODUCTION=true`. The startup log line shows
  `moderation=...`.
- [ ] `PYNAPLI_DATABASE_MAX_POOL_SIZE` / `PYNAPLI_DATABASE_MIN_IDLE`: instance count multiplies
  connections against the Cloud SQL limit.

Rejected in staging and production: `PYNAPLI_API_PROFILING_ENABLED=true` (SEC-2), missing admin
MFA or roles (see "Admin MFA and roles" above), and Redis without TLS, AUTH or its CA certificate
(SEC-6, step 4). `PYNAPLI_REDIS_RATE_LIMIT_TIMEOUT_MS` (default 500) bounds each rate-limit wait on
Redis; past it the per-IP sign-in limits are answered in-process on that replica.

Rejected outright in production: `PYNAPLI_DEV_STORE_PURCHASES_ENABLED`,
`PYNAPLI_PLAY_STORE_SANDBOX_ENABLED`, `PYNAPLI_MEDIA_DEV_AUTO_APPROVE_UPLOADS`,
`PYNAPLI_DEV_SIGNUP_SHORTCUTS_ENABLED`, and `PYNAPLI_MEDIA_MODERATION_PROVIDER=manual` without
`PYNAPLI_MEDIA_MODERATION_ALLOW_MANUAL_IN_PRODUCTION=true`.

Email: with no email provider wired, nobody can create an account (sign-up answers
`503 SIGNUP_UNAVAILABLE`) or reset a password. See docs/PATH_TO_TESTERS.md step A6.

### Media CDN (optional, not provisioned yet)

Photos are delivered as 15-minute GCS V4 signed URLs by default (`PYNAPLI_MEDIA_DELIVERY_PROVIDER=signed_gcs`).
Cloud CDN on `media.pynapli.com` is optional and **does not exist until someone provisions it**; leave
the default until then. When provisioned, only the two public renditions (`v1-thumb-480.jpg`,
`v1-card-1080.jpg`) use the CDN. Originals, private albums, chat photos and selfies stay on direct GCS
signed URLs. Full setup, smoke check, costs and rollback: [infra/cdn/README.md](../cdn/README.md).

The deploy script takes these optional parameters (all three CDN values are required with `cdn`, else it
throws before calling `gcloud`):

| Parameter | Env var / secret it sets | Example |
|---|---|---|
| `-MediaDeliveryProvider` | `PYNAPLI_MEDIA_DELIVERY_PROVIDER` (`signed_gcs` default, or `cdn`) | `cdn` |
| `-MediaCdnBaseUrl` | `PYNAPLI_MEDIA_CDN_BASE_URL` | `https://media.pynapli.com` |
| `-MediaCdnSigningKeyName` | `PYNAPLI_MEDIA_CDN_SIGNING_KEY_NAME` | `pynapli-media-key-1` |
| `-MediaCdnSigningKeySecret` | secret `PYNAPLI_MEDIA_CDN_SIGNING_KEY_BASE64URL` | `pynapli-media-cdn-signing-key` |

Because the script merges (`--update-env-vars`), redeploying with `-MediaDeliveryProvider signed_gcs`
(or omitting it) writes `signed_gcs` back and is the rollback. The CDN key name and base URL remain
set but unused.

## Step 9: cost controls (do not skip)

- [ ] Console → Billing → Budgets & alerts: monthly budget with 50/90/100% email alerts.
- [ ] Cloud SQL not oversized; log retention capped.

## Step 10: domain, PWA, site

- [ ] Map **`api.pynapli.com`** to the Cloud Run service (Cloud Run → Manage custom domains, or a load
  balancer). TLS is provisioned for you. **Client IP (SEC-6):** per-IP sign-in limits trust
  `PYNAPLI_TRUSTED_PROXY_HOPS` entries from the end of X-Forwarded-For (default 1, right for Cloud Run
  alone and for domain mapping). With an external HTTPS load balancer in front, set it to 2 **and**
  redeploy with `--ingress=internal-and-cloud-load-balancing`; with 2 and open ingress, callers of the
  `*.run.app` URL could choose their own address. Confirm the hop count against Google's load balancer
  docs for the topology you pick.
- [ ] PWA: leave `window.__PYNAPLI_API_BASE__ = null` (uses `api.pynapli.com`) or set the API URL;
  build `webApp/build/dist/wasmJs/productionExecutable`; deploy to **`app.pynapli.com`** (a second
  Firebase Hosting site, SPA rewrite to `index.html`). Give that site the response headers in
  [WEB_PWA_GAMEPLAN.md](../../docs/WEB_PWA_GAMEPLAN.md) ("Response headers for app.pynapli.com"):
  its CSP allows the Google / Apple sign-in scripts, and its COOP must be `same-origin-allow-popups`.
- [ ] Site: `firebase deploy --only hosting` for **`pynapli.com`** (`web/dist`; see
  [web/HOSTING.md](../../web/HOSTING.md)).

## Step 11: push and App Check

- [ ] **FCM:** `PYNAPLI_NOTIFICATION_PUSH_PROVIDER=firebase`, `PYNAPLI_NOTIFICATION_DISPATCH_ENABLED=true`,
  `PYNAPLI_FIREBASE_PROJECT_ID=pynapli`. Verify a `SENT` count in
  `GET /v1/admin/metrics/notifications` (admin-token gated).
- [ ] **App Check:** register the app in Firebase, allowlist debug tokens for QA, then set
  `PYNAPLI_APP_CHECK_ENFORCED=true` and `PYNAPLI_APP_CHECK_PROJECT_NUMBER=209241465883`. Validate on
  staging before prod.

## Before real users (production)

A separate prod project and DB, automated backups, a rollback procedure, branch protection, billing
alerts, final Privacy/Terms (currently DRAFT), and GeoNames attribution in-app
([docs/THIRD_PARTY_DATA.md](../../docs/THIRD_PARTY_DATA.md)).

## Official references

- Cloud Run container deployment: https://docs.cloud.google.com/run/docs/deploying
- Artifact Registry Docker images: https://docs.cloud.google.com/artifact-registry/docs/docker/store-docker-container-images
- Cloud Run to Cloud SQL PostgreSQL: https://docs.cloud.google.com/sql/docs/postgres/connect-run
- Cloud SQL Java PostgreSQL connector: https://github.com/GoogleCloudPlatform/cloud-sql-jdbc-socket-factory/blob/main/docs/jdbc.md
- Cloud Run to Memorystore Redis: https://docs.cloud.google.com/memorystore/docs/redis/connect-redis-instance-cloud-run
