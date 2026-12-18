param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$PackageName = "com.pynapli.app",
    [string]$LaunchActivity = ".DefaultLauncherAlias",
    [string]$DeviceId = "",
    [string]$OutputRoot = "artifacts\android-messages-qa",
    [switch]$SkipSeed,
    [switch]$SkipBuild,
    [switch]$SkipInstall,
    [switch]$KeepAppData,
    [string]$GoldenSpec = "scripts\android-messages-qa-goldens.json",
    [switch]$SkipGoldenAssertions,
    [int]$WaitSeconds = 35,
    # MC-VO: Kai (the sender) and the viewer act over the API with the dev seed password.
    [string]$Password = "PynapliDevPass123!",
    # MC-VO: the running server's log (the installDist copy's stdout redirect). When set, the lines logged
    # from the first view-once open on are checked for the photo's asset id and for any media URL.
    [string]$ServerLogPath = ""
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
    throw "System.Drawing is required for Android Messages screenshot signatures. Run this script on Windows with the local desktop tooling."
}

# Exact text match.
#
# Find-NodeByText is a substring match, so "Message" also matches the "Messages" nav tab. The nav is
# NOT hidden inside an open conversation (verified on device: composer "Message" and nav "Messages"
# are on screen together), which meant a wait on "Message" returned instantly no matter what was
# rendered, and a tap on it could land on the nav bar and navigate away mid-test.
#
# Exact matching is the whole fix — "Messages" is simply not equal to "Message". Deliberately NO
# bottom-nav band here: Find-BottomNavNodeByText's 0.82*height cut works for *finding* the nav (it
# takes the lowest match) but the composer sits at ~0.823*height, just inside it, so reusing that
# threshold to *exclude* the nav also excluded the very node we want.
function Wait-ForContentText {
    param(
        [string]$Text,
        [int]$TimeoutSeconds = $script:WaitSeconds
    )

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    do {
        $xml = Dump-Ui "wait_content"
        # -TextOnly: the composer's "Message" must never be satisfied by some other element's
        # content-desc. This script's local copy had no content-desc pass, so keep that behaviour.
        $node = Find-NodeByExactText $xml $Text -TextOnly
        if ($null -ne $node) { return [pscustomobject]@{ Xml = $xml; Node = $node } }
        Start-Sleep -Milliseconds 500
    } while ((Get-Date) -lt $deadline)

    throw "Timed out waiting for exact text '$Text'."
}

function Tap-ContentText {
    param(
        [string]$Text,
        [int]$TimeoutSeconds = $script:WaitSeconds
    )

    $wait = Wait-ForContentText $Text $TimeoutSeconds
    $bounds = Get-Bounds $wait.Node
    Invoke-Adb @("shell", "input", "tap", "$($bounds.CenterX)", "$($bounds.CenterY)") | Out-Null
    Write-Host "[tap] '$Text' (exact) at $($bounds.CenterX),$($bounds.CenterY)"
}

# MC-6 (M30): a message's Delete/Report live in a menu opened by a long press on the bubble.
function LongPress-ContentText {
    param(
        [string]$Text,
        [int]$TimeoutSeconds = $script:WaitSeconds
    )

    $wait = Wait-ForContentText $Text $TimeoutSeconds
    $bounds = Get-Bounds $wait.Node
    $x = "$($bounds.CenterX)"
    $y = "$($bounds.CenterY)"
    Invoke-Adb @("shell", "input", "swipe", $x, $y, $x, $y, "800") | Out-Null
    Write-Host "[long-press] '$Text' (exact) at $x,$y"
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
        throw "Docker was not found; Android Messages QA needs direct dev database seeding."
    }

    $output = & $docker.Source exec pynapli-postgres psql -U pynapli -d $(if ($env:PYNAPLI_DATABASE_NAME) { $env:PYNAPLI_DATABASE_NAME } elseif ($env:PYNAPLI_DATABASE_URL -match '/([^/?]+)(\?|$)') { $Matches[1] } else { 'pynapli_dev' }) -t -A -v ON_ERROR_STOP=1 -c $Sql 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "Dev SQL failed: $output"
    }
    return ($output | Out-String).Trim()
}

function Reset-DevMessagesState {
    $hashes = @{
        viewer = Get-Sha256Base64Url "dev@pynapli.local"
        kai = Get-Sha256Base64Url "kai@pynapli.local"
        alex = Get-Sha256Base64Url "alex@pynapli.local"
        maya = Get-Sha256Base64Url "maya@pynapli.local"
        noa = Get-Sha256Base64Url "noa@pynapli.local"
        rae = Get-Sha256Base64Url "rae@pynapli.local"
        jules = Get-Sha256Base64Url "jules@pynapli.local"
    }

    $sql = @"
DO `$`$
DECLARE
    viewer_id uuid;
    kai_id uuid;
    alex_id uuid;
    maya_id uuid;
    noa_id uuid;
    rae_id uuid;
    jules_id uuid;
BEGIN
    SELECT id INTO viewer_id FROM users WHERE email_hash = '$($hashes.viewer)';
    SELECT id INTO kai_id FROM users WHERE email_hash = '$($hashes.kai)';
    SELECT id INTO alex_id FROM users WHERE email_hash = '$($hashes.alex)';
    SELECT id INTO maya_id FROM users WHERE email_hash = '$($hashes.maya)';
    SELECT id INTO noa_id FROM users WHERE email_hash = '$($hashes.noa)';
    SELECT id INTO rae_id FROM users WHERE email_hash = '$($hashes.rae)';
    SELECT id INTO jules_id FROM users WHERE email_hash = '$($hashes.jules)';

    IF viewer_id IS NULL OR kai_id IS NULL OR alex_id IS NULL OR maya_id IS NULL OR noa_id IS NULL OR rae_id IS NULL OR jules_id IS NULL THEN
        RAISE EXCEPTION 'Missing one or more dev users for Messages QA.';
    END IF;

    DELETE FROM conversations c
    WHERE c.id IN (
        '00000000-0000-0000-0000-000000009901'::uuid,
        '00000000-0000-0000-0000-000000009902'::uuid,
        '00000000-0000-0000-0000-000000009903'::uuid,
        '00000000-0000-0000-0000-000000009904'::uuid
    )
    OR (
        EXISTS (
            SELECT 1
            FROM conversation_participants cp
            WHERE cp.conversation_id = c.id
              AND cp.user_id = viewer_id
        )
        AND EXISTS (
            SELECT 1
            FROM conversation_participants cp
            WHERE cp.conversation_id = c.id
              AND cp.user_id IN (kai_id, alex_id, maya_id, noa_id, rae_id)
        )
    );

    -- SEC-7: a partner chat invite only counts between linked partners, so the invited-partner thread needs the
    -- viewer linked to its inviter (Noa) for this run. Remove-DevMessagesLink drops it again when the run ends.
    DELETE FROM user_profile_links
    WHERE (user_id = viewer_id AND linked_user_id = noa_id) OR (user_id = noa_id AND linked_user_id = viewer_id);
    INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
    VALUES
        ('00000000-0000-0000-0000-000000009931'::uuid, viewer_id, noa_id, 'active', now() - interval '1 day'),
        ('00000000-0000-0000-0000-000000009932'::uuid, noa_id, viewer_id, 'active', now() - interval '1 day');

    INSERT INTO conversations (id, kind, origin, created_by_user_id, created_at, updated_at)
    VALUES
        ('00000000-0000-0000-0000-000000009901'::uuid, 'direct', 'grid', kai_id, now() - interval '14 minutes', now() - interval '5 minutes'),
        ('00000000-0000-0000-0000-000000009902'::uuid, 'direct', 'swipe', viewer_id, now() - interval '13 minutes', now() - interval '8 minutes'),
        ('00000000-0000-0000-0000-000000009903'::uuid, 'group', 'grid', jules_id, now() - interval '12 minutes', now() - interval '1 minutes'),
        ('00000000-0000-0000-0000-000000009904'::uuid, 'group', 'grid', noa_id, now() - interval '11 minutes', now() - interval '2 minutes');

    INSERT INTO direct_conversations (conversation_id, user_a_id, user_b_id, created_at)
    VALUES
        ('00000000-0000-0000-0000-000000009901'::uuid, LEAST(viewer_id, kai_id), GREATEST(viewer_id, kai_id), now() - interval '14 minutes'),
        ('00000000-0000-0000-0000-000000009902'::uuid, LEAST(viewer_id, alex_id), GREATEST(viewer_id, alex_id), now() - interval '13 minutes');

    INSERT INTO conversation_participants (
        conversation_id,
        user_id,
        role,
        joined_at,
        left_at,
        last_read_at,
        invitation_status,
        invited_by_user_id,
        invited_at,
        invitation_responded_at
    )
    VALUES
        ('00000000-0000-0000-0000-000000009901'::uuid, viewer_id, 'member', now() - interval '14 minutes', NULL, now() - interval '30 minutes', 'active', NULL, NULL, NULL),
        ('00000000-0000-0000-0000-000000009901'::uuid, kai_id, 'member', now() - interval '14 minutes', NULL, now(), 'active', NULL, NULL, NULL),
        ('00000000-0000-0000-0000-000000009902'::uuid, viewer_id, 'member', now() - interval '13 minutes', NULL, now(), 'active', NULL, NULL, NULL),
        ('00000000-0000-0000-0000-000000009902'::uuid, alex_id, 'member', now() - interval '13 minutes', NULL, now(), 'active', NULL, NULL, NULL),
        ('00000000-0000-0000-0000-000000009903'::uuid, viewer_id, 'member', now() - interval '12 minutes', NULL, now(), 'active', NULL, NULL, NULL),
        ('00000000-0000-0000-0000-000000009903'::uuid, jules_id, 'member', now() - interval '12 minutes', NULL, now(), 'active', NULL, NULL, NULL),
        ('00000000-0000-0000-0000-000000009903'::uuid, rae_id, 'member', now() - interval '1 minutes', NULL, now(), 'invited', jules_id, now() - interval '1 minutes', now() - interval '1 minutes'),
        ('00000000-0000-0000-0000-000000009904'::uuid, noa_id, 'member', now() - interval '11 minutes', NULL, now(), 'active', NULL, NULL, NULL),
        ('00000000-0000-0000-0000-000000009904'::uuid, alex_id, 'member', now() - interval '10 minutes', NULL, now(), 'active', NULL, NULL, NULL),
        ('00000000-0000-0000-0000-000000009904'::uuid, viewer_id, 'member', now() - interval '2 minutes', NULL, now(), 'invited', noa_id, now() - interval '2 minutes', NULL);

    INSERT INTO messages (id, conversation_id, sender_user_id, body, moderation_status, created_at)
    VALUES
        ('00000000-0000-0000-0000-000000009911'::uuid, '00000000-0000-0000-0000-000000009901'::uuid, kai_id, 'See you tonight', 'visible', now() - interval '5 minutes'),
        ('00000000-0000-0000-0000-000000009912'::uuid, '00000000-0000-0000-0000-000000009902'::uuid, alex_id, 'Matched from swipe.', 'visible', now() - interval '8 minutes'),
        ('00000000-0000-0000-0000-000000009913'::uuid, '00000000-0000-0000-0000-000000009903'::uuid, jules_id, 'Rae wants to join us.', 'visible', now() - interval '1 minutes'),
        ('00000000-0000-0000-0000-000000009914'::uuid, '00000000-0000-0000-0000-000000009904'::uuid, noa_id, 'Join us when you are ready.', 'visible', now() - interval '2 minutes');

    INSERT INTO partner_chat_invites (
        id,
        thread_id,
        inviter_user_id,
        invited_partner_user_id,
        third_party_status,
        partner_status,
        created_at,
        resolved_at
    )
    VALUES
        ('00000000-0000-0000-0000-000000009921'::uuid, '00000000-0000-0000-0000-000000009903'::uuid, jules_id, rae_id, 'pending', 'accepted', now() - interval '1 minutes', NULL),
        ('00000000-0000-0000-0000-000000009922'::uuid, '00000000-0000-0000-0000-000000009904'::uuid, noa_id, viewer_id, 'accepted', 'pending', now() - interval '2 minutes', NULL);
END
`$`$;
"@

    Invoke-DevSql $sql | Out-Null
    Write-Host "[ok] Seeded Messages QA conversations for dev@pynapli.local"
}

# The viewer is never linked in the shared dev seed (Activity QA reads its plan as its own), so the
# temporary viewer-Noa link made by Reset-DevMessagesState is removed whether this run passes or fails.
function Remove-DevMessagesLink {
    if ($SkipSeed) { return }
    try {
        Invoke-DevSql "DELETE FROM user_profile_links WHERE id IN ('00000000-0000-0000-0000-000000009931'::uuid, '00000000-0000-0000-0000-000000009932'::uuid);" | Out-Null
    } catch {
        Write-Warning "Could not remove the Messages QA viewer link: $($_.Exception.Message)"
    }
}

function Find-DebugApk {
    $candidateRoots = @(
        ".\androidApp\build\outputs\apk\debug",
        ".\androidApp\build\intermediates\apk\debug"
    )

    foreach ($root in $candidateRoots) {
        if (-not (Test-Path $root)) { continue }
        $apk = Get-ChildItem -Path $root -Filter "*.apk" |
            Sort-Object LastWriteTime -Descending |
            Select-Object -First 1
        if ($null -ne $apk) { return $apk }
    }

    return $null
}

function Start-App {
    $component = "$PackageName/$LaunchActivity"
    Grant-QaNotificationPermission -PackageName $PackageName
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        Invoke-Adb @("shell", "am", "force-stop", $PackageName) | Out-Null
        Start-Sleep -Milliseconds 800
        $startOutput = Invoke-Adb @("shell", "am", "start", "-W", "-S", "-n", $component)
        $startText = ($startOutput | Out-String).Trim()
        if ($startText -match "Status:\s+(\S+)" -and $Matches[1] -notin @("ok", "timeout")) {
            throw "Unable to launch $component; Android returned $($Matches[1]). Output: $startText"
        }
        if ($startText -match "Status:\s+timeout") {
            Write-Host "[warn] Android launch wait timed out; continuing until the focused app window is visible."
        }
        Write-Host "[step] Launched $component (attempt $attempt)"

        $deadline = (Get-Date).AddSeconds(60)
        do {
            $processIdText = (& $script:Adb -s $script:DeviceId shell pidof $PackageName 2>$null | Out-String).Trim()
            $windowText = (& $script:Adb -s $script:DeviceId shell dumpsys window 2>$null | Select-String -Pattern "mCurrentFocus|mFocusedApp" | Out-String).Trim()
            if (
                -not [string]::IsNullOrWhiteSpace($processIdText) -and
                $windowText.Contains($PackageName)
            ) {
                return
            }
            Start-Sleep -Milliseconds 500
        } while ((Get-Date) -lt $deadline)
    }

    throw "Unable to launch $component; app process did not become the focused window."
}

function Complete-LoginIfNeeded {
    $landing = Wait-ForAnyText @("Dev login", "Grid Load", "Dense", "Filters") 120
    if ($landing.Text -eq "Dev login") {
        $loginXml = Dump-Ui "00_login" -Keep
        Assert-NoAppErrorText $loginXml "Login"
        $script:Screenshots.login = Save-Screen "00_login"
        Tap-Text "Dev login"

        Wait-ForAnyText @("Allow Pynapli", "Don", "Current location", "Filters", "Grid Load", "Dense") 45 | Out-Null
        Start-Sleep -Milliseconds 1200
        $afterLoginXml = Dump-Ui "after_login"
        $denyNode = Find-NodeByText $afterLoginXml "Don"
        if ($null -ne $denyNode) {
            $promptXml = Dump-Ui "01_notification_prompt" -Keep
            Assert-NoAppErrorText $promptXml "Notification prompt"
            $script:Screenshots.notificationPrompt = Save-Screen "01_notification_prompt"
            $bounds = Get-Bounds $denyNode
            Invoke-Adb @("shell", "input", "tap", "$($bounds.CenterX)", "$($bounds.CenterY)") | Out-Null
            Write-Host "[tap] notification prompt decline at $($bounds.CenterX),$($bounds.CenterY)"
        }
    }
}

function Capture-MessagesStage {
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
    Write-Host "Android Messages QA passed."
    Write-Host "Artifact directory: $script:ArtifactDir"
    Write-Host "Summary: $path"
}

# MC-VO: the view-once steps drive the sender (Kai) over the API, because a single device can't be both
# people and the system photo picker can't be scripted reliably. The viewer acts on the device. The composer
# chip itself (caption disabled, helper copy) is covered by the Compose desktop tests.
$script:KaiViewerConversationId = "00000000-0000-0000-0000-000000009901"

function Invoke-QaApi {
    param(
        [string]$Method,
        [string]$Path,
        [string]$Token = "",
        $Body = $null
    )

    $headers = @{ Accept = "application/json" }
    if ($Token) { $headers.Authorization = "Bearer $Token" }
    $params = @{ Method = $Method; Uri = "$BaseUrl$Path"; Headers = $headers; TimeoutSec = 20; SkipHttpErrorCheck = $true }
    if ($null -ne $Body) {
        $params.ContentType = "application/json"
        $params.Body = $Body | ConvertTo-Json -Depth 6 -Compress
    }
    $response = Invoke-WebRequest @params
    $parsed = $null
    if (-not [string]::IsNullOrWhiteSpace($response.Content)) {
        try { $parsed = $response.Content | ConvertFrom-Json } catch { $parsed = $null }
    }
    return [pscustomobject]@{ StatusCode = [int]$response.StatusCode; Body = $parsed }
}

function Get-QaAccessToken {
    param([string]$Email)

    $login = Invoke-QaApi POST "/v1/auth/email/login" -Body @{
        email = $Email
        password = $Password
        deviceId = "messages-qa-" + [guid]::NewGuid().ToString("N").Substring(0, 8)
        platform = "qa"
        appVersion = "0.1.0"
    }
    if ($login.StatusCode -ne 200) { throw "QA login for $Email failed with HTTP $($login.StatusCode)." }
    if ($null -ne $login.Body.session) { return $login.Body.session.accessToken }
    return $login.Body.accessToken
}

function New-QaChatPhotoBytes {
    param([int]$Index)

    $fills = @("#B0743A", "#3A6E5C", "#6E3A55", "#3A506E")
    $bitmap = [System.Drawing.Bitmap]::new(600, 800)
    $graphics = [System.Drawing.Graphics]::FromImage($bitmap)
    $stream = [System.IO.MemoryStream]::new()
    try {
        $graphics.Clear([System.Drawing.ColorTranslator]::FromHtml($fills[$Index % $fills.Count]))
        $bitmap.Save($stream, [System.Drawing.Imaging.ImageFormat]::Png)
        return $stream.ToArray()
    } finally {
        $stream.Dispose()
        $graphics.Dispose()
        $bitmap.Dispose()
    }
}

# Uploads a fresh chat photo as [Token] and sends it into the Kai-viewer thread. Returns the API response.
function Send-QaChatPhoto {
    param(
        [string]$Token,
        [bool]$ViewOnce,
        [int]$Index,
        [string]$Caption = ""
    )

    # The [byte[]] cast matters: PowerShell unrolls the returned array into object[].
    [byte[]]$bytes = New-QaChatPhotoBytes -Index $Index
    $slot = Invoke-QaApi POST "/v1/messages/media/uploads" $Token @{
        contentType = "image/png"
        byteSize = $bytes.LongLength
        pixelWidth = 600
        pixelHeight = 800
    }
    if ($slot.StatusCode -ne 200) { throw "Chat photo upload slot failed with HTTP $($slot.StatusCode)." }

    $uploadUrl = $slot.Body.uploadUrl
    try {
        $uploadUri = [System.Uri]$uploadUrl
        $uploadUrl = "$BaseUrl$($uploadUri.PathAndQuery)"
    } catch {
        $uploadUrl = $slot.Body.uploadUrl
    }
    $uploadHeaders = @{}
    if ($null -ne $slot.Body.uploadHeaders) {
        foreach ($header in $slot.Body.uploadHeaders.PSObject.Properties) {
            if ($header.Name -ne "Content-Type") { $uploadHeaders[$header.Name] = [string]$header.Value }
        }
    }
    Invoke-WebRequest -Method PUT -Uri $uploadUrl -Headers $uploadHeaders -ContentType "image/png" -Body $bytes -ErrorAction Stop | Out-Null

    return Invoke-QaApi POST "/v1/messages/threads/$script:KaiViewerConversationId/media" $Token @{
        mediaAssetId = $slot.Body.mediaAssetId
        body = $Caption
        viewOnce = $ViewOnce
        clientIdempotencyKey = "messages-qa-" + [guid]::NewGuid().ToString("N")
    }
}

# POST .../view-once/open as [Token]. Never reads or logs the bytes; returns status and the headers checked.
function Invoke-ViewOnceOpen {
    param(
        [string]$Token,
        [string]$MessageId
    )

    $response = Invoke-WebRequest -Method POST -Uri "$BaseUrl/v1/messages/$MessageId/view-once/open" -Headers @{ Authorization = "Bearer $Token" } -TimeoutSec 20 -SkipHttpErrorCheck
    return [pscustomobject]@{
        StatusCode = [int]$response.StatusCode
        ContentType = [string]($response.Headers["Content-Type"] | Select-Object -First 1)
        CacheControl = [string]($response.Headers["Cache-Control"] | Select-Object -First 1)
        ContentDisposition = [string]($response.Headers["Content-Disposition"] | Select-Object -First 1)
    }
}

function Get-ServerLogLength {
    if ([string]::IsNullOrWhiteSpace($ServerLogPath) -or -not (Test-Path $ServerLogPath)) { return 0 }
    return (Get-Item $ServerLogPath).Length
}

# MC-VO: nothing logged from [FromOffset] on names a view-once asset or carries a media URL. Only the new
# part of the log is read: the SEC-3 content check logs an asset id (no bytes) when the photo is sent.
function Assert-ServerLogClean {
    param(
        [long]$FromOffset,
        [string[]]$AssetIds
    )

    if ([string]::IsNullOrWhiteSpace($ServerLogPath)) {
        Write-Host "[warn] -ServerLogPath not set; skipped the view-once server-log check."
        return $false
    }
    $stream = [System.IO.File]::Open($ServerLogPath, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
    try {
        $stream.Seek($FromOffset, [System.IO.SeekOrigin]::Begin) | Out-Null
        $reader = [System.IO.StreamReader]::new($stream)
        $text = $reader.ReadToEnd()
    } finally {
        $stream.Dispose()
    }
    foreach ($assetId in $AssetIds) {
        if ($text.Contains($assetId)) { throw "Server log names a view-once asset id after the open." }
    }
    foreach ($pattern in @("X-Goog-Signature", "/v1/media/local/", "storage.googleapis.com")) {
        if ($text.Contains($pattern)) { throw "Server log carries a media URL ('$pattern') after the view-once open." }
    }
    Write-Host "[ok] Server log after the view-once open names no asset id and no media URL"
    return $true
}

function Resume-App {
    # No -S / force-stop: the point is to come back to the same task after HOME.
    Invoke-Adb @("shell", "am", "start", "-n", "$PackageName/$LaunchActivity") | Out-Null
    Start-Sleep -Milliseconds 1500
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
Set-PynapliQaContext -Adb $script:Adb -DeviceId $script:DeviceId -ArtifactDir $script:ArtifactDir -WaitSeconds $WaitSeconds -DumpMaxAttempts 60
New-Item -ItemType Directory -Force -Path $script:ArtifactDir | Out-Null
$script:Screenshots = @{}
$script:VisualSignatures = @{}

Write-Host "Pynapli Android Messages QA"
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
    throw "Ktor is not healthy at $BaseUrl/health/deep. Start the local server before running Android Messages QA. $($_.Exception.Message)"
}

if (-not $SkipSeed) {
    Write-Host "[step] Seeding dev data and emulator location"
    & pwsh -NoProfile -ExecutionPolicy Bypass -File ".\scripts\seed-dev-data.ps1" -BaseUrl $BaseUrl -SetAndroidEmulatorLocation -DeviceId $script:DeviceId
    if ($LASTEXITCODE -ne 0) { throw "Dev data seed failed." }
}

Write-Host "[step] Resetting and seeding Messages QA rows"
Reset-DevMessagesState

if (-not $SkipBuild) {
    Write-Host "[step] Building androidApp debug APK"
    .\gradlew.bat :androidApp:assembleDebug --console=plain
    if ($LASTEXITCODE -ne 0) { throw "Android debug build failed." }
}

$apk = Find-DebugApk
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

# Any failure past this point still drops the temporary viewer link (see Remove-DevMessagesLink).
trap { Remove-DevMessagesLink; break }

Start-App
Complete-LoginIfNeeded

Wait-ForAnyText @("Grid Load", "Dense", "Filters") 45 | Out-Null
$gridXml = Dump-Ui "02_grid_after_login" -Keep
Assert-NoAppErrorText $gridXml "Grid after login"
$script:Screenshots.gridAfterLogin = Save-Screen "02_grid_after_login"

Tap-BottomNavText "Messages"
Wait-ForAnyText @("Messages", "Jules, Rae", "Noa, Alex", "Kai") 45 | Out-Null
$initialXml = Capture-MessagesStage "messagesInitial" "03_messages_initial"
Assert-TextPresent $initialXml "Partner invite needs your approval" "Initial Messages"
Assert-TextPresent $initialXml "You were invited to join this chat" "Initial Messages"

Tap-Text "Kai"
Wait-ForAnyText @("See you tonight") 30 | Out-Null
# Composer, not the nav tab — see Find-NodeByExactText.
Wait-ForContentText "Message" 30 | Out-Null
$normalThreadXml = Capture-MessagesStage "normalThread" "04_messages_normal_thread"
Assert-TextPresent $normalThreadXml "Kai" "Normal thread"

Tap-Text "Open profile"
Wait-ForAnyText @("Spark", "Open linked partner profile", "Private album") 30 | Out-Null
$threadProfilePeekXml = Capture-MessagesStage "threadProfilePeek" "04b_messages_thread_profile_peek"
Assert-TextPresent $threadProfilePeekXml "Kai" "Thread profile peek"
Tap-Text "Close profile"
# Wait for the composer itself to come back: that is what proves the profile peek actually closed.
# The old @("FROM GRID", "Message") (a context strip MC-6 removed) short-circuited on the nav tab and waited for nothing, so the
# tap below could fire while the peek was still up.
Wait-ForContentText "Message" 30 | Out-Null

Tap-ContentText "Message"
Invoke-Adb @("shell", "input", "keyevent", "KEYCODE_Q") | Out-Null
Invoke-Adb @("shell", "input", "keyevent", "KEYCODE_A") | Out-Null
Wait-ForAnyText @("qa") 10 | Out-Null
Invoke-Adb @("shell", "input", "keyevent", "KEYCODE_BACK") | Out-Null
Start-Sleep -Milliseconds 700
Tap-Text "Send message"
Wait-ForAnyText @("Sent") 30 | Out-Null
$messageSentXml = Capture-MessagesStage "messageSent" "05_messages_sent"
Assert-TextPresent $messageSentXml "qa" "Message send"
Assert-TextPresent $messageSentXml "Sent" "Message send"

LongPress-ContentText "qa"
Wait-ForAnyText @("Delete message") 15 | Out-Null
Tap-Text "Delete message"
# Deleting asks first ("Delete this message? It will be removed for everyone in this chat.").
Wait-ForAnyText @("Delete this message?") 15 | Out-Null
# Exact match: plain Tap-Text "Delete" would hit the dialog title "Delete this message?".
Tap-ContentText "Delete"
Wait-ForAnyText @("You deleted a message") 30 | Out-Null
$messageDeletedXml = Capture-MessagesStage "messageDeleted" "06_messages_deleted"
Assert-TextPresent $messageDeletedXml "You deleted a message" "Message delete"

# ---- MC-VO: view-once photos (Kai sends over the API; the viewer opens on the device) ----
$kaiToken = Get-QaAccessToken "kai@pynapli.local"
$viewerToken = Get-QaAccessToken "dev@pynapli.local"

# Step 1 (server half): a view-once photo carries no caption.
$captioned = Send-QaChatPhoto -Token $kaiToken -ViewOnce $true -Index 0 -Caption "caption"
if ($captioned.StatusCode -ne 400 -or $captioned.Body.code -ne "VIEW_ONCE_NO_CAPTION") {
    throw "A captioned view-once photo was not refused with 400 VIEW_ONCE_NO_CAPTION (HTTP $($captioned.StatusCode))."
}
Write-Host "[ok] Captioned view-once photo refused (VIEW_ONCE_NO_CAPTION)"

$firstViewOnce = Send-QaChatPhoto -Token $kaiToken -ViewOnce $true -Index 1
if ($firstViewOnce.StatusCode -ne 200 -or $firstViewOnce.Body.viewOnce -ne $true -or $null -ne $firstViewOnce.Body.mediaUrl) {
    throw "Kai's view-once send did not come back as a view-once photo without a URL (HTTP $($firstViewOnce.StatusCode))."
}
$firstViewOnceId = $firstViewOnce.Body.messageId
$viewOnceAssetIds = @([string]$firstViewOnce.Body.mediaAssetId)

# Step 2: the inbox previews "View-once photo"; the bubble reads "Tap to view".
Tap-Text "Back"
Wait-ForAnyText @("View-once photo") 30 | Out-Null
$viewOnceInboxXml = Capture-MessagesStage "viewOnceInbox" "06b_messages_view_once_inbox"
Assert-TextPresent $viewOnceInboxXml "View-once photo" "View-once inbox preview"
Tap-Text "Kai"
Wait-ForAnyText @("Tap to view") 30 | Out-Null
$viewOnceThreadXml = Capture-MessagesStage "viewOnceThread" "06c_messages_view_once_thread"
# Step 9: no timer row and no upsell anywhere in the thread.
Assert-TextAbsent $viewOnceThreadXml "Disappearing messages" "View-once thread"

# Step 3: the viewer opens under FLAG_SECURE (screencap is black) and closes itself after about 10 seconds.
$logOffset = Get-ServerLogLength
Tap-Text "Tap to view"
$openedAt = Get-Date
Start-Sleep -Milliseconds 2500
$secureShot = Save-Screen "06d_messages_view_once_viewer_secure"
$script:Screenshots.viewOnceViewerSecure = $secureShot
if (-not $SkipGoldenAssertions -and $null -ne $script:GoldenSpecData) {
    $script:VisualSignatures.viewOnceViewerSecure = Assert-ImageSignature "viewOnceViewerSecure" $secureShot $script:GoldenSpecData.stages.viewOnceViewerSecure
}
Wait-ForAnyText @("Opened") 20 | Out-Null
$closedAfter = ((Get-Date) - $openedAt).TotalSeconds
if ($closedAfter -lt 9) { throw "The view-once viewer closed after $([Math]::Round($closedAfter, 1)) s, before its 10-second countdown." }

# Step 4: the viewer's bubble reads "Opened" and can't be opened again; Kai's copy flips without a refresh.
$viewOnceOpenedXml = Capture-MessagesStage "viewOnceOpened" "06e_messages_view_once_opened"
Assert-TextAbsent $viewOnceOpenedXml "Tap to view" "View-once opened"
$kaiThread = Invoke-QaApi GET "/v1/messages/threads/$script:KaiViewerConversationId" $kaiToken
$kaiCopy = @($kaiThread.Body.messages) | Where-Object { $_.messageId -eq $firstViewOnceId } | Select-Object -First 1
if ($null -eq $kaiCopy -or $kaiCopy.viewOnceOpened -ne $true -or $null -ne $kaiCopy.mediaUrl) {
    throw "Kai's thread does not show the view-once photo as Opened (with no URL)."
}

# Step 5: inside the 30-second recovery window the same viewer is re-served (no-store, inline); after it, 410.
$graceOpen = Invoke-ViewOnceOpen -Token $viewerToken -MessageId $firstViewOnceId
if ($graceOpen.StatusCode -eq 200) {
    if ($graceOpen.ContentType -notmatch "^image/(jpeg|png)") { throw "View-once open answered Content-Type '$($graceOpen.ContentType)'." }
    if ($graceOpen.CacheControl -notmatch "no-store") { throw "View-once open is missing Cache-Control: no-store." }
    if ($graceOpen.ContentDisposition -notmatch "^inline") { throw "View-once open is missing Content-Disposition: inline." }
    Write-Host "[ok] Grace re-serve: image bytes, no-store, inline"
} elseif ($graceOpen.StatusCode -eq 410) {
    Write-Host "[warn] The grace re-serve already answered 410 (the open took longer than expected); headers not checked."
} else {
    throw "The grace re-serve answered HTTP $($graceOpen.StatusCode)."
}
$waitForReplay = 35 - ((Get-Date) - $openedAt).TotalSeconds
if ($waitForReplay -gt 0) { Start-Sleep -Seconds ([int][Math]::Ceiling($waitForReplay)) }
$replay = Invoke-ViewOnceOpen -Token $viewerToken -MessageId $firstViewOnceId
if ($replay.StatusCode -ne 410) { throw "A replayed view-once open after 35 s answered HTTP $($replay.StatusCode), not 410." }
Write-Host "[ok] Replay after the recovery window refused (410)"
$serverLogChecked = Assert-ServerLogClean -FromOffset $logOffset -AssetIds $viewOnceAssetIds

# Step 6: going to the background mid-countdown closes the viewer; the photo is spent.
$secondViewOnce = Send-QaChatPhoto -Token $kaiToken -ViewOnce $true -Index 2
if ($secondViewOnce.StatusCode -ne 200) { throw "Kai's second view-once send failed with HTTP $($secondViewOnce.StatusCode)." }
Wait-ForAnyText @("Tap to view") 30 | Out-Null
Tap-Text "Tap to view"
Start-Sleep -Milliseconds 2500
Invoke-Adb @("shell", "input", "keyevent", "KEYCODE_HOME") | Out-Null
Start-Sleep -Milliseconds 2000
Resume-App
# "Opened" is already on screen from the first photo, so wait for this one's "Tap to view" to go instead.
$backgroundDeadline = (Get-Date).AddSeconds(30)
do {
    Start-Sleep -Milliseconds 500
    $waitBackgroundXml = Dump-Ui "wait_view_once_background"
} while ($null -ne (Find-NodeByText $waitBackgroundXml "Tap to view") -and (Get-Date) -lt $backgroundDeadline)
$backgroundXml = Dump-Ui "06f_messages_view_once_after_background" -Keep
Assert-NoAppErrorText $backgroundXml "View-once after background"
Assert-TextAbsent $backgroundXml "Tap to view" "View-once after background"
$script:Screenshots.viewOnceAfterBackground = Save-Screen "06f_messages_view_once_after_background"

# Step 7: an ordinary photo keeps today's tap-to-reveal.
$normalPhoto = Send-QaChatPhoto -Token $kaiToken -ViewOnce $false -Index 3
if ($normalPhoto.StatusCode -ne 200 -or $normalPhoto.Body.viewOnce -eq $true) { throw "Kai's ordinary photo send failed (HTTP $($normalPhoto.StatusCode))." }
Wait-ForAnyText @("Tap to reveal photo") 30 | Out-Null
Write-Host "[ok] Ordinary photo still shows tap-to-reveal"

# Step 8: "Delete for everyone" on an unopened view-once photo removes it; opening it is then 404.
$thirdViewOnce = Send-QaChatPhoto -Token $kaiToken -ViewOnce $true -Index 0
if ($thirdViewOnce.StatusCode -ne 200) { throw "Kai's third view-once send failed with HTTP $($thirdViewOnce.StatusCode)." }
Wait-ForAnyText @("Tap to view") 30 | Out-Null
$deleted = Invoke-QaApi POST "/v1/messages/$($thirdViewOnce.Body.messageId)/delete" $kaiToken
if ($deleted.StatusCode -ne 200) { throw "Kai's delete of the unopened view-once photo failed with HTTP $($deleted.StatusCode)." }
$deleteDeadline = (Get-Date).AddSeconds(30)
do {
    Start-Sleep -Milliseconds 500
    $afterDeleteXml = Dump-Ui "wait_view_once_deleted"
} while ($null -ne (Find-NodeByText $afterDeleteXml "Tap to view") -and (Get-Date) -lt $deleteDeadline)
Assert-TextAbsent $afterDeleteXml "Tap to view" "Deleted view-once photo"
$deletedOpen = Invoke-ViewOnceOpen -Token $viewerToken -MessageId $thirdViewOnce.Body.messageId
if ($deletedOpen.StatusCode -ne 404) { throw "Opening a deleted view-once photo answered HTTP $($deletedOpen.StatusCode), not 404." }
Write-Host "[ok] Deleted view-once photo is gone and opening it is 404"

Tap-Text "Back"
Wait-ForAnyText @("Messages", "Jules, Rae") 30 | Out-Null

# ---- MC-5 (M28): the in-app message banner opens its chat ----
# The viewer is on the Grid; Kai sends over the API; the socket delta refetches the inbox and the banner shows
# ("New message" under the default discreet detail, the message itself under standard). Its tap opens the chat, not
# the inbox. The banner lasts 4 s, so the tap comes from the same UI dump that found it (Tap-FirstAvailableText).
Tap-BottomNavText "Grid"
Start-Sleep -Milliseconds 1500
$bannerBody = "MC-5 banner check " + [guid]::NewGuid().ToString("N").Substring(0, 6)
$bannerSend = Invoke-QaApi POST "/v1/messages/threads/$script:KaiViewerConversationId/messages" $kaiToken @{
    body = $bannerBody
    clientIdempotencyKey = "messages-qa-" + [guid]::NewGuid().ToString("N")
}
if ($bannerSend.StatusCode -ne 200) { throw "Kai's banner-check message failed with HTTP $($bannerSend.StatusCode)." }
Tap-FirstAvailableText @("New message", $bannerBody) | Out-Null
Wait-ForContentText "Message" 30 | Out-Null
$bannerChatXml = Wait-ForAnyText @($bannerBody) 30
$script:Screenshots.bannerOpenedChat = Save-Screen "06g_messages_banner_opened_chat"
Assert-TextPresent $bannerChatXml.Xml $bannerBody "Banner tap opens the chat"
Write-Host "[ok] Message banner tap opened Kai's chat"
# M22 (tray: two chats give two notifications, opening one clears only its own) needs a real FCM push, which the
# local dev server does not send (no Firebase credentials, AndroidDevPushTokenProvider). It is a manual step with FCM
# configured: docs/MESSAGING_SPEC.md "Push and realtime robustness (MC-5)".
Tap-Text "Back"
Wait-ForAnyText @("Messages", "Jules, Rae") 30 | Out-Null

Tap-Text "Accept"
Wait-ForAnyText @("Rae wants to join us.") 30 | Out-Null
$thirdPartyApprovedXml = Capture-MessagesStage "thirdPartyApproved" "07_messages_third_party_approved"
Assert-TextPresent $thirdPartyApprovedXml "Noa, Alex" "Third-party approved Messages"

Tap-Text "Noa, Alex"
# RT-1 (red team R1, decision D2): an invited partner reads none of the chat, so the prompt sits over
# "No messages yet." and the seeded "Join us when you are ready." stays out of sight.
Wait-ForAnyText @("You were invited to join this chat.") 30 | Out-Null
$invitedPromptXml = Capture-MessagesStage "invitedPartnerPrompt" "08_messages_invited_partner_prompt"
Assert-TextPresent $invitedPromptXml "Decline" "Invited partner prompt"

Tap-Text "Accept"
# "Message" dropped: it matched the nav tab, so this returned before the accept had applied. The
# assertion below is the real check, and it now gets a settled screen to run against.
# D2: after joining, the partner reads only from when they joined, so the pre-join message stays hidden.
$acceptDeadline = (Get-Date).AddSeconds(30)
do {
    Start-Sleep -Milliseconds 500
    $acceptXml = Dump-Ui "wait_accept_applied"
} while ($null -ne (Find-NodeByText $acceptXml "You were invited to join this chat.") -and (Get-Date) -lt $acceptDeadline)
$invitedAcceptedXml = Capture-MessagesStage "invitedPartnerAccepted" "09_messages_invited_partner_accepted"
Assert-TextPresent $invitedAcceptedXml "Noa" "Invited partner accepted"

Remove-DevMessagesLink

Write-Summary @{
    passed = $true
    baseUrl = $BaseUrl
    deviceId = $script:DeviceId
    packageName = $PackageName
    apk = $apk.FullName
    proof = @{
        initialInbox = $true
        normalThreadOpened = $true
        threadProfilePeek = $true
        composerSentMessage = $true
        deletedMessagePlaceholder = $true
        viewOnceCaptionRefused = $true
        viewOnceInboxPreview = $true
        viewOnceViewerSecureFrame = $true
        viewOnceOpenedForBoth = $true
        viewOnceReplayRefused = $true
        viewOnceServerLogClean = $serverLogChecked
        viewOnceClosedOnBackground = $true
        ordinaryPhotoTapToReveal = $true
        viewOnceDeletedIsGone = $true
        messageBannerOpensChat = $true
        thirdPartyApprovalCompleted = $true
        invitedPartnerAccepted = $true
    }
    visualSignatures = $script:VisualSignatures
    screenshots = $script:Screenshots
}
