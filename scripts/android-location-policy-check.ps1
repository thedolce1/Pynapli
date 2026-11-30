param(
    [string]$ManifestPath = "androidApp\src\main\AndroidManifest.xml",
    [string]$MainActivityPath = "androidApp\src\main\kotlin\com\pynapli\app\MainActivity.kt",
    [switch]$RunUnitTests,
    # After a build: also check the MERGED manifest (what Play sees), where libraries add permissions
    # and features of their own (G3-F: MapLibre). verify-android passes it after assembleDebug.
    [switch]$CheckMergedManifest
)

$ErrorActionPreference = "Stop"

function Assert-Contains {
    param(
        [string]$Text,
        [string]$Pattern,
        [string]$Message
    )

    if ($Text -notmatch $Pattern) {
        throw $Message
    }
}

function Assert-NotContains {
    param(
        [string]$Text,
        [string]$Pattern,
        [string]$Message
    )

    if ($Text -match $Pattern) {
        throw $Message
    }
}

if (!(Test-Path $ManifestPath)) {
    throw "Android manifest was not found at '$ManifestPath'."
}

if (!(Test-Path $MainActivityPath)) {
    throw "MainActivity was not found at '$MainActivityPath'."
}

$manifest = Get-Content $ManifestPath -Raw
$mainActivity = Get-Content $MainActivityPath -Raw

Assert-Contains $manifest "android\.permission\.ACCESS_FINE_LOCATION" "Android Grid location needs fine location permission for nearby results."
Assert-Contains $manifest "android\.permission\.ACCESS_COARSE_LOCATION" "Android Grid location needs coarse location permission fallback."
Assert-NotContains $manifest "android\.permission\.ACCESS_BACKGROUND_LOCATION" "Pynapli should not request background location for the Grid."
Assert-NotContains $manifest "android\.permission\.FOREGROUND_SERVICE_LOCATION" "Pynapli should not run a foreground location service for the Grid."
Assert-NotContains $manifest "foregroundServiceType\s*=\s*`"location`"" "Pynapli should not declare a foreground location service for the Grid."

Assert-Contains $mainActivity "getLastKnownLocation" "Grid location startup should try last-known location before requesting a fresh fix."
Assert-Contains $mainActivity "getCurrentLocation" "Android Grid should use one-shot getCurrentLocation when last-known location is unavailable."
Assert-Contains $mainActivity "CancellationSignal\(\)" "One-shot location requests must be cancellable."
Assert-NotContains $mainActivity "requestLocationUpdates" "Continuous requestLocationUpdates is not allowed for the Grid path."

$onStopMatch = [regex]::Match($mainActivity, "override fun onStop\(\)\s*\{(?<body>[\s\S]*?)\n    \}")
if (!$onStopMatch.Success) {
    throw "MainActivity.onStop was not found."
}

$onStopBody = $onStopMatch.Groups["body"].Value
Assert-Contains $onStopBody "pendingLocationSignal\?\.cancel\(\)" "MainActivity.onStop must cancel any pending one-shot location request."
Assert-Contains $onStopBody "pendingLocationSignal\s*=\s*null" "MainActivity.onStop must clear pendingLocationSignal after canceling."
# The realtime streams (Grid presence, Activity, Messages) run as one job list started by
# PynapliCommonGraph.startRealtime; onStop must cancel all of it so no socket outlives the foreground.
Assert-Contains $onStopBody "realtimeJobs\.forEach \{ it\.cancel\(\) \}" "MainActivity.onStop must stop the realtime streams (Grid presence, Activity, Messages)."
Assert-Contains $onStopBody "realtimeJobs\s*=\s*emptyList\(\)" "MainActivity.onStop must clear realtimeJobs after canceling."

# G3-F: MapLibre's AAR asks for ACCESS_WIFI_STATE (its code never uses Wi-Fi APIs); the app removes it.
Assert-Contains $manifest "android\.permission\.ACCESS_WIFI_STATE`"\s*tools:node=`"remove`"" "AndroidManifest must remove the ACCESS_WIFI_STATE permission MapLibre adds (tools:node=`"remove`")."

if ($CheckMergedManifest) {
    # Found by search rather than a fixed path: AGP has moved this output between versions.
    $merged =
        Get-ChildItem -Path "androidApp\build\intermediates" -Recurse -Filter AndroidManifest.xml -File -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -match "merged_manifest" -and $_.FullName -match "[Dd]ebug" } |
            Sort-Object LastWriteTime -Descending |
            Select-Object -First 1
    if ($null -eq $merged) {
        throw "No merged debug manifest under androidApp\build\intermediates; run after :androidApp:assembleDebug."
    }
    $mergedText = Get-Content $merged.FullName -Raw
    Assert-NotContains $mergedText "android\.permission\.ACCESS_BACKGROUND_LOCATION" "Merged manifest: a library added background location ($($merged.FullName))."
    Assert-NotContains $mergedText "android\.permission\.ACCESS_WIFI_STATE" "Merged manifest: ACCESS_WIFI_STATE came back ($($merged.FullName))."
    Assert-NotContains $mergedText "android\.hardware\.vulkan\.version`"\s*android:required=`"true`"" "Merged manifest requires Vulkan: use org.maplibre.gl:android-sdk-opengl, not android-sdk."
    Write-Host "Merged manifest check passed: $($merged.FullName)"
}

if ($RunUnitTests) {
    .\gradlew.bat :composeApp:desktopTest --tests com.pynapli.app.location.LocationStateHolderTest --console=plain
    if ($LASTEXITCODE -ne 0) {
        throw "LocationStateHolder tests failed."
    }
}

Write-Host "Android location policy check passed: no background location, no continuous updates, one-shot requests cancel on stop."
