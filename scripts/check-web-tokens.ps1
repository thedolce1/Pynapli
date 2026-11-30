
# Token drift guard: the marketing site mirrors the app design language by hand
# (web/src/styles/global.css vars vs composeApp PynapliColors.kt). This check fails
# when a load-bearing hex diverges, so a palette change can't silently fork the brand.
# Canonical source: docs/DESIGN_SPEC.md → PynapliColors.kt (dark palette).

$ErrorActionPreference = "Stop"

$kotlinPath = "composeApp/src/commonMain/kotlin/com/pynapli/app/design/PynapliColors.kt"
$cssPath = "web/src/styles/global.css"

# css var -> Kotlin token (dark palette; the FIRST occurrence of each name wins,
# which is the dark object at the top of PynapliColors.kt).
$mapping = [ordered]@{
    "--bg"              = "Black"
    "--surface"         = "Surface"
    "--surface-raised"  = "SurfaceRaised"
    "--surface-pressed" = "SurfacePressed"
    "--border"          = "Border"
    "--border-soft"     = "BorderSoft"
    "--text"            = "TextPrimary"
    "--text-2"          = "TextSecondary"
    "--text-3"          = "TextTertiary"
    "--gold"            = "Accent"
    "--online"          = "Success"
    "--danger"          = "Danger"
    "--info"            = "Info"
}

$kotlin = Get-Content $kotlinPath -Raw
$css = Get-Content $cssPath -Raw

$failures = @()

foreach ($cssVar in $mapping.Keys) {
    $kotlinName = $mapping[$cssVar]

    $kotlinMatch = [regex]::Match($kotlin, "val $kotlinName = Color\(0x[0-9A-Fa-f]{2}([0-9A-Fa-f]{6})\)")
    if (-not $kotlinMatch.Success) {
        $failures += "Kotlin token '$kotlinName' not found in PynapliColors.kt (renamed? update scripts/check-web-tokens.ps1)"
        continue
    }
    $kotlinHex = $kotlinMatch.Groups[1].Value.ToLowerInvariant()

    $cssMatch = [regex]::Match($css, [regex]::Escape($cssVar) + ":\s*#([0-9A-Fa-f]{6})\b")
    if (-not $cssMatch.Success) {
        $failures += "CSS var '$cssVar' not found in global.css (renamed? update scripts/check-web-tokens.ps1)"
        continue
    }
    $cssHex = $cssMatch.Groups[1].Value.ToLowerInvariant()

    if ($kotlinHex -ne $cssHex) {
        $failures += "$cssVar (#$cssHex) != PynapliColors.$kotlinName (#$kotlinHex)"
    }
}

if ($failures.Count -gt 0) {
    Write-Host "Web token drift detected — the marketing site palette no longer matches the app:" -ForegroundColor Red
    $failures | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
    Write-Host "Fix web/src/styles/global.css (or the mapping in this script if a token was deliberately renamed)."
    exit 1
}

Write-Host "Web tokens in sync: $($mapping.Count) site vars match PynapliColors."

# G3-F: the vendored map libraries (MapLibre GL JS CSP build, pmtiles) must stay byte-for-byte the npm
# releases they were extracted from after checking the registry's integrity hashes. Any edit, an
# unlisted file, or a missing one fails. To upgrade: extract the new release, verify it against the
# registry's dist.integrity, and regenerate webApp/vendor-maplibre.sha256 (sha256sum format).
$vendorDir = "webApp/src/wasmJsMain/resources/vendor/maplibre"
$sumsPath = "webApp/vendor-maplibre.sha256"
$vendorFailures = @()
$listed = @{}
foreach ($line in Get-Content $sumsPath) {
    if ($line.Trim() -eq "") { continue }
    $parts = $line.Trim() -split "\s+", 2
    $name = $parts[1].Trim()
    $listed[$name] = $true
    $path = Join-Path $vendorDir $name
    if (-not (Test-Path $path)) {
        $vendorFailures += "missing vendored file $name"
        continue
    }
    $actual = (Get-FileHash -Algorithm SHA256 -Path $path).Hash.ToLowerInvariant()
    if ($actual -ne $parts[0].ToLowerInvariant()) {
        $vendorFailures += "$name has sha256 $actual, expected $($parts[0])"
    }
}
Get-ChildItem -Path $vendorDir -File | Where-Object { -not $listed.ContainsKey($_.Name) } | ForEach-Object {
    $vendorFailures += "unlisted vendored file $($_.Name) (add it to $sumsPath after verifying it)"
}
if ($vendorFailures.Count -gt 0) {
    Write-Host "Vendored map libraries changed:" -ForegroundColor Red
    $vendorFailures | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
    exit 1
}
Write-Host "Vendored map libraries match $sumsPath ($($listed.Count) files)."
