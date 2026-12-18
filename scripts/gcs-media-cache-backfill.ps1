#!/usr/bin/env pwsh
<#
.SYNOPSIS
  Sets the Cache-Control metadata of objects already in the media bucket to what the server now
  writes (server/.../media/MediaCachePolicy.kt).

.DESCRIPTION
  Rule (keep in step with MediaCachePolicy.forObjectKey):
    media/{lowercase-uuid}/v1-thumb-480.jpg and media/{lowercase-uuid}/v1-card-1080.jpg
      -> "public, max-age=2592000, immutable"
    every other object under media/ (originals, private album and chat photos, selfies, videos,
    anything unrecognised) -> "private, no-store"

  Lists gs://BUCKET/media/** and prints each object whose Cache-Control differs from the target
  ("name: current -> target") plus a summary. Dry run by default: nothing changes. With -Apply it runs
  `gcloud storage objects update --cache-control` per differing object: metadata only, never bytes.
  Never touches anything outside media/ (uploads/ and account-exports/ included). Prints object names,
  which are random asset ids; run it from a trusted terminal, not CI logs.

.EXAMPLE
  ./scripts/gcs-media-cache-backfill.ps1 -Bucket pynapli-prod-media          # dry run
  ./scripts/gcs-media-cache-backfill.ps1 -Bucket pynapli-prod-media -Apply   # change metadata
#>
param(
    [Parameter(Mandatory = $true)][string]$Bucket,
    [switch]$Apply
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$PublicRendition = 'public, max-age=2592000, immutable'
$Private = 'private, no-store'
# Case-sensitive, whole-string match (-cmatch with \A...\z), lowercase UUID only: same as the server.
$PublicKey = '\Amedia/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/(v1-thumb-480|v1-card-1080)\.jpg\z'

if ($Bucket -notmatch '\A[a-z0-9][a-z0-9._-]*\z') { throw "Not a bucket name: $Bucket" }

$json = gcloud storage objects list "gs://$Bucket/media/**" --format=json
if ($LASTEXITCODE -ne 0) { throw "gcloud storage objects list failed (exit $LASTEXITCODE)" }
$objects = @(($json -join "`n") | ConvertFrom-Json)

$checked = 0; $changes = 0; $failed = 0
foreach ($object in $objects) {
    $name = [string]$object.name
    if (-not $name.StartsWith('media/', [System.StringComparison]::Ordinal)) { continue }
    $checked++
    # gcloud standardises the field to cache_control; the raw API spelling is cacheControl.
    $current = $null
    foreach ($field in 'cache_control', 'cacheControl') {
        if ($object.PSObject.Properties[$field]) { $current = [string]$object.$field; break }
    }
    $target = if ($name -cmatch $PublicKey) { $PublicRendition } else { $Private }
    if ($current -ceq $target) { continue }
    $changes++
    $shown = if ([string]::IsNullOrEmpty($current)) { '(none)' } else { $current }
    Write-Output "${name}: $shown -> $target"
    if ($Apply) {
        gcloud storage objects update "gs://$Bucket/$name" "--cache-control=$target" | Out-Null
        if ($LASTEXITCODE -ne 0) { $failed++; Write-Warning "update failed for $name (exit $LASTEXITCODE)" }
    }
}

$mode = if ($Apply) { 'applied' } else { 'dry run, nothing changed' }
Write-Output "Checked $checked objects under media/: $changes to change ($mode), $failed failed."
if ($failed -gt 0) { exit 1 }
