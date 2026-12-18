# Media CDN (optional): Cloud CDN for public photo renditions

Status: **optional and not provisioned.** Nothing here is required to run Pynapli. The default
delivery path is direct GCS V4 signed URLs (`PYNAPLI_MEDIA_DELIVERY_PROVIDER=signed_gcs`). Do this only
when photo egress or latency justifies the fixed cost (see "Costs").

Replace `PROJECT_ID`, `PROJECT_NUMBER`, `MEDIA_BUCKET` (e.g. `pynapli-staging-media`) first. Run
`gcloud` after `gcloud auth login`, against staging first. The Cloud Run side is in
[../cloud-run/README.md](../cloud-run/README.md).

## What changes, and what never does

With `cdn` on, the server issues Cloud CDN signed URLs on `https://media.pynapli.com` for exactly two
objects per asset: `media/{assetId}/v1-thumb-480.jpg` and `media/{assetId}/v1-card-1080.jpg`.

**Everything else stays on direct GCS V4 signed URLs (`storage.googleapis.com`), never the CDN host:**
originals, private album photos, chat photos and selfies.

Why: Cloud CDN caches the response to any validly signed request regardless of the origin's
`Cache-Control` (even `private, no-store`), for up to `--signed-url-cache-max-age` (default 3600 s).
Once a private photo is cached, anyone holding a still-valid URL for it could be served the cached copy,
and the cached bytes outlive the 15-minute link and any later revocation (album grant removed, photo
deleted, account blocked). The only safe use is content that is public to every viewer anyway.
Public renditions are also stored with `Cache-Control: public, max-age=2592000, immutable`; every other
object has `private, no-store`.

Cloud CDN does **not** block unsigned requests by itself: a cache miss is forwarded to the origin, and the
private bucket rejects it (401/403). So the bucket must stay private (no `allUsers`). The signature is
checked on cache hits too, and the signed parameters are removed before a request reaches the origin.

## Step 0: prerequisites

Cost: free.

```powershell
# Sets Cache-Control metadata on existing objects (public renditions: public, max-age=2592000, immutable;
# everything else: private, no-store). Dry run first, then apply.
.\scripts\gcs-media-cache-backfill.ps1 -Bucket MEDIA_BUCKET
.\scripts\gcs-media-cache-backfill.ps1 -Bucket MEDIA_BUCKET -Apply
```

```bash
gcloud services enable compute.googleapis.com --project PROJECT_ID
```

## Step 1: backend bucket with Cloud CDN

Cost: no charge for the backend bucket itself; cache egress and fill are billed once traffic flows.

```bash
gcloud compute backend-buckets create pynapli-media-backend \
  --gcs-bucket-name=MEDIA_BUCKET --enable-cdn \
  --cache-mode=USE_ORIGIN_HEADERS --signed-url-cache-max-age=2592000 \
  --project PROJECT_ID
```

`USE_ORIGIN_HEADERS` honours the object metadata above. `2592000` (30 days) matches the public
`max-age`. A long value is acceptable only because just public renditions are ever signed for the CDN.

## Step 2: signing key, Secret Manager, runtime access

Cost: Secret Manager, pennies per month.

```bash
# bash: 16 random bytes, base64url (what Cloud CDN and the server expect)
head -c 16 /dev/urandom | base64 | tr +/ -_ | tr -d '=\n' > cdn-key.txt
```

```powershell
# PowerShell 7 equivalent
$b = [byte[]]::new(16); [Security.Cryptography.RandomNumberGenerator]::Fill($b)
[Convert]::ToBase64String($b).TrimEnd('=').Replace('+','-').Replace('/','_') | Set-Content -NoNewline cdn-key.txt
```

```bash
gcloud compute backend-buckets add-signed-url-key pynapli-media-backend \
  --key-name pynapli-media-key-1 --key-file cdn-key.txt --project PROJECT_ID

gcloud secrets create pynapli-media-cdn-signing-key --data-file=cdn-key.txt --project PROJECT_ID
gcloud secrets add-iam-policy-binding pynapli-media-cdn-signing-key --project PROJECT_ID \
  --member="serviceAccount:pynapli-api@PROJECT_ID.iam.gserviceaccount.com" \
  --role=roles/secretmanager.secretAccessor
```

Then delete `cdn-key.txt` from disk. The key name (`pynapli-media-key-1`) is not secret and goes in
an env var; the key value lives only in the secret. A backend bucket takes up to 3 keys (used for rotation).

## Step 3: cache fill service account, bucket stays private

Cost: free. Add the key (step 2) **first**: Google creates the cache-fill account when the first signed URL
key is added to a backend bucket.

```bash
gcloud storage buckets add-iam-policy-binding gs://MEDIA_BUCKET --project PROJECT_ID \
  --member="serviceAccount:service-PROJECT_NUMBER@cloud-cdn-fill.iam.gserviceaccount.com" \
  --role=roles/storage.objectViewer \
  --condition='title=public-renditions-only,expression=resource.name.startsWith("projects/_/buckets/MEDIA_BUCKET/objects/media/") && (resource.name.endsWith("/v1-thumb-480.jpg") || resource.name.endsWith("/v1-card-1080.jpg"))'

# Verify: no allUsers / allAuthenticatedUsers, and public access prevention is enforced.
gcloud storage buckets get-iam-policy gs://MEDIA_BUCKET --project PROJECT_ID
gcloud storage buckets describe gs://MEDIA_BUCKET --project PROJECT_ID \
  --format='value(public_access_prevention)'   # expect: enforced
```

The condition is defence in depth: the server already refuses to CDN-sign anything but the Grid
thumbnail and card, and the condition means the CDN could not fetch an original or a private copy even
if that ever broke. IAM conditions on a bucket need uniform bucket-level access (`gcloud storage buckets
update gs://MEDIA_BUCKET --uniform-bucket-level-access`); check the expression against the official IAM
Conditions docs for Cloud Storage (`resource.name` format) before running it.

If a domain-restricted-sharing org policy blocks the binding, it needs an exception for that account
(founder/org admin). Without the grant, cache misses fail.

## Step 4: load balancer, certificate, DNS

Cost: the global forwarding rule is the fixed monthly cost (see "Costs"). This is the step that starts billing.

```bash
gcloud compute addresses create pynapli-media-ip --global --project PROJECT_ID
gcloud compute addresses describe pynapli-media-ip --global --project PROJECT_ID --format='value(address)'

gcloud compute url-maps create pynapli-media-map \
  --default-backend-bucket=pynapli-media-backend --project PROJECT_ID
gcloud compute ssl-certificates create pynapli-media-cert \
  --domains=media.pynapli.com --global --project PROJECT_ID
gcloud compute target-https-proxies create pynapli-media-proxy \
  --url-map=pynapli-media-map --ssl-certificates=pynapli-media-cert --project PROJECT_ID
gcloud compute forwarding-rules create pynapli-media-https \
  --global --target-https-proxy=pynapli-media-proxy --address=pynapli-media-ip --ports=443 \
  --load-balancing-scheme=EXTERNAL_MANAGED --project PROJECT_ID
```

DNS: create an `A` record `media.pynapli.com` -> the address printed above. The managed certificate only
becomes `ACTIVE` after DNS resolves to that IP (can take up to an hour or more):

```bash
gcloud compute ssl-certificates describe pynapli-media-cert --global --project PROJECT_ID \
  --format='value(managed.status,managed.domainStatus)'
```

No HTTP-to-HTTPS redirect is set up: that would need a second forwarding rule, and the server only
ever issues `https://` URLs. (Confirm `--load-balancing-scheme=EXTERNAL_MANAGED` against the current
`gcloud` reference; the classic scheme also works with backend buckets.)

## Step 5: staging, smoke check, then production

Cost: free.

```powershell
.\scripts\gcp-cloud-run-deploy.ps1 ... (the usual staging arguments) `
  -MediaDeliveryProvider cdn `
  -MediaCdnBaseUrl https://media.pynapli.com `
  -MediaCdnSigningKeyName pynapli-media-key-1 `
  -MediaCdnSigningKeySecret pynapli-media-cdn-signing-key
```

Or on an existing service without redeploying the image:

```bash
gcloud run services update pynapli-api --region us-central1 --project PROJECT_ID \
  --update-env-vars PYNAPLI_MEDIA_DELIVERY_PROVIDER=cdn,PYNAPLI_MEDIA_CDN_BASE_URL=https://media.pynapli.com,PYNAPLI_MEDIA_CDN_SIGNING_KEY_NAME=pynapli-media-key-1 \
  --update-secrets PYNAPLI_MEDIA_CDN_SIGNING_KEY_BASE64URL=pynapli-media-cdn-signing-key:latest
```

The server refuses to start with `cdn` and a missing base URL, key name or key. Then, with a staging
token, take one Grid card `thumbnailUrl` and one private album/chat photo URL from the API and run:

```powershell
.\scripts\media-cdn-smoke.ps1 -CdnThumbnailUrl '<signed thumbnailUrl>' -PrivatePhotoUrl '<signed private photo url>'
```

Fix every FAIL before production. Production is the same steps with its own bucket, backend bucket, key and
secret (separate project per the Cloud Run README).

## Step 6: budget alert

Cost: free. Do this before step 4 goes live.

```bash
gcloud billing budgets create --billing-account=BILLING_ACCOUNT_ID \
  --display-name="pynapli media cdn" --budget-amount=30USD \
  --threshold-rule=percent=0.5 --threshold-rule=percent=0.9 --threshold-rule=percent=1.0 \
  --filter-projects=projects/PROJECT_ID \
  --filter-services=services/CLOUD_CDN_SERVICE_ID --filter-services=services/CLOUD_LB_SERVICE_ID
```

The service ids are not guessed here: find the ids for "Cloud CDN" and for "Networking" (load balancing is
billed under Compute Engine networking) in Console -> Billing -> Budgets & alerts -> Create budget -> Services,
or `gcloud billing services list`. Simplest fallback: a project-wide budget with the 50/90/100% alerts.

## Costs

Check current prices on the official pages before committing: https://cloud.google.com/cdn/pricing and
https://cloud.google.com/vpc/network-pricing#lb. The founder's estimate is about US$18 per month for one
global forwarding rule (unverified, confirm on the page), plus per-GB cache egress and cache fill, plus
Secret Manager pennies. Direct GCS signed URLs have no fixed cost, only normal storage egress. At beta
size the fixed forwarding-rule fee is likely larger than any egress saved, so this is not worth turning on
until real photo traffic makes it so.

## Rollback

One env var. Set `PYNAPLI_MEDIA_DELIVERY_PROVIDER=signed_gcs` on the service (new revision, or redeploy
with `-MediaDeliveryProvider signed_gcs`). Delivery returns exactly to direct GCS signed URLs. URLs
already handed out expire within 15 minutes; CDN URLs keep working until then if the CDN stays up.

```bash
gcloud run services update pynapli-api --region us-central1 --project PROJECT_ID \
  --update-env-vars PYNAPLI_MEDIA_DELIVERY_PROVIDER=signed_gcs
```

The CDN resources can stay idle (the forwarding rule still bills) or be deleted in reverse order:

```bash
gcloud compute forwarding-rules delete pynapli-media-https --global --project PROJECT_ID
gcloud compute target-https-proxies delete pynapli-media-proxy --project PROJECT_ID
gcloud compute ssl-certificates delete pynapli-media-cert --global --project PROJECT_ID
gcloud compute url-maps delete pynapli-media-map --project PROJECT_ID
gcloud compute addresses delete pynapli-media-ip --global --project PROJECT_ID
gcloud compute backend-buckets delete pynapli-media-backend --project PROJECT_ID
# then remove the media.pynapli.com DNS record, and optionally the secret and the cdn-fill bucket grant
```

## Key rotation

1. Make a new key (step 2) and add it: `add-signed-url-key ... --key-name pynapli-media-key-2 --key-file NEW.txt`
   (max 3 keys per backend bucket).
2. Add a new version to `pynapli-media-cdn-signing-key` and set `PYNAPLI_MEDIA_CDN_SIGNING_KEY_NAME=pynapli-media-key-2`
   (the name and the secret version must change together, in one deploy).
3. After the new revision serves all traffic, wait at least 15 minutes: every URL signed with the old key
   has expired by then. The signature is checked on cache hits too, so cached content does not keep the old
   key alive, and the cache max age does not need to pass.
4. `gcloud compute backend-buckets delete-signed-url-key pynapli-media-backend --key-name pynapli-media-key-1`.

## What the smoke check proves

`scripts/media-cdn-smoke.ps1` proves, against the real staging stack:

- The server hands out CDN URLs only on `media.pynapli.com` and only for the two public rendition paths.
- The CDN refuses the same URL unsigned, with a tampered signature, and with a past `Expires`.
- A valid URL returns 200 and a repeat request is a cache hit (`Age` header), with a `public` `Cache-Control`.
- Unsigned requests for the upload route and for an original through the CDN host are refused.
- A private photo URL stays on `storage.googleapis.com`, is `private, no-store`, and is never served from a cache.

It does not prove cost, certificate renewal, or that the cache-fill grant survives an org-policy change.
It checks one asset; run it again after any change to the bucket, backend bucket or key.
