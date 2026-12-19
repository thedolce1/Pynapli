
# Token drift guard: the marketing site mirrors the app design language by hand
# (web/src/styles/global.css vars vs composeApp PynapliColors.kt). This check fails
# when a load-bearing hex diverges, so a palette change can't silently fork the brand.
# Canonical source: docs/DESIGN_SPEC.md → PynapliColors.kt (the only palette; Pynapli is dark-only).
#
# Four checks, in order:
#   1. global.css vars equal their PynapliColors tokens.
#   2. Brand colours copied into non-Compose files (PWA index.html + manifest, the landing
#      theme-color + favicon, Android window/launcher colours) equal their tokens.
#   3. No pre-plum palette literal (the old gold, its rgba triplet, the neutral near-black ladder,
#      the old gold ink) survives in the web, PWA, Android res, iOS or map-style sources (UI-1).
#   4. The vendored map libraries match their recorded hashes.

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
    "--text-inverse"    = "TextInverse"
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

# UI-1: brand colours that live outside Compose and outside global.css. Each entry is a file, a
# regex whose first group captures the 6-digit hex, and the PynapliColors token it must equal.
$literalMappings = @(
    @{ Path = "webApp/src/wasmJsMain/resources/index.html"; Label = "PWA theme-color meta"; Token = "Black"; Pattern = '<meta name="theme-color" content="#([0-9a-f]{6})"' }
    @{ Path = "webApp/src/wasmJsMain/resources/index.html"; Label = "PWA boot background (html, body)"; Token = "Black"; Pattern = 'html, body \{[^}]*?background: #([0-9a-f]{6})' }
    @{ Path = "webApp/src/wasmJsMain/resources/index.html"; Label = "PWA boot mark"; Token = "Accent"; Pattern = '#pynapli-boot \.mark \{[^}]*?background: #([0-9a-f]{6})' }
    @{ Path = "webApp/src/wasmJsMain/resources/index.html"; Label = "PWA boot retry button"; Token = "Accent"; Pattern = '#pynapli-boot \.action \{[^}]*?background: #([0-9a-f]{6})' }
    @{ Path = "webApp/src/wasmJsMain/resources/manifest.webmanifest"; Label = "PWA manifest theme_color"; Token = "Black"; Pattern = '"theme_color":\s*"#([0-9a-f]{6})"' }
    @{ Path = "webApp/src/wasmJsMain/resources/manifest.webmanifest"; Label = "PWA manifest background_color"; Token = "Black"; Pattern = '"background_color":\s*"#([0-9a-f]{6})"' }
    @{ Path = "web/src/layouts/Base.astro"; Label = "landing theme-color meta"; Token = "Black"; Pattern = '<meta name="theme-color" content="#([0-9a-f]{6})"' }
    @{ Path = "web/public/favicon.svg"; Label = "landing favicon tile"; Token = "Accent"; Pattern = '<rect [^>]*fill="#([0-9a-f]{6})"' }
    @{ Path = "androidApp/src/main/res/values/colors.xml"; Label = "Android window/splash background"; Token = "Black"; Pattern = '<color name="pynapli_window_background">#([0-9a-f]{6})</color>' }
    @{ Path = "androidApp/src/main/res/values/ic_launcher_background.xml"; Label = "Android launcher background"; Token = "Black"; Pattern = '<color name="ic_launcher_background">#([0-9a-f]{6})</color>' }
    @{ Path = "androidApp/src/main/res/drawable/ic_launcher_foreground.xml"; Label = "Android launcher mark"; Token = "Accent"; Pattern = 'android:fillColor="#([0-9a-f]{6})"' }
)

$literalFailures = @()
foreach ($entry in $literalMappings) {
    $kotlinMatch = [regex]::Match($kotlin, "val $($entry.Token) = Color\(0x[0-9A-Fa-f]{2}([0-9A-Fa-f]{6})\)")
    if (-not $kotlinMatch.Success) {
        $literalFailures += "Kotlin token '$($entry.Token)' not found in PynapliColors.kt (renamed? update scripts/check-web-tokens.ps1)"
        continue
    }
    $kotlinHex = $kotlinMatch.Groups[1].Value.ToLowerInvariant()

    if (-not (Test-Path $entry.Path)) {
        $literalFailures += "$($entry.Path) not found (moved? update scripts/check-web-tokens.ps1)"
        continue
    }
    $text = Get-Content $entry.Path -Raw
    $fileMatch = [regex]::Match($text, $entry.Pattern, [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)
    if (-not $fileMatch.Success) {
        $literalFailures += "$($entry.Label): pattern not found in $($entry.Path) (markup changed? update scripts/check-web-tokens.ps1)"
        continue
    }
    $fileHex = $fileMatch.Groups[1].Value.ToLowerInvariant()

    if ($fileHex -ne $kotlinHex) {
        $literalFailures += "$($entry.Label) in $($entry.Path) (#$fileHex) != PynapliColors.$($entry.Token) (#$kotlinHex)"
    }
}

if ($literalFailures.Count -gt 0) {
    Write-Host "Brand colour drift detected — a copy outside Compose no longer matches PynapliColors:" -ForegroundColor Red
    $literalFailures | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
    Write-Host "Fix the file (or the mapping in this script if the markup or a token was deliberately changed)."
    exit 1
}

Write-Host "Brand colour copies in sync: $($literalMappings.Count) PWA/landing/Android values match PynapliColors."

# UI-1: forbidden pre-plum literals. The palette moved to plum night + honey gold #F5B544; these are
# the values it replaced (old gold and its rgba triplet, the retired AccentDark, the neutral
# near-black ladder, the old gold ink). Case-insensitive; hexes count with a # or a 0x / 0xFF prefix
# (CSS, XML, JSON and Kotlin/JS colour ints). Text files only; the vendored map libraries are skipped.
$forbiddenHexes = @("ffc928", "b88700", "0b0b0e", "121216", "16161c", "1e1e26", "23232c", "1b1b22", "1a1400")
$forbiddenPatterns = @(
    "(#|0x(ff)?)($($forbiddenHexes -join '|'))(?![0-9a-f])"
    'rgba?\(\s*255\s*,\s*201\s*,\s*40\s*[,)]'
)
$scanRoots = @(
    "web/src"
    "web/public"
    "webApp/src"
    "androidApp/src/main/res"
    "composeApp/src/commonMain/composeResources/files/map"
)
# The iOS shell is README-only today; scan its asset catalogs and launch screen once they exist.
if (Test-Path "iosApp") { $scanRoots += "iosApp" }
$scanExtensions = @(".css", ".astro", ".html", ".js", ".mjs", ".ts", ".json", ".webmanifest", ".xml", ".svg", ".kt", ".swift", ".storyboard", ".plist")

$scannedFiles = 0
$literalHits = @()
foreach ($root in $scanRoots) {
    if (-not (Test-Path $root)) {
        $literalHits += "scan root $root not found (moved? update scripts/check-web-tokens.ps1)"
        continue
    }
    $files = Get-ChildItem -Path $root -Recurse -File |
        Where-Object { $scanExtensions -contains $_.Extension.ToLowerInvariant() } |
        Where-Object { (Resolve-Path -Relative -LiteralPath $_.FullName) -notmatch '[\\/](vendor|node_modules|build|dist)[\\/]' }
    foreach ($file in $files) {
        $scannedFiles++
        $relative = Resolve-Path -Relative -LiteralPath $file.FullName
        $lineNumber = 0
        foreach ($line in Get-Content -LiteralPath $file.FullName) {
            $lineNumber++
            foreach ($pattern in $forbiddenPatterns) {
                $hit = [regex]::Match($line, $pattern, [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)
                if ($hit.Success) {
                    $literalHits += "${relative}:${lineNumber}: $($hit.Value)"
                }
            }
        }
    }
}

if ($literalHits.Count -gt 0) {
    Write-Host "Pre-plum palette literals found — use the plum night / honey gold values from PynapliColors:" -ForegroundColor Red
    $literalHits | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
    Write-Host "Replace them (CSS: var(--gold) / color-mix(in srgb, var(--gold) N%, transparent) / var(--text-inverse))."
    exit 1
}

Write-Host "No pre-plum palette literals in $scannedFiles files under $($scanRoots -join ', ')."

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
