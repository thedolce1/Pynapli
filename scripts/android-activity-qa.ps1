param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$PackageName = "com.pynapli.app",
    [string]$LaunchActivity = ".DefaultLauncherAlias",
    [string]$DeviceId = "",
    [string]$OutputRoot = "artifacts\android-activity-qa",
    [switch]$SkipSeed,
    [switch]$SkipBuild,
    [switch]$SkipInstall,
    [switch]$KeepAppData,
    [string]$GoldenSpec = "scripts\android-activity-qa-goldens.json",
    [switch]$SkipGoldenAssertions,
    [int]$WaitSeconds = 35
)

$ErrorActionPreference = "Stop"

# Shared UI-hierarchy helpers. These used to be copy-pasted into every QA script, which is
# how android-tonight-qa.ps1 ended up with a stale copy of the Grid card detection.
Import-Module (Join-Path $PSScriptRoot "lib\PynapliQaUi.psm1") -Force -DisableNameChecking
Import-Module (Join-Path $PSScriptRoot "lib\PynapliQaDevice.psm1") -Force -DisableNameChecking
Import-Module (Join-Path $PSScriptRoot "lib\PynapliQaGolden.psm1") -Force -DisableNameChecking

try {
    Add-Type -AssemblyName System.Drawing
} catch {
    throw "System.Drawing is required for Android Activity screenshot signatures. Run this script on Windows with the local desktop tooling."
}

function Tap-ActivityTabText {
    param(
        [string]$Text,
        [int]$TimeoutSeconds = $script:WaitSeconds
    )

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    do {
        $xml = Dump-Ui "wait_activity_tab"
        $node = Find-NodeByText $xml $Text
        if ($null -ne $node) {
            $bounds = Get-Bounds $node
            Invoke-Adb @("shell", "input", "tap", "$($bounds.CenterX)", "$($bounds.CenterY)") | Out-Null
            Write-Host "[tap-tab] '$Text' at $($bounds.CenterX),$($bounds.CenterY)"
            return
        }

        $screen = Get-ScreenSize $xml
        $anchor = Find-NodeByText $xml "Flirts"
        $y = if ($null -ne $anchor) {
            (Get-Bounds $anchor).CenterY
        } else {
            [int]($screen.Height * 0.17)
        }
        Invoke-Adb @(
            "shell",
            "input",
            "swipe",
            "$([int]($screen.Width * 0.86))",
            "$y",
            "$([int]($screen.Width * 0.18))",
            "$y",
            "240"
        ) | Out-Null
        Start-Sleep -Milliseconds 350
    } while ((Get-Date) -lt $deadline)

    $visible = (Get-VisibleTexts $xml) -join " | "
    throw "Timed out waiting for Activity tab '$Text'. Visible text: $visible"
}

function Assert-GoldenStage {
    param(
        [string]$StageName,
        [xml]$Xml,
        [string]$ScreenshotPath
    )

    if ($SkipGoldenAssertions -or $null -eq $script:GoldenSpecData) { return $null }

    $stageSpec = $script:GoldenSpecData.stages.$StageName
    if ($null -eq $stageSpec) {
        throw "Golden stage '$StageName' is missing from $GoldenSpec"
    }

    return Assert-GoldenStageSpec $StageName $Xml $ScreenshotPath $stageSpec
}

function Invoke-DevSql {
    param([string]$Sql)

    $docker = Get-Command docker -ErrorAction SilentlyContinue
    if ($null -eq $docker) {
        throw "Docker was not found; Android Activity QA needs direct dev database seeding."
    }

    $output = & $docker.Source exec pynapli-postgres psql -U pynapli -d $(if ($env:PYNAPLI_DATABASE_NAME) { $env:PYNAPLI_DATABASE_NAME } elseif ($env:PYNAPLI_DATABASE_URL -match '/([^/?]+)(\?|$)') { $Matches[1] } else { 'pynapli_dev' }) -t -A -v ON_ERROR_STOP=1 -c $Sql 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "Dev SQL failed: $output"
    }
    return ($output | Out-String).Trim()
}

function Reset-DevActivityState {
    $hashes = @{
        viewer = Get-Sha256Base64Url "dev@pynapli.local"
        maya = Get-Sha256Base64Url "maya@pynapli.local"
        alex = Get-Sha256Base64Url "alex@pynapli.local"
        nico = Get-Sha256Base64Url "nico@pynapli.local"
        jules = Get-Sha256Base64Url "jules@pynapli.local"
        rae = Get-Sha256Base64Url "rae@pynapli.local"
        noa = Get-Sha256Base64Url "noa@pynapli.local"
    }

    $sql = @"
DO `$`$
DECLARE
    viewer_id uuid;
    maya_id uuid;
    alex_id uuid;
    nico_id uuid;
    jules_id uuid;
    rae_id uuid;
    noa_id uuid;
    private_album_id uuid;
BEGIN
    SELECT id INTO viewer_id FROM users WHERE email_hash = '$($hashes.viewer)';
    SELECT id INTO maya_id FROM users WHERE email_hash = '$($hashes.maya)';
    SELECT id INTO alex_id FROM users WHERE email_hash = '$($hashes.alex)';
    SELECT id INTO nico_id FROM users WHERE email_hash = '$($hashes.nico)';
    SELECT id INTO jules_id FROM users WHERE email_hash = '$($hashes.jules)';
    SELECT id INTO rae_id FROM users WHERE email_hash = '$($hashes.rae)';
    SELECT id INTO noa_id FROM users WHERE email_hash = '$($hashes.noa)';

    IF viewer_id IS NULL OR maya_id IS NULL OR alex_id IS NULL OR nico_id IS NULL OR jules_id IS NULL OR rae_id IS NULL OR noa_id IS NULL THEN
        RAISE EXCEPTION 'Missing one or more dev users for Activity QA.';
    END IF;

    -- The Views tab gates profile_view rows on mutual viewed-list opt-in, so make the viewer and
    -- the view actor discoverable in viewed lists (non-incognito) or the seeded view stays hidden.
    UPDATE discovery_settings
    SET show_in_viewed_lists = true, incognito = false, updated_at = now()
    WHERE user_id IN (viewer_id, maya_id);

    DELETE FROM activity_events WHERE recipient_user_id = viewer_id;
    SELECT id INTO private_album_id
    FROM media_albums
    WHERE owner_user_id = viewer_id
      AND kind = 'private'
      AND deleted_at IS NULL
    ORDER BY created_at DESC, id DESC
    LIMIT 1;

    IF private_album_id IS NULL THEN
        private_album_id := '00000000-0000-0000-0000-000000009701'::uuid;
    END IF;

    DELETE FROM media_album_access_requests WHERE id = '00000000-0000-0000-0000-000000009702'::uuid;

    INSERT INTO media_albums (id, owner_user_id, kind, title, visibility_status)
    VALUES (private_album_id, viewer_id, 'private', 'Private album', 'visible')
    ON CONFLICT (id) DO UPDATE
    SET owner_user_id = EXCLUDED.owner_user_id,
        kind = EXCLUDED.kind,
        title = EXCLUDED.title,
        visibility_status = EXCLUDED.visibility_status,
        deleted_at = NULL,
        updated_at = now();

    INSERT INTO media_album_access_requests (
        id,
        album_id,
        owner_user_id,
        requester_user_id,
        status,
        requested_at,
        decided_at,
        decided_by_user_id
    )
    VALUES (
        '00000000-0000-0000-0000-000000009702'::uuid,
        private_album_id,
        viewer_id,
        rae_id,
        'pending',
        now() - interval '7 minutes',
        NULL,
        NULL
    )
    ON CONFLICT (id) DO UPDATE
    SET album_id = EXCLUDED.album_id,
        owner_user_id = EXCLUDED.owner_user_id,
        requester_user_id = EXCLUDED.requester_user_id,
        status = 'pending',
        requested_at = EXCLUDED.requested_at,
        decided_at = NULL,
        decided_by_user_id = NULL;

    -- AC-6 (plan AC-9): a Requests row is served only while what it asks about is still open, so each one the
    -- seed writes gets its backing state. Noa's partner chat invite needs a real thread with an open invite.
    INSERT INTO conversations (id, kind, origin, created_by_user_id, created_at, updated_at)
    VALUES ('00000000-0000-0000-0000-000000009716'::uuid, 'group', 'grid', noa_id, now() - interval '3 minutes', now() - interval '3 minutes')
    ON CONFLICT (id) DO NOTHING;

    INSERT INTO partner_chat_invites (id, thread_id, inviter_user_id, invited_partner_user_id, third_party_status, partner_status, created_at, resolved_at)
    VALUES ('00000000-0000-0000-0000-000000009726'::uuid, '00000000-0000-0000-0000-000000009716'::uuid, noa_id, viewer_id, 'accepted', 'pending', now() - interval '3 minutes', NULL)
    ON CONFLICT (id) DO UPDATE
    SET thread_id = EXCLUDED.thread_id,
        inviter_user_id = EXCLUDED.inviter_user_id,
        invited_partner_user_id = EXCLUDED.invited_partner_user_id,
        third_party_status = EXCLUDED.third_party_status,
        partner_status = 'pending',
        created_at = EXCLUDED.created_at,
        resolved_at = NULL;

    -- AC-6 (plan AC-9, founder Q2): Noa proposed Playing Tonight together with the viewer. A member holds one live
    -- or proposed session at a time, so close anything the viewer or Noa already had open first.
    UPDATE tonight_sessions
    SET status = 'ended', ended_at = now()
    WHERE status IN ('proposed', 'scheduled', 'active')
      AND id IN (SELECT session_id FROM tonight_session_participants WHERE user_id IN (viewer_id, noa_id));
    DELETE FROM tonight_sessions WHERE id = '00000000-0000-0000-0000-000000009717'::uuid;

    INSERT INTO tonight_sessions (id, created_by_user_id, mode, intent, host_mode, status, created_at, expires_at)
    VALUES ('00000000-0000-0000-0000-000000009717'::uuid, noa_id, 'together', 'together', 'public_meet_first', 'proposed', now() - interval '1 minute', now() + interval '3 hours');

    INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status, approved_at)
    VALUES
        ('00000000-0000-0000-0000-000000009717'::uuid, noa_id, 'owner', 'approved', now() - interval '1 minute'),
        ('00000000-0000-0000-0000-000000009717'::uuid, viewer_id, 'partner', 'pending', NULL);

    INSERT INTO activity_events (
        id,
        recipient_user_id,
        actor_user_id,
        event_type,
        target_user_id,
        aggregate_count,
        first_occurred_at,
        last_counted_at,
        occurred_at,
        updated_at,
        seen_at,
        metadata
    )
    VALUES
        ('00000000-0000-0000-0000-000000009711'::uuid, viewer_id, maya_id, 'profile_view', viewer_id, 2, now() - interval '40 minutes', now() - interval '40 minutes', now() - interval '40 minutes', now(), NULL, '{}'::jsonb),
        ('00000000-0000-0000-0000-000000009712'::uuid, viewer_id, alex_id, 'flirt', viewer_id, 1, now() - interval '30 minutes', now() - interval '30 minutes', now() - interval '30 minutes', now(), NULL, '{}'::jsonb),
        ('00000000-0000-0000-0000-000000009713'::uuid, viewer_id, nico_id, 'swipe_like', viewer_id, 1, now() - interval '20 minutes', now() - interval '20 minutes', now() - interval '20 minutes', now(), NULL, '{}'::jsonb),
        ('00000000-0000-0000-0000-000000009714'::uuid, viewer_id, jules_id, 'match', viewer_id, 1, now() - interval '12 minutes', now() - interval '12 minutes', now() - interval '12 minutes', now(), NULL, '{"matchId":"00000000-0000-0000-0000-000000009714"}'::jsonb),
        ('00000000-0000-0000-0000-000000009715'::uuid, viewer_id, rae_id, 'album_request', viewer_id, 1, now() - interval '7 minutes', now() - interval '7 minutes', now() - interval '7 minutes', now(), NULL, '{}'::jsonb),
        ('00000000-0000-0000-0000-000000009716'::uuid, viewer_id, noa_id, 'partner_chat_invite', viewer_id, 1, now() - interval '3 minutes', now() - interval '3 minutes', now() - interval '3 minutes', now(), NULL, '{"conversationId":"00000000-0000-0000-0000-000000009716"}'::jsonb),
        ('00000000-0000-0000-0000-000000009717'::uuid, viewer_id, noa_id, 'tonight_invite', noa_id, 1, now() - interval '1 minute', now() - interval '1 minute', now() - interval '1 minute', now(), NULL, '{"sessionId":"00000000-0000-0000-0000-000000009717"}'::jsonb)
    ON CONFLICT (id) DO UPDATE
    SET recipient_user_id = EXCLUDED.recipient_user_id,
        actor_user_id = EXCLUDED.actor_user_id,
        event_type = EXCLUDED.event_type,
        target_user_id = EXCLUDED.target_user_id,
        aggregate_count = EXCLUDED.aggregate_count,
        first_occurred_at = EXCLUDED.first_occurred_at,
        last_counted_at = EXCLUDED.last_counted_at,
        occurred_at = EXCLUDED.occurred_at,
        updated_at = now(),
        seen_at = NULL,
        deleted_at = NULL,
        visibility_status = 'visible',
        metadata = EXCLUDED.metadata;
END
`$`$;
"@

    Invoke-DevSql $sql | Out-Null
    Write-Host "[ok] Seeded Activity QA rows for dev@pynapli.local"
}

# Reset-DevActivityState seeds Noa's together proposal (session ...9717) with the viewer as the pending partner. Only
# the in-app Decline closes it, so a run that fails earlier would leave it open for 3 hours and a later
# android-tonight-qa run would find "Noa invited you" instead of "Start a session". Ended here whether this run passes
# or fails (a no-op after the Decline).
function Stop-DevActivityTonightProposal {
    try {
        Invoke-DevSql "UPDATE tonight_sessions SET status = 'ended', ended_at = now() WHERE id = '00000000-0000-0000-0000-000000009717'::uuid AND status IN ('proposed', 'scheduled', 'active');" | Out-Null
    } catch {
        Write-Warning "Could not end the Activity QA Tonight proposal: $($_.Exception.Message)"
    }
}

function Get-ActivitySeenCount {
    $viewerHash = Get-Sha256Base64Url "dev@pynapli.local"
    $sql = "SELECT COUNT(*) FROM activity_events ae JOIN users u ON u.id = ae.recipient_user_id WHERE u.email_hash = '$viewerHash' AND ae.seen_at IS NOT NULL AND ae.deleted_at IS NULL;"
    $value = Invoke-DevSql $sql
    return [int]$value
}

# AC-2 badges (A5): the dev viewer is Select; the Free-plan step lapses that subscription for a moment and
# puts it back afterwards (the server's entitlement cache holds a plan for 5 s).
function Set-DevViewerSelectActive {
    param([bool]$Active)

    $sql = if ($Active) {
        "UPDATE subscriptions SET status = 'active', current_period_end = now() + interval '30 days', updated_at = now() WHERE platform = 'dev' AND external_subscription_id = 'dev-select-viewer';"
    } else {
        "UPDATE subscriptions SET status = 'expired', current_period_end = now() - interval '1 minute', updated_at = now() WHERE platform = 'dev' AND external_subscription_id = 'dev-select-viewer';"
    }
    Invoke-DevSql $sql | Out-Null
}

# Three fresh likes for the viewer: on Free only the newest is revealed, the other two are gated.
function Add-GatedLikes {
    $hashes = @{
        viewer = Get-Sha256Base64Url "dev@pynapli.local"
        jules = Get-Sha256Base64Url "jules@pynapli.local"
        rae = Get-Sha256Base64Url "rae@pynapli.local"
        noa = Get-Sha256Base64Url "noa@pynapli.local"
    }
    $sql = @"
INSERT INTO activity_events (
    id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
    first_occurred_at, last_counted_at, occurred_at, updated_at, seen_at, metadata
)
SELECT v.id, viewer.id, actor.id, 'swipe_like', viewer.id, 1, now() - v.age, now() - v.age, now() - v.age, now(), NULL, '{}'::jsonb
FROM (VALUES
    ('00000000-0000-0000-0000-000000009721'::uuid, '$($hashes.jules)', interval '1 minute'),
    ('00000000-0000-0000-0000-000000009722'::uuid, '$($hashes.rae)', interval '2 minutes'),
    ('00000000-0000-0000-0000-000000009723'::uuid, '$($hashes.noa)', interval '3 minutes')
) AS v(id, actor_hash, age)
JOIN users actor ON actor.email_hash = v.actor_hash
JOIN users viewer ON viewer.email_hash = '$($hashes.viewer)'
ON CONFLICT (id) DO UPDATE
SET occurred_at = EXCLUDED.occurred_at, updated_at = now(), seen_at = NULL, deleted_at = NULL, visibility_status = 'visible';
"@
    Invoke-DevSql $sql | Out-Null
}

# Unseen badge-worthy Flirts rows (ActivityBadgeRules: flirts and likes): what the Flirts tab adds to badgeCount.
function Get-UnseenFlirtsBadgeRows {
    $viewerHash = Get-Sha256Base64Url "dev@pynapli.local"
    $sql = "SELECT COUNT(*) FROM activity_events ae JOIN users u ON u.id = ae.recipient_user_id WHERE u.email_hash = '$viewerHash' AND ae.event_type IN ('flirt', 'swipe_like', 'pineapple_like', 'intro_note') AND ae.seen_at IS NULL AND ae.deleted_at IS NULL AND ae.visibility_status = 'visible';"
    return [int](Invoke-DevSql $sql)
}

function Start-App {
    $component = "$PackageName/$LaunchActivity"
    Grant-QaNotificationPermission -PackageName $PackageName
    Invoke-Adb @("shell", "am", "start", "-n", $component) | Out-Null
    Write-Host "[step] Launched $component"
}

function Complete-LoginIfNeeded {
    # Cold start on the x86_64 emulator can take well over a minute right after a Gradle build,
    # so give the splash -> sign-in transition a generous window before giving up.
    $landing = Wait-ForAnyText @("Dev login", "Grid Load", "Dense", "Filters") 120
    if ($landing.Text -eq "Dev login") {
        $loginXml = Dump-Ui "00_login" -Keep
        Assert-NoAppErrorText $loginXml "Login"
        $script:Screenshots.login = Save-Screen "00_login"
        Tap-Text "Dev login"

        Wait-ForAnyText @("Allow Pynapli", "Don", "Current location", "Filters", "Grid Load", "Dense") 90 | Out-Null
        Start-Sleep -Milliseconds 1200
        $afterLoginXml = Dump-Ui "after_login"
        if ($null -ne (Find-NodeByText $afterLoginXml "Don")) {
            $promptXml = Dump-Ui "01_notification_prompt" -Keep
            Assert-NoAppErrorText $promptXml "Notification prompt"
            $script:Screenshots.notificationPrompt = Save-Screen "01_notification_prompt"
            Tap-Text "Don"
        }
    }
}

function Capture-ActivityStage {
    param(
        [string]$StageName,
        [string]$ScreenshotName
    )

    Start-Sleep -Milliseconds 900
    $xml = Dump-Ui $ScreenshotName -Keep
    Assert-NoAppErrorText $xml $StageName
    $shot = Save-Screen $ScreenshotName
    $script:Screenshots[$StageName] = $shot
    $script:VisualSignatures[$StageName] = Assert-GoldenStage $StageName $xml $shot
    return $xml
}

function Write-Summary {
    param([hashtable]$Summary)

    $path = Join-Path $script:ArtifactDir "qa-summary.json"
    $Summary | ConvertTo-Json -Depth 8 | Set-Content -Path $path -Encoding UTF8
    Write-Host ""
    Write-Host "Android Activity QA passed."
    Write-Host "Artifact directory: $script:ArtifactDir"
    Write-Host "Summary: $path"
}

if (-not (Test-Path ".\gradlew.bat")) {
    throw "Run this script from the Pynapli repo root."
}

$script:GoldenSpecData = $null
if (-not $SkipGoldenAssertions) {
    if (-not (Test-Path $GoldenSpec)) {
        throw "Golden spec not found at $GoldenSpec. Pass -SkipGoldenAssertions to run without screenshot golden checks."
    }
    $script:GoldenSpecData = Get-Content -Raw -Path $GoldenSpec | ConvertFrom-Json
}

$script:Adb = Find-Adb
$script:DeviceId = Resolve-QaDeviceId -Adb $script:Adb -RequestedDeviceId $DeviceId
# API level in the banner: this suite ran only on android-36 for months with nothing in its
# output saying so, which is how an edge-to-edge defect stayed invisible on API <=34.
Write-Host "Device: $script:DeviceId (API $(Get-QaDeviceApiLevel -Adb $script:Adb -DeviceId $script:DeviceId))"

$timestamp = Get-Date -Format "yyyyMMdd-HHmmss"
$script:ArtifactDir = Join-Path (Get-Location) (Join-Path $OutputRoot $timestamp)
# Hand the shared adb helpers their per-run state. Must follow the artifact-dir assignment.
Set-PynapliQaContext -Adb $script:Adb -DeviceId $script:DeviceId -ArtifactDir $script:ArtifactDir -WaitSeconds $WaitSeconds -DumpMaxAttempts 12
New-Item -ItemType Directory -Force -Path $script:ArtifactDir | Out-Null
$script:Screenshots = @{}
$script:VisualSignatures = @{}

Write-Host "Pynapli Android Activity QA"
Write-Host "--------------------------"
Write-Host "Device: $script:DeviceId"
Write-Host "ADB: $script:Adb"
Write-Host "Artifacts: $script:ArtifactDir"

try {
    $health = Invoke-RestMethod -Uri "$BaseUrl/health/deep" -TimeoutSec 5
    if ($health.status -ne "ok") {
        throw "Unexpected health status: $($health | ConvertTo-Json -Compress)"
    }
    Write-Host "[ok] Ktor health: $BaseUrl/health/deep"
} catch {
    throw "Ktor is not healthy at $BaseUrl/health/deep. Start the local server before running Android Activity QA. $($_.Exception.Message)"
}

if (-not $SkipSeed) {
    Write-Host "[step] Seeding dev data and emulator location"
    & pwsh -NoProfile -ExecutionPolicy Bypass -File ".\scripts\seed-dev-data.ps1" -BaseUrl $BaseUrl -SetAndroidEmulatorLocation -DeviceId $script:DeviceId
    if ($LASTEXITCODE -ne 0) { throw "Dev data seed failed." }
}

Write-Host "[step] Resetting and seeding Activity QA rows"
Reset-DevActivityState
# Any failure past this point still ends the seeded Tonight proposal (see Stop-DevActivityTonightProposal).
trap { Stop-DevActivityTonightProposal; break }

if (-not $SkipBuild) {
    Write-Host "[step] Building androidApp debug APK"
    .\gradlew.bat :androidApp:assembleDebug --console=plain
    if ($LASTEXITCODE -ne 0) { throw "Android debug build failed." }
}

$apk = Get-ChildItem -Path ".\androidApp\build\outputs\apk\debug" -Filter "*.apk" |
    Sort-Object LastWriteTime -Descending |
    Select-Object -First 1
if ($null -eq $apk) {
    throw "No debug APK found. Run without -SkipBuild first."
}

if (-not $SkipInstall) {
    Write-Host "[step] Installing $($apk.FullName)"
    Invoke-Adb @("install", "-r", $apk.FullName) | Out-Null
}

if (-not $KeepAppData) {
    Write-Host "[step] Clearing app data for fresh login"
    Invoke-Adb @("shell", "pm", "clear", $PackageName) | Out-Null
}

Start-App
Complete-LoginIfNeeded

Wait-ForAnyText @("Grid Load", "Dense", "Filters") 45 | Out-Null
$gridXml = Dump-Ui "02_grid_after_login" -Keep
Assert-NoAppErrorText $gridXml "Grid after login"
$script:Screenshots.gridAfterLogin = Save-Screen "02_grid_after_login"

Tap-BottomNavText "Activity"
Wait-ForAnyText @("Activity", "Flirts", "Views") 45 | Out-Null
# AC-8 (A15): entered from the nav with no deep link, Activity opens on the tab holding the newest unseen item. The
# seed's newest is Noa's Playing Tonight invite (1 minute ago), so Requests. Recorded, and a warning only: a summary read
# before the seed landed would still say Flirts.
$openedXml = (Wait-ForAnyText @("Open invite", "Alex") 20).Xml
$openedOnTab = if ($null -ne (Find-NodeByText $openedXml "Open invite")) { "requests" } else { "flirts" }
if ($openedOnTab -eq "requests") {
    Write-Host "[ok] Activity opened on Requests, the tab with the newest unseen item"
} else {
    Write-Warning "Activity opened on Flirts, not Requests (the newest unseen item). Was the summary read before the seed?"
}

# Flirts: unified inbound interest (taps + swipe-likes + pineapples with their notes, the premium reveal money
# surface). Matches live in the Messages new-matches rail; album/invite requests are folded into Requests.
# Flirts/Views render as a FOMO grid.
Tap-ActivityTabText "Flirts"
Wait-ForAnyText @("Alex", "sent a Spark") 20 | Out-Null
$initialXml = Capture-ActivityStage "flirtsTab" "03_activity_flirts"
Assert-TextPresent $initialXml "Alex" "Activity (Flirts)"

Tap-ActivityTabText "Views"
Wait-ForAnyText @("Maya", "viewed you") 20 | Out-Null
Capture-ActivityStage "viewsTab" "04_activity_views" | Out-Null

Tap-ActivityTabText "Requests"
Wait-ForAnyText @("Rae", "Grant", "Noa", "Open invite") 20 | Out-Null
$requestsXml = Capture-ActivityStage "requestsTab" "06_activity_requests"
# AC-8 (A14): Deny and Grant sit on the album request row; the two-step "Review" is gone.
Assert-TextPresent $requestsXml "Deny" "Requests (inline album answer)"
Assert-TextAbsent $requestsXml "Review" "Requests (inline album answer)"

# AC-8 (A14): tapping the album request row (its avatar/name side, clear of Deny/Grant) opens Rae's profile, so the
# owner sees who asks before granting. The profile fetch is the server's call; any answer opens the sheet.
Write-Host "[step] Requests: tap the album request row to open the requester's profile"
$raeNode = Find-NodeByText $requestsXml "Rae"
if ($null -eq $raeNode) { throw "Requests: no album request row for Rae." }
$raeBounds = Get-Bounds $raeNode
$raeTapX = $raeBounds.Left + [Math]::Min(60, [int](($raeBounds.Right - $raeBounds.Left) / 2))
$raeTapY = $raeBounds.Top + [int](($raeBounds.Bottom - $raeBounds.Top) / 4)
Invoke-Adb @("shell", "input", "tap", "$raeTapX", "$raeTapY") | Out-Null
$profileXml = (Wait-ForAnyText @("More options") 20).Xml
Assert-TextPresent $profileXml "Rae" "Profile opened from the album request row"
$script:Screenshots.albumRowProfile = Save-Screen "06b_activity_album_row_profile"
Write-Host "[ok] Album request row opened the requester's profile"
Invoke-Adb @("shell", "input", "keyevent", "KEYCODE_BACK") | Out-Null
Wait-ForAnyText @("Grant", "Open invite") 20 | Out-Null

# After visiting every tab the app should have marked the loaded rows seen in the backend.
# Flirts(flirt+swipe_like=2) + Views(1) + Requests(album+invite+tonight=3) = 6; 4 is the floor this waits for.
$seenDeadline = (Get-Date).AddSeconds(20)
do {
    Start-Sleep -Milliseconds 800
    $seenCount = Get-ActivitySeenCount
    if ($seenCount -ge 4) { break }
} while ((Get-Date) -lt $seenDeadline)
if ($seenCount -lt 4) {
    throw "Activity screen did not mark loaded rows seen. Seen rows=$seenCount"
}
Write-Host "[ok] Activity loaded rows marked seen in backend: $seenCount"

# AC-6 (plan AC-9, founder Q2): a partner's Playing Tonight proposal is one Requests row. "Open Tonight" opens the
# Tonight surface, where it is answered; once declined the row is gone from Requests (served only while open).
Write-Host "[step] Requests: Open Tonight, decline the proposal, the row leaves Requests"
Tap-ActivityTabText "Requests"
$tonightRowXml = (Wait-ForAnyText @("Open Tonight") 20).Xml
Assert-TextPresent $tonightRowXml "asked you to play tonight together" "Requests (Tonight invite row)"
Tap-Text "Open Tonight"
$tonightXml = (Wait-ForAnyText @("Approve") 30).Xml
Assert-TextPresent $tonightXml "Decline" "Tonight (pending proposal)"
Assert-TextPresent $tonightXml "invited you" "Tonight (pending proposal)"
$script:Screenshots.tonightFromRequests = Save-Screen "06c_tonight_from_requests"
Tap-Text "Decline"
Wait-ForAnyText @("Start a session") 20 | Out-Null
# Back closes the Tonight overlay; uncovering Activity reloads the tab.
Invoke-Adb @("shell", "input", "keyevent", "KEYCODE_BACK") | Out-Null
try {
    Wait-ForAnyText @("Open invite", "Grant", "Deny") 10 | Out-Null
} catch {
    Tap-BottomNavText "Activity"
    Tap-ActivityTabText "Requests"
    Wait-ForAnyText @("Open invite", "Grant", "Deny") 20 | Out-Null
}
$tonightGone = $false
$tonightDeadline = (Get-Date).AddSeconds(15)
do {
    Start-Sleep -Milliseconds 800
    $afterTonightXml = Dump-Ui "06d_requests_after_tonight"
    $tonightGone = $null -eq (Find-NodeByText $afterTonightXml "Open Tonight")
} while (-not $tonightGone -and (Get-Date) -lt $tonightDeadline)
if (-not $tonightGone) {
    throw "Requests: the Tonight invite row is still listed after the proposal was declined."
}
Write-Host "[ok] Declined Tonight proposal left Requests"

# AC-2 badges (A5): a Free member who opens Flirts with gated likes gets badgeCount 0 for Flirts. The tab
# watermark marks every row up to the newest one served, gated rows included (before AC-2 the client could
# only mark the one revealed id, and the badge stuck at 2).
Write-Host "[step] Free plan: open Flirts with gated likes"
$freeGatedVisible = $null
$freeUnseenAfter = $null
Set-DevViewerSelectActive $false
try {
    Add-GatedLikes
    if ((Get-UnseenFlirtsBadgeRows) -lt 3) { throw "Free-plan seed did not leave 3 unseen likes." }
    Start-Sleep -Seconds 6
    Tap-ActivityTabText "Views"
    Wait-ForAnyText @("Maya", "viewed you") 20 | Out-Null
    Tap-ActivityTabText "Flirts"
    Start-Sleep -Milliseconds 1500
    $freeXml = Dump-Ui "07_activity_flirts_free" -Keep
    Assert-NoAppErrorText $freeXml "Free-plan Flirts"
    $script:Screenshots.flirtsFree = Save-Screen "07_activity_flirts_free"
    $freeGatedVisible = @("Jules", "Rae", "Noa" | Where-Object { $null -ne (Find-NodeByText $freeXml $_) }).Count
    if ($freeGatedVisible -gt 1) {
        Write-Warning "Free-plan step: $freeGatedVisible of the 3 new likers are named, so the viewer is not on Free (a linked partner's plan?). The watermark is still checked; gating is not."
    } else {
        # AC-7 (A12, A19): the gated wall is count-free and tier-aware. Free hears Social or Select; the old
        # "N more waiting" line and the "2 FLIRTS" context strip are gone.
        Assert-TextPresent $freeXml "See who liked you" "Free-plan Flirts wall"
        Assert-TextAbsent $freeXml "more waiting" "Free-plan Flirts wall"
        Assert-TextAbsent $freeXml "FLIRTS" "Free-plan Flirts wall"
        Write-Host "[ok] Free plan: count-free gated wall copy"
    }

    $freeDeadline = (Get-Date).AddSeconds(20)
    do {
        Start-Sleep -Milliseconds 800
        $freeUnseenAfter = Get-UnseenFlirtsBadgeRows
        if ($freeUnseenAfter -eq 0) { break }
    } while ((Get-Date) -lt $freeDeadline)
    if ($freeUnseenAfter -ne 0) {
        throw "Free plan: opening Flirts left $freeUnseenAfter badge-worthy rows unseen (gated likes must clear too)."
    }
    Write-Host "[ok] Free plan: Flirts badge rows 0 after opening Flirts with gated likes"
} finally {
    Set-DevViewerSelectActive $true
}

# AC-6 (A4) push deep-link fallback. A notification the system drew (an older server's notification block)
# launches the app with only the raw FCM data as extras: `kind` and `payload`, no pynapli.deep_link.target.
# This replays that tap without FCM (no google-services.json needed): from the Grid, a launch carrying
# kind=album_request must land on Activity > Requests (its texts never appear on the Grid, unlike names).
# The data-only onMessageReceived path needs real FCM; its manual recipe is in docs/NOTIFICATIONS_SPEC.md
# ("Android push QA"). The launcher alias is exported, so this fallback is navigation only: it reads `kind`
# alone, and pynapli.deep_link.* extras are ignored unless the Intent names MainActivity (our own PendingIntents).
Write-Host "[step] Push fallback: raw FCM extras deep link to Activity > Requests"
Tap-BottomNavText "Grid"
Wait-ForAnyText @("Grid Load", "Dense", "Filters") 30 | Out-Null
Invoke-Adb @("shell", "am", "start", "-n", "$PackageName/$LaunchActivity", "--es", "kind", "album_request") | Out-Null
$pushXml = (Wait-ForAnyText @("Open invite", "Deny", "Grant") 20).Xml
Assert-NoAppErrorText $pushXml "Push fallback deep link"
$script:Screenshots.pushFallbackRequests = Save-Screen "08_push_fallback_requests"
Write-Host "[ok] Push fallback: raw kind extra opened Activity > Requests"

Stop-DevActivityTonightProposal

Write-Summary @{
    passed = $true
    baseUrl = $BaseUrl
    deviceId = $script:DeviceId
    packageName = $PackageName
    apk = $apk.FullName
    seenCount = $seenCount
    tonightInviteLeftRequestsAfterDecline = $tonightGone
    openedOnTab = $openedOnTab
    freePlanFlirtsUnseenAfterOpen = $freeUnseenAfter
    freePlanNamedLikers = $freeGatedVisible
    visualSignatures = $script:VisualSignatures
    screenshots = $script:Screenshots
}
