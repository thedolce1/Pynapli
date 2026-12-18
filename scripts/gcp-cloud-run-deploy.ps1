param(
    [Parameter(Mandatory = $true)]
    [string]$ProjectId,
    [string]$Region = "us-central1",
    [string]$ServiceName = "pynapli-api",
    [string]$Repository = "pynapli",
    [string]$ImageName = "pynapli-api",
    [string]$Tag = "",
    [string]$ImageRef = "",
    [string]$Environment = "staging",
    [string]$FirebaseProjectId = "",
    [string]$AppCheckProjectNumber = "",
    [string]$CloudSqlInstance = "",
    [string]$DatabaseName = "pynapli_staging",
    [string]$DatabaseUser = "pynapli",
    [string]$DatabasePasswordSecret = "",
    [string]$MediaStorageBucket = "",
    [string]$MediaGcsSigningServiceAccountJsonSecret = "",
    [string]$AdminApiTokenSecret = "",
    [string]$DiscoveryCursorSecretName = "",
    [string]$ActivityCursorSecretName = "",
    [string]$SwipeDeckTokenSecretName = "",
    [string]$ContactBlockEmailKeySecretName = "",
    [string]$ContactBlockTargetKeySecretName = "",
    [string]$MetInPersonTokenSecretName = "",
    # SEC-2: admin step-up MFA. Each names a Secret Manager secret: the roles secret holds
    # "actor:senior,actor:operator", the MFA secret holds "actor:BASE32SECRET,..." (one TOTP secret per
    # actor). Production-like servers refuse to boot without both (and PYNAPLI_ADMIN_MFA_ENFORCED=true).
    [string]$AdminRolesSecretName = "",
    [string]$AdminMfaSecretsSecretName = "",
    # SEC-4: the HMAC key behind Play obfuscatedAccountIds. Production-like servers refuse to boot without
    # it (PLAY_STORE_ACCOUNT_ID_KEY_REQUIRED). Never rotate: stored purchases are bound to ids derived from it.
    [string]$PlayStoreAccountIdKeySecretName = "",
    # SEC-6: rediss://HOST:PORT with no password in it (production-like servers refuse plain redis:// and
    # an inline password). The Memorystore AUTH string and its server CA certificate come from Secret
    # Manager: PYNAPLI_REDIS_PASSWORD and PYNAPLI_REDIS_TLS_CA_CERT.
    [string]$RedisUrl = "",
    [string]$RedisPasswordSecretName = "",
    [string]$RedisTlsCaCertSecretName = "",
    # Optional Cloud CDN for the two public photo renditions (infra/cdn/README.md). Default signed_gcs leaves
    # delivery as direct GCS V4 signed URLs. With cdn, all three CDN values are required: the base URL
    # (https://media.pynapli.com), the signing key name, and a Secret Manager secret holding the base64url key.
    [ValidateSet("signed_gcs", "cdn")]
    [string]$MediaDeliveryProvider = "signed_gcs",
    [string]$MediaCdnBaseUrl = "",
    [string]$MediaCdnSigningKeyName = "",
    [string]$MediaCdnSigningKeySecret = "",
    [string]$VpcConnector = "",
    [string]$ServiceAccount = "",
    [int]$MinInstances = 0,
    [int]$MaxInstances = 5,
    [string]$Memory = "1Gi",
    [string]$Cpu = "1",
    [switch]$RequireIam
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($ImageRef)) {
    if ([string]::IsNullOrWhiteSpace($Tag)) {
        $Tag = (& git rev-parse --short HEAD).Trim()
        if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($Tag)) {
            throw "Could not resolve git short SHA for the image tag. Pass -Tag or -ImageRef explicitly."
        }
    }
    $ImageRef = "$Region-docker.pkg.dev/$ProjectId/$Repository/$ImageName`:$Tag"
}

$productionLike = $Environment -in @("staging", "prod", "production")
if ($productionLike) {
    $requiredValues = @{
        FirebaseProjectId = $FirebaseProjectId
        AppCheckProjectNumber = $AppCheckProjectNumber
        DatabasePasswordSecret = $DatabasePasswordSecret
        MediaStorageBucket = $MediaStorageBucket
        MediaGcsSigningServiceAccountJsonSecret = $MediaGcsSigningServiceAccountJsonSecret
        AdminApiTokenSecret = $AdminApiTokenSecret
        DiscoveryCursorSecretName = $DiscoveryCursorSecretName
        ActivityCursorSecretName = $ActivityCursorSecretName
        SwipeDeckTokenSecretName = $SwipeDeckTokenSecretName
        ContactBlockEmailKeySecretName = $ContactBlockEmailKeySecretName
        ContactBlockTargetKeySecretName = $ContactBlockTargetKeySecretName
        MetInPersonTokenSecretName = $MetInPersonTokenSecretName
        AdminRolesSecretName = $AdminRolesSecretName
        AdminMfaSecretsSecretName = $AdminMfaSecretsSecretName
        PlayStoreAccountIdKeySecretName = $PlayStoreAccountIdKeySecretName
        RedisUrl = $RedisUrl
        RedisPasswordSecretName = $RedisPasswordSecretName
        # Memorystore's server CA is not in the JVM trust store; the server refuses to boot without it.
        RedisTlsCaCertSecretName = $RedisTlsCaCertSecretName
        ServiceAccount = $ServiceAccount
    }
    $missing = @($requiredValues.GetEnumerator() | Where-Object { [string]::IsNullOrWhiteSpace([string]$_.Value) } | ForEach-Object { $_.Key })
    if ($missing.Count -gt 0) {
        throw "Missing required production-like deployment values: $($missing -join ', ')."
    }
    if (-not $RedisUrl.Trim().ToLowerInvariant().StartsWith("rediss://")) {
        throw "RedisUrl must be rediss:// (TLS) for $Environment; the server refuses plain redis:// (REDIS_TLS_REQUIRED)."
    }
}

# SEC-6 (#52): the API runs as a least-privilege account (infra/cloud-run/README.md step 7), never as the
# Firebase Admin SDK account, whose project-wide Firebase rights a server compromise would inherit, nor as
# the default Compute Engine or App Engine account (SEC-6 review), which often hold project Editor.
if ($ServiceAccount -match 'firebase-adminsdk|-compute@developer\.gserviceaccount\.com$|@appspot\.gserviceaccount\.com$') {
    throw "Refusing to run Cloud Run as a broad default or Firebase Admin SDK service account ($ServiceAccount). Use the pynapli-api runtime account."
}

if ($MediaDeliveryProvider -eq "cdn") {
    $cdnValues = @{
        MediaCdnBaseUrl = $MediaCdnBaseUrl
        MediaCdnSigningKeyName = $MediaCdnSigningKeyName
        MediaCdnSigningKeySecret = $MediaCdnSigningKeySecret
    }
    $cdnMissing = @($cdnValues.GetEnumerator() | Where-Object { [string]::IsNullOrWhiteSpace([string]$_.Value) } | ForEach-Object { $_.Key })
    if ($cdnMissing.Count -gt 0) {
        throw "MediaDeliveryProvider cdn requires: $($cdnMissing -join ', ')."
    }
}

$envVars = @(
    "PYNAPLI_ENV=$Environment",
    "PYNAPLI_SERVER_PORT=8080",
    "PYNAPLI_DATABASE_URL=jdbc:postgresql:///$DatabaseName",
    "PYNAPLI_DATABASE_USER=$DatabaseUser",
    "PYNAPLI_MEDIA_STORAGE_PROVIDER=gcs",
    "PYNAPLI_NOTIFICATION_PUSH_PROVIDER=firebase",
    "PYNAPLI_NOTIFICATION_DISPATCH_ENABLED=true",
    "PYNAPLI_ACTIVITY_RETENTION_ENABLED=true",
    "PYNAPLI_MEDIA_CLEANUP_ENABLED=true"
)

if ($productionLike) {
    # SEC-2: staging/production refuse to boot without enforced admin MFA.
    $envVars += "PYNAPLI_ADMIN_MFA_ENFORCED=true"
}

if (-not [string]::IsNullOrWhiteSpace($FirebaseProjectId)) {
    $envVars += "PYNAPLI_FIREBASE_PROJECT_ID=$FirebaseProjectId"
}

if (-not [string]::IsNullOrWhiteSpace($MediaStorageBucket)) {
    $envVars += "PYNAPLI_MEDIA_STORAGE_BUCKET=$MediaStorageBucket"
}

# Always written (--update-env-vars merges), so a redeploy with signed_gcs really rolls a cdn service back.
$envVars += "PYNAPLI_MEDIA_DELIVERY_PROVIDER=$MediaDeliveryProvider"
if ($MediaDeliveryProvider -eq "cdn") {
    $envVars += "PYNAPLI_MEDIA_CDN_BASE_URL=$MediaCdnBaseUrl"
    $envVars += "PYNAPLI_MEDIA_CDN_SIGNING_KEY_NAME=$MediaCdnSigningKeyName"
}

if (-not [string]::IsNullOrWhiteSpace($AppCheckProjectNumber)) {
    $envVars += "PYNAPLI_APP_CHECK_ENFORCED=true"
    $envVars += "PYNAPLI_APP_CHECK_PROJECT_NUMBER=$AppCheckProjectNumber"
}

if (-not [string]::IsNullOrWhiteSpace($CloudSqlInstance)) {
    $envVars += "PYNAPLI_DATABASE_CLOUD_SQL_INSTANCE=$CloudSqlInstance"
    $envVars += "PYNAPLI_DATABASE_CLOUD_SQL_UNIX_SOCKET_PATH=/cloudsql/$CloudSqlInstance"
    $envVars += "PYNAPLI_DATABASE_CLOUD_SQL_REFRESH_STRATEGY=lazy"
}

if (-not [string]::IsNullOrWhiteSpace($RedisUrl)) {
    $envVars += "PYNAPLI_REDIS_URL=$RedisUrl"
}

$secretVars = @()
if (-not [string]::IsNullOrWhiteSpace($DatabasePasswordSecret)) {
    $secretVars += "PYNAPLI_DATABASE_PASSWORD=${DatabasePasswordSecret}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($MediaGcsSigningServiceAccountJsonSecret)) {
    $secretVars += "PYNAPLI_MEDIA_GCS_SIGNING_SA_JSON=${MediaGcsSigningServiceAccountJsonSecret}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($AdminApiTokenSecret)) {
    $secretVars += "PYNAPLI_ADMIN_API_TOKEN=${AdminApiTokenSecret}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($DiscoveryCursorSecretName)) {
    $secretVars += "PYNAPLI_DISCOVERY_CURSOR_SECRET=${DiscoveryCursorSecretName}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($ActivityCursorSecretName)) {
    $secretVars += "PYNAPLI_ACTIVITY_CURSOR_SECRET=${ActivityCursorSecretName}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($SwipeDeckTokenSecretName)) {
    $secretVars += "PYNAPLI_SWIPE_DECK_TOKEN_SECRET=${SwipeDeckTokenSecretName}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($ContactBlockEmailKeySecretName)) {
    $secretVars += "PYNAPLI_CONTACT_BLOCK_EMAIL_KEY=${ContactBlockEmailKeySecretName}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($ContactBlockTargetKeySecretName)) {
    $secretVars += "PYNAPLI_CONTACT_BLOCK_TARGET_KEY=${ContactBlockTargetKeySecretName}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($MetInPersonTokenSecretName)) {
    $secretVars += "PYNAPLI_MET_IN_PERSON_TOKEN_SECRET=${MetInPersonTokenSecretName}:latest"
}
# Secrets, not env vars: both values hold commas, which would break the comma-joined flag below.
if (-not [string]::IsNullOrWhiteSpace($AdminRolesSecretName)) {
    $secretVars += "PYNAPLI_ADMIN_ROLES=${AdminRolesSecretName}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($AdminMfaSecretsSecretName)) {
    $secretVars += "PYNAPLI_ADMIN_MFA_SECRETS=${AdminMfaSecretsSecretName}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($PlayStoreAccountIdKeySecretName)) {
    $secretVars += "PYNAPLI_PLAY_STORE_ACCOUNT_ID_KEY=${PlayStoreAccountIdKeySecretName}:latest"
}
if (-not [string]::IsNullOrWhiteSpace($RedisPasswordSecretName)) {
    $secretVars += "PYNAPLI_REDIS_PASSWORD=${RedisPasswordSecretName}:latest"
}
# A PEM holds no commas, so it is safe in the comma-joined flag; it is a secret only to keep it versioned.
if (-not [string]::IsNullOrWhiteSpace($RedisTlsCaCertSecretName)) {
    $secretVars += "PYNAPLI_REDIS_TLS_CA_CERT=${RedisTlsCaCertSecretName}:latest"
}
# The CDN key value (base64url, no commas) is a secret; the key name is not, and is an env var above.
if ($MediaDeliveryProvider -eq "cdn") {
    $secretVars += "PYNAPLI_MEDIA_CDN_SIGNING_KEY_BASE64URL=${MediaCdnSigningKeySecret}:latest"
}

$deployArgs = @(
    "run",
    "deploy",
    $ServiceName,
    "--project", $ProjectId,
    "--region", $Region,
    "--platform", "managed",
    "--image", $ImageRef,
    "--port", "8080",
    "--execution-environment", "gen2",
    "--cpu", $Cpu,
    "--memory", $Memory,
    "--min-instances", "$MinInstances",
    "--max-instances", "$MaxInstances",
    # SEC-2: --update-* merges into the service's existing values. --set-* would first delete every
    # env var and secret this script doesn't list (metrics token, RTDN token, age-verification callback
    # secret, social keys, anything added in the console), silently on each redeploy. Consequence: to
    # remove a value, run `gcloud run services update --remove-env-vars/--remove-secrets` by hand.
    "--update-env-vars", ($envVars -join ",")
)

if ($RequireIam) {
    $deployArgs += "--no-allow-unauthenticated"
} else {
    $deployArgs += "--allow-unauthenticated"
}

if (-not [string]::IsNullOrWhiteSpace($ServiceAccount)) {
    $deployArgs += @("--service-account", $ServiceAccount)
}

if (-not [string]::IsNullOrWhiteSpace($CloudSqlInstance)) {
    $deployArgs += @("--add-cloudsql-instances", $CloudSqlInstance)
}

if ($secretVars.Count -gt 0) {
    $deployArgs += @("--update-secrets", ($secretVars -join ","))
}

if (-not [string]::IsNullOrWhiteSpace($VpcConnector)) {
    $deployArgs += @("--vpc-connector", $VpcConnector, "--vpc-egress", "private-ranges-only")
}

Write-Host "Deploying $ServiceName to Cloud Run with image $ImageRef..."
& gcloud @deployArgs
if ($LASTEXITCODE -ne 0) {
    throw "gcloud run deploy failed with exit code $LASTEXITCODE."
}
