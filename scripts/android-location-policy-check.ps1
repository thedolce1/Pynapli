param(
    [string]$ManifestPath = "androidApp\src\main\AndroidManifest.xml",
    [string]$MainActivityPath = "androidApp\src\main\kotlin\com\pynapli\app\MainActivity.kt",
    [string]$LocationWatchPath = "androidApp\src\main\kotlin\com\pynapli\app\AndroidForegroundLocationWatch.kt",
    [switch]$RunUnitTests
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

if (!(Test-Path $LocationWatchPath)) {
    throw "The foreground location watch was not found at '$LocationWatchPath'."
}

$manifest = Get-Content $ManifestPath -Raw
$mainActivity = Get-Content $MainActivityPath -Raw
$locationWatch = Get-Content $LocationWatchPath -Raw

Assert-Contains $manifest "android\.permission\.ACCESS_FINE_LOCATION" "Android Grid location needs fine location permission for nearby results."
Assert-Contains $manifest "android\.permission\.ACCESS_COARSE_LOCATION" "Android Grid location needs coarse location permission fallback."
Assert-NotContains $manifest "android\.permission\.ACCESS_BACKGROUND_LOCATION" "Pynapli should not request background location for the Grid."
Assert-NotContains $manifest "android\.permission\.FOREGROUND_SERVICE_LOCATION" "Pynapli should not run a foreground location service for the Grid."
Assert-NotContains $manifest "foregroundServiceType\s*=\s*`"location`"" "Pynapli should not declare a foreground location service for the Grid."

Assert-Contains $mainActivity "getLastKnownLocation" "Grid location startup should try last-known location before requesting a fresh fix."
Assert-Contains $mainActivity "getCurrentLocation" "Android Grid should use one-shot getCurrentLocation when last-known location is unavailable."
Assert-Contains $mainActivity "CancellationSignal\(\)" "One-shot location requests must be cancellable."
# G3-E: continuous updates are allowed only in the foreground watch (balanced power, 200 m minimum
# distance), never from MainActivity directly, and onStop below must stop it.
Assert-NotContains $mainActivity "requestLocationUpdates" "MainActivity must not request continuous updates itself; only AndroidForegroundLocationWatch may, and onStop stops it."
Assert-Contains $locationWatch "LocationManagerCompat\.requestLocationUpdates" "The foreground location watch must request updates through LocationManagerCompat."
Assert-Contains $locationWatch "QUALITY_BALANCED_POWER_ACCURACY" "The foreground location watch must use the balanced power quality."
Assert-Contains $locationWatch "setMinUpdateDistanceMeters" "The foreground location watch must set a minimum update distance."
Assert-Contains $locationWatch "LocationManagerCompat\.removeUpdates" "The foreground location watch must remove its updates when stopped."
Assert-NotContains $locationWatch "ACCESS_BACKGROUND_LOCATION" "The foreground location watch must not use background location."

$onStopMatch = [regex]::Match($mainActivity, "override fun onStop\(\)\s*\{(?<body>[\s\S]*?)\n    \}")
if (!$onStopMatch.Success) {
    throw "MainActivity.onStop was not found."
}

$onStopBody = $onStopMatch.Groups["body"].Value
Assert-Contains $onStopBody "pendingLocationSignal\?\.cancel\(\)" "MainActivity.onStop must cancel any pending one-shot location request."
Assert-Contains $onStopBody "pendingLocationSignal\s*=\s*null" "MainActivity.onStop must clear pendingLocationSignal after canceling."
Assert-Contains $onStopBody "locationWatch\?\.stop\(\)" "MainActivity.onStop must stop the foreground location watch."
Assert-Contains $onStopBody "locationFollower\?\.stop\(\)" "MainActivity.onStop must drop any watched fix still waiting to be sent."
# The realtime streams (Grid presence, Activity, Messages) run as one job list started by
# PynapliCommonGraph.startRealtime; onStop must cancel all of it so no socket outlives the foreground.
Assert-Contains $onStopBody "realtimeJobs\.forEach \{ it\.cancel\(\) \}" "MainActivity.onStop must stop the realtime streams (Grid presence, Activity, Messages)."
Assert-Contains $onStopBody "realtimeJobs\s*=\s*emptyList\(\)" "MainActivity.onStop must clear realtimeJobs after canceling."

if ($RunUnitTests) {
    .\gradlew.bat :composeApp:desktopTest --tests com.pynapli.app.location.LocationStateHolderTest --console=plain
    if ($LASTEXITCODE -ne 0) {
        throw "LocationStateHolder tests failed."
    }
}

Write-Host "Android location policy check passed: no background location, continuous updates only in the foreground watch (stopped in onStop), one-shot requests cancel on stop."
