<#
Smoke check for the optional Cloud CDN media path (infra/cdn/README.md). PowerShell 7.

Get the two URLs from a staging API response while the server runs with PYNAPLI_MEDIA_DELIVERY_PROVIDER=cdn:
  -CdnThumbnailUrl  a public rendition URL, e.g. a Grid card's `thumbnailUrl` (GET /v1/discovery/... with a
                    staging access token). It must point at media.pynapli.com and carry Expires, KeyName, Signature.
  -PrivatePhotoUrl  a private photo URL, e.g. a private album photo `contentUrl` or a chat `mediaUrl`.
                    It must stay on storage.googleapis.com (direct GCS V4 signed URL).
Signed URLs last 15 minutes: fetch both just before running. Full URLs are never printed (host + path only).
Exit code 1 if any check fails.
#>
param(
    [Parameter(Mandatory)][string]$CdnThumbnailUrl,
    [Parameter(Mandatory)][string]$PrivatePhotoUrl,
    [string]$CdnHost = 'media.pynapli.com'
)

$script:failed = $false
function Report([bool]$ok, [string]$name, [string]$detail = '') {
    if (-not $ok) { $script:failed = $true }
    Write-Host ("{0} {1} {2}" -f ($(if ($ok) { 'PASS' } else { 'FAIL' })), $name, $detail)
}
function Get-Http([string]$url) {
    Invoke-WebRequest -Uri $url -Method Get -MaximumRedirection 0 -SkipHttpErrorCheck -TimeoutSec 30
}
function Header($r, [string]$name) { ($r.Headers[$name] | Select-Object -First 1) }

$cdn = [Uri]$CdnThumbnailUrl
$priv = [Uri]$PrivatePhotoUrl
$uuidRe = '[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}'

# 1. CDN URL shape: right host, only a public rendition path.
$m = [regex]::Match($cdn.AbsolutePath, "^/media/($uuidRe)/v1-(thumb-480|card-1080)\.jpg$")
Report ($cdn.Host -eq $CdnHost -and $m.Success) '1 CDN url host and rendition path' "$($cdn.Host)$($cdn.AbsolutePath)"
$assetId = if ($m.Success) { $m.Groups[1].Value } else { '00000000-0000-0000-0000-000000000000' }
$base = "https://$($cdn.Host)$($cdn.AbsolutePath)"

# 2. Unsigned (query stripped) must be refused.
$r = Get-Http $base
Report ([int]$r.StatusCode -ge 400 -and [int]$r.StatusCode -lt 500) '2 unsigned thumbnail refused' "status $([int]$r.StatusCode)"

# 3. Tampered signature and expired timestamp must be refused.
$q = [System.Web.HttpUtility]::ParseQueryString($cdn.Query)
$sig = $q['Signature']
$q['Signature'] = if ($sig) { $sig.Substring(0, $sig.Length - 1) + $(if ($sig.EndsWith('A')) { 'B' } else { 'A' }) } else { 'x' }
$r = Get-Http "${base}?$($q.ToString())"
Report ([int]$r.StatusCode -ge 400 -and [int]$r.StatusCode -lt 500) '3a altered Signature refused' "status $([int]$r.StatusCode)"
$q = [System.Web.HttpUtility]::ParseQueryString($cdn.Query)
$q['Expires'] = '1000000000'
$r = Get-Http "${base}?$($q.ToString())"
Report ([int]$r.StatusCode -ge 400 -and [int]$r.StatusCode -lt 500) '3b past Expires with old signature refused' "status $([int]$r.StatusCode)"

# 4. Valid URL twice: both 200, second served from cache. Cloud CDN adds an Age header on cache hits.
$first = Get-Http $CdnThumbnailUrl
Start-Sleep -Seconds 2
$second = Get-Http $CdnThumbnailUrl
$age = Header $second 'Age'
$cc = Header $second 'Cache-Control'
Report ([int]$first.StatusCode -eq 200 -and [int]$second.StatusCode -eq 200) '4a signed thumbnail returns 200 twice' "status $([int]$first.StatusCode)/$([int]$second.StatusCode)"
Report ($age -and [int]$age -gt 0) '4b second request is a cache hit (Age > 0)' "Age=$age X-Cache=$(Header $second 'X-Cache')"
Report ($cc -and $cc.StartsWith('public')) '4c thumbnail Cache-Control is public' "Cache-Control=$cc"

# 5. Unsigned paths on the CDN host (upload route, the original, private copies) must be refused.
foreach ($p in @('/uploads/00000000-0000-0000-0000-000000000000', "/media/$assetId", "/media/$assetId/v1-private-1080.jpg", "/media/$assetId/v1-private-thumb-480.jpg")) {
    $r = Get-Http "https://$CdnHost$p"
    Report ([int]$r.StatusCode -ge 400 -and [int]$r.StatusCode -lt 500) '5 unsigned non-rendition refused' "$p status $([int]$r.StatusCode)"
}

# 6. Private photo: direct GCS, never the CDN host, never cached.
$r = Get-Http $PrivatePhotoUrl
$cc = Header $r 'Cache-Control'
$age = Header $r 'Age'
Report ($priv.Host -ne $CdnHost -and $priv.Host -eq 'storage.googleapis.com') '6a private photo host is storage.googleapis.com' "$($priv.Host)$($priv.AbsolutePath)"
Report ([int]$r.StatusCode -eq 200) '6b private photo returns 200' "status $([int]$r.StatusCode)"
Report ($cc -eq 'private, no-store') '6c private photo Cache-Control is private, no-store' "Cache-Control=$cc"
Report (-not $age) '6d private photo has no Age header' "Age=$age"

if ($script:failed) { Write-Host 'media-cdn-smoke: FAILED'; exit 1 }
Write-Host 'media-cdn-smoke: all checks passed'
