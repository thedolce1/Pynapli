param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$PackageName = "com.pynapli.app",
    [string]$LaunchActivity = ".DefaultLauncherAlias",
    # Two running emulators, one partner each (the seeded linked couple, scripts\seed-dev-data.ps1).
    [string]$DeviceA = "emulator-5554",
    [string]$DeviceB = "emulator-5556",
    [string]$UserA = "maya@pynapli.local",
    [string]$UserB = "alex@pynapli.local",
    [string]$Password = "PynapliDevPass123!",
    # Seeded single members who can play the target over the API (first one dealt is used).
    [string[]]$TargetCandidates = @("noa", "kai", "theo", "nico"),
    [string]$OutputRoot = "artifacts\android-psync-two-device-qa",
    [switch]$SkipSeed,
    [switch]$SkipInstall,
    [int]$WaitSeconds = 35
)

<#
.SYNOPSIS
    Two-device Psync QA: each linked partner on their own emulator, driven only through the app.

.DESCRIPTION
    Partner A invites on device A, partner B accepts on device B, both press Start, both like every
    card, and the recap shows on both. A seeded single who was dealt into the deck then likes the
    couple back over the API (P-3b pair like-back), which makes a together match. The P-8 couple
    group chat must then appear on both devices: a message sent on one device arrives on the other,
    and no 1:1 is opened beside the group.

    A local dev database holds thousands of members with no known password (load-test users, earlier
    QA sign-ups) who outrank the seeded people, so for the run every Swipe-visible member other than the
    couple and the seeded singles in -TargetCandidates has swipe_visible switched off. Only rows this run
    switched are recorded (table qa_psync2_hidden_loadtest) and switched back at the end, even on failure.
    Dev database only. Requires the server on $BaseUrl (dev sign-up shortcuts on, for the seed) and two
    booted emulators.
#>

$ErrorActionPreference = "Stop"

Import-Module (Join-Path $PSScriptRoot "lib\PynapliQaUi.psm1") -Force -DisableNameChecking
Import-Module (Join-Path $PSScriptRoot "lib\PynapliQaDevice.psm1") -Force -DisableNameChecking

if (-not (Test-Path ".\gradlew.bat")) { throw "Run this script from the Pynapli repo root." }

$script:Adb = Find-Adb
$timestamp = Get-Date -Format "yyyyMMdd-HHmmss"
$script:ArtifactDir = Join-Path (Get-Location) (Join-Path $OutputRoot $timestamp)
New-Item -ItemType Directory -Force -Path $script:ArtifactDir | Out-Null
$script:Results = [System.Collections.Generic.List[object]]::new()
$script:ShotNumber = 0
$script:WaitSeconds = $WaitSeconds
$dbName = if ($env:PYNAPLI_DATABASE_NAME) { $env:PYNAPLI_DATABASE_NAME } else { "pynapli_dev" }

function Use-Device {
    param([string]$DeviceId)
    Set-PynapliQaContext -Adb $script:Adb -DeviceId $DeviceId -ArtifactDir $script:ArtifactDir -WaitSeconds $script:WaitSeconds -DumpMaxAttempts 12
    $script:CurrentDevice = $DeviceId
}

function Add-Result {
    param([string]$Step, [bool]$Ok, [string]$Detail = "")
    $script:Results.Add([pscustomobject]@{ step = $Step; ok = $Ok; detail = $Detail })
    $mark = if ($Ok) { "PASS" } else { "FAIL" }
    $suffix = if ([string]::IsNullOrWhiteSpace($Detail)) { "" } else { "  ($Detail)" }
    Write-Host "$mark $Step$suffix"
}

function Save-Step {
    param([string]$Name)
    $script:ShotNumber++
    $label = if ($script:CurrentDevice -eq $DeviceA) { "A" } else { "B" }
    Save-Screen ("{0:D2}_{1}_{2}" -f $script:ShotNumber, $label, $Name) | Out-Null
}

function Test-TextAppears {
    param([string]$Text, [int]$TimeoutSeconds = 30)
    $started = Get-Date
    try {
        $wait = Wait-ForAnyText @($Text) $TimeoutSeconds
        return [pscustomobject]@{ Found = $true; Seconds = [int]((Get-Date) - $started).TotalSeconds; Xml = $wait.Xml }
    } catch {
        return [pscustomobject]@{ Found = $false; Seconds = $TimeoutSeconds; Xml = $null }
    }
}

function Invoke-Api {
    param([string]$Method, [string]$Path, [string]$Token = "", $Body = $null)
    $headers = @{}
    if ($Token) { $headers["Authorization"] = "Bearer $Token" }
    $params = @{ Method = $Method; Uri = "$BaseUrl$Path"; Headers = $headers; ContentType = "application/json"; TimeoutSec = 20 }
    if ($null -ne $Body) { $params["Body"] = ($Body | ConvertTo-Json -Depth 6 -Compress) }
    return Invoke-RestMethod @params
}

function Get-ApiToken {
    param([string]$Email)
    $login = Invoke-Api POST "/v1/auth/email/login" -Body @{
        email = $Email; password = $Password; platform = "qa"; appVersion = "0.1.0"
        deviceId = "psync2-qa-" + [guid]::NewGuid().ToString("N").Substring(0, 8)
    }
    if ($null -ne $login.session) { return $login.session.accessToken }
    return $login.accessToken
}

function Invoke-Sql {
    param([string]$Sql)
    $output = $Sql | docker exec -i pynapli-postgres psql -U pynapli -d $dbName -v ON_ERROR_STOP=1 -t -A 2>&1
    if ($LASTEXITCODE -ne 0) { throw "SQL failed: $output" }
    return $output
}

function Clear-RateLimits {
    try { docker exec pynapli-redis sh -c "redis-cli --scan --pattern 'pynapli:rate:*' | xargs -r redis-cli del" | Out-Null } catch { }
}

# `adb input text` on a slower emulator (the API 34 AVD) can drop or reorder keystrokes in one long
# burst ("alex@" arrived as "laex@"). Type in short chunks, clearing the field first.
function Set-FieldText {
    param([string]$Label, [string]$Value)
    Tap-ExactText $Label 60
    Invoke-Adb @("shell", "input", "keyevent", "KEYCODE_MOVE_END") | Out-Null
    $clear = @("shell", "input", "keyevent") + @(1..40 | ForEach-Object { "67" })
    Invoke-Adb $clear | Out-Null
    for ($i = 0; $i -lt $Value.Length; $i += 4) {
        $chunk = $Value.Substring($i, [Math]::Min(4, $Value.Length - $i))
        Invoke-Adb @("shell", "input", "text", $chunk) | Out-Null
        Start-Sleep -Milliseconds 150
    }
}

function Start-DeviceSession {
    param([string]$Email)
    Invoke-Adb @("shell", "pm", "clear", $PackageName) | Out-Null
    foreach ($permission in @("POST_NOTIFICATIONS", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION")) {
        Invoke-AdbBestEffort @("shell", "pm", "grant", $PackageName, "android.permission.$permission")
    }
    # On the slower API 34 AVD, `pm clear`'s task removal times out after the next launch has begun and
    # kills the new process ("Destroy timeout of remove-task"), leaving a blank splash. Let it settle,
    # then launch, and relaunch once if the app is not running.
    Start-Sleep -Seconds 4
    Invoke-AdbBestEffort @("shell", "am", "force-stop", $PackageName)
    for ($launch = 1; $launch -le 2; $launch++) {
        Invoke-Adb @("shell", "am", "start", "-n", "$PackageName/$LaunchActivity") | Out-Null
        Start-Sleep -Seconds 6
        $running = (& $script:Adb -s $script:CurrentDevice shell pidof $PackageName 2>$null)
        if (-not [string]::IsNullOrWhiteSpace("$running")) { break }
        Invoke-AdbBestEffort @("shell", "am", "force-stop", $PackageName)
    }
    Tap-ExactText "Sign in" 60
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        Set-FieldText "Email" $Email
        if ($null -ne (Find-NodeByExactText (Dump-Ui "email_check") $Email)) { break }
    }
    Set-FieldText "Password" $Password
    Invoke-Adb @("shell", "input", "keyevent", "4") | Out-Null
    Start-Sleep -Seconds 1
    $xml = Dump-Ui "sign_in"
    $signIn = @(Get-UiTextNodes $xml | Where-Object { $_.GetAttribute("text") -eq "Sign in" } | Sort-Object { (Get-Bounds $_).CenterY })
    Tap-Node $signIn[-1] "Sign in"
    $signedIn = Test-TextAppears "Swipe" 45
    Add-Result "$Email signs in on $script:CurrentDevice" $signedIn.Found "$($signedIn.Seconds)s"
}

# A full-screen "It's a match" moment can sit over any screen; close it so navigation works.
function Close-MatchMoment {
    $xml = Dump-Ui "moment_check"
    if ($null -ne (Find-NodeByExactText $xml "Keep swiping")) {
        Save-Step "match_moment"
        Tap-ExactText "Keep swiping" 10
        Start-Sleep -Seconds 1
        return $true
    }
    return $false
}

function Open-Psync {
    Tap-BottomNavText "Swipe"
    Start-Sleep -Seconds 2
    Tap-ExactText "Psync"
    Start-Sleep -Seconds 2
}

# Likes every card until the recap shows. Returns the number of likes tapped.
function Invoke-LikeEveryCard {
    param([int]$MaxCards = 12)
    $likes = 0
    for ($i = 0; $i -lt $MaxCards; $i++) {
        $xml = Dump-Ui "deck_step"
        if ($null -ne (Find-NodeByText $xml "Psync recap")) { break }
        $like = Find-NodeByExactText $xml "Like"
        if ($null -eq $like) {
            Start-Sleep -Seconds 1
            continue
        }
        Tap-Node $like "Like"
        $likes++
        Start-Sleep -Milliseconds 900
    }
    return $likes
}

function Send-ChatMessage {
    param([string]$Body)
    Tap-ExactText "Message" 15
    Invoke-Adb @("shell", "input", "text", ($Body -replace ' ', '%s')) | Out-Null
    Invoke-Adb @("shell", "input", "keyevent", "4") | Out-Null
    Start-Sleep -Milliseconds 500
    $xml = Dump-Ui "composer"
    $send = Get-UiTextNodes $xml | Where-Object { $_.GetAttribute("content-desc") -eq "Send message" } | Select-Object -First 1
    if ($null -eq $send) {
        $send = $xml.SelectNodes("//node") | Where-Object { $_.GetAttribute("content-desc") -eq "Send message" } | Select-Object -First 1
    }
    Tap-Node $send "Send message"
}

try {
    $health = Invoke-RestMethod -Uri "$BaseUrl/health/deep" -TimeoutSec 5
    if ($health.status -ne "ok") { throw "Unexpected health status" }
} catch {
    throw "Ktor is not healthy at $BaseUrl/health/deep. Start the local server first."
}

foreach ($device in @($DeviceA, $DeviceB)) {
    if (-not (& $script:Adb devices | Select-String "^$device\s+device")) { throw "Device $device is not connected." }
}

if (-not $SkipSeed) {
    foreach ($device in @($DeviceA, $DeviceB)) {
        Write-Host "[step] Seeding dev data and the location of $device"
        & pwsh -NoProfile -ExecutionPolicy Bypass -File ".\scripts\seed-dev-data.ps1" -BaseUrl $BaseUrl -SetAndroidEmulatorLocation -DeviceId $device | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Dev data seed failed." }
    }
}

if (-not $SkipInstall) {
    $apk = Get-ChildItem -Path ".\androidApp\build\outputs\apk\debug" -Filter "*.apk" | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($null -eq $apk) { throw "No debug APK found. Build :androidApp:assembleDebug first." }
    foreach ($device in @($DeviceA, $DeviceB)) {
        Use-Device $device
        Write-Host "[step] Installing on $device"
        Invoke-Adb @("install", "-r", $apk.FullName) | Out-Null
    }
}

Clear-RateLimits
$tokenA = Get-ApiToken $UserA
$tokenB = Get-ApiToken $UserB
$userIdA = (Invoke-Api GET "/v1/me" $tokenA).user.userId
$userIdB = (Invoke-Api GET "/v1/me" $tokenB).user.userId

$hiddenTable = "qa_psync2_hidden_loadtest"
try {
    # Fresh start for the couple: no open session, a free daily allowance, earlier answers aged out, and
    # nothing left from an earlier run of this script with the seeded singles (matches, unmatches, groups).
    foreach ($token in @($tokenA, $tokenB)) {
        $open = (Invoke-Api GET "/v1/me/psync/session" $token).session
        if ($null -ne $open) { try { Invoke-Api POST "/v1/psync/sessions/$($open.id)/leave" $token | Out-Null } catch { } }
    }
    $candidateNames = ($TargetCandidates | ForEach-Object { "'" + (Get-Culture).TextInfo.ToTitleCase($_) + "'" }) -join ","
    Invoke-Sql @"
UPDATE psync_sessions s SET started_at = s.started_at - interval '2 days'
WHERE s.started_at > now() - interval '25 hours'
  AND EXISTS (SELECT 1 FROM psync_session_participants a WHERE a.session_id = s.id AND a.user_id = '$userIdA')
  AND EXISTS (SELECT 1 FROM psync_session_participants b WHERE b.session_id = s.id AND b.user_id = '$userIdB');
UPDATE psync_session_actions SET created_at = created_at - interval '31 days'
WHERE actor_user_id IN ('$userIdA', '$userIdB') AND created_at > now() - interval '31 days';
CREATE TEMP TABLE singles AS SELECT p.user_id FROM profiles p WHERE p.display_name IN ($candidateNames);
DELETE FROM conversations c USING psync_match_conversations pm
 WHERE pm.conversation_id = c.id AND pm.target_user_id IN (SELECT user_id FROM singles)
   AND pm.partner_low_user_id = LEAST('$userIdA'::uuid, '$userIdB'::uuid) AND pm.partner_high_user_id = GREATEST('$userIdA'::uuid, '$userIdB'::uuid);
DELETE FROM conversations c USING direct_conversations dc
 WHERE dc.conversation_id = c.id
   AND ((dc.user_a_id IN ('$userIdA', '$userIdB') AND dc.user_b_id IN (SELECT user_id FROM singles))
     OR (dc.user_b_id IN ('$userIdA', '$userIdB') AND dc.user_a_id IN (SELECT user_id FROM singles)));
DELETE FROM matches WHERE (user_a IN ('$userIdA', '$userIdB') AND user_b IN (SELECT user_id FROM singles))
                       OR (user_b IN ('$userIdA', '$userIdB') AND user_a IN (SELECT user_id FROM singles));
DELETE FROM swipe_unmatches WHERE (user_a IN ('$userIdA', '$userIdB') AND user_b IN (SELECT user_id FROM singles))
                             OR (user_b IN ('$userIdA', '$userIdB') AND user_a IN (SELECT user_id FROM singles));
-- Either partner's Swipe history with a person keeps that person out of the couple's deck (PSYNC_SPEC),
-- so earlier runs' swipes on the singles, both ways, are cleared.
DELETE FROM swipe_actions WHERE (actor_user_id IN ('$userIdA', '$userIdB') AND target_user_id IN (SELECT user_id FROM singles))
                             OR (target_user_id IN ('$userIdA', '$userIdB') AND actor_user_id IN (SELECT user_id FROM singles));
UPDATE discovery_settings SET together_enabled = true WHERE user_id IN (SELECT user_id FROM singles);
CREATE TABLE IF NOT EXISTS $hiddenTable (user_id uuid PRIMARY KEY);
INSERT INTO $hiddenTable
SELECT ds.user_id FROM discovery_settings ds JOIN profiles p ON p.user_id = ds.user_id
WHERE ds.swipe_visible
  AND ds.user_id NOT IN (SELECT user_id FROM singles)
  AND ds.user_id NOT IN ('$userIdA', '$userIdB')
ON CONFLICT DO NOTHING;
UPDATE discovery_settings SET swipe_visible = false WHERE user_id IN (SELECT user_id FROM $hiddenTable);
"@ | Out-Null
    # The shared Swipe candidate pool is cached for 15 s; let it expire so the deal sees the change.
    Start-Sleep -Seconds 16

    Write-Host ""
    Write-Host "== Both partners sign in on their own device =="
    Use-Device $DeviceA
    Start-DeviceSession $UserA
    Use-Device $DeviceB
    Start-DeviceSession $UserB

    Write-Host ""
    Write-Host "== A invites on device A; B accepts on device B =="
    Use-Device $DeviceA
    Open-Psync
    $setup = Test-TextAppears "Invite partner" 20
    Add-Result "A sees the Psync setup" $setup.Found
    Tap-ExactText "10"
    Tap-ExactText "Invite partner"
    $waiting = Test-TextAppears "Waiting for" 20
    Add-Result "A waits for the partner after inviting" $waiting.Found
    Save-Step "invited"

    Use-Device $DeviceB
    Open-Psync
    $invite = Test-TextAppears "invited you to Psync" 30
    Add-Result "B sees A's invite on device B" $invite.Found "$($invite.Seconds)s"
    Save-Step "invite_received"
    Tap-ExactText "Accept"
    $bothInB = Test-TextAppears "You're both in" 20
    Add-Result "B is ready after accepting" $bothInB.Found

    Use-Device $DeviceA
    $bothInA = Test-TextAppears "You're both in" 30
    Add-Result "A learns B accepted without a refresh" $bothInA.Found "$($bothInA.Seconds)s"

    Write-Host ""
    Write-Host "== Both press Start =="
    Tap-ExactText "Start"
    $waitStart = Test-TextAppears "Waiting for" 15
    Add-Result "A waits for B to start" $waitStart.Found
    Use-Device $DeviceB
    Tap-ExactText "Start"
    $deckB = Test-TextAppears "reviewed" 30
    Add-Result "B's deck appears once both started" $deckB.Found "$($deckB.Seconds)s"
    Use-Device $DeviceA
    $deckA = Test-TextAppears "reviewed" 30
    Add-Result "A's deck appears without a refresh" $deckA.Found "$($deckA.Seconds)s"
    Save-Step "deck"

    $session = (Invoke-Api GET "/v1/me/psync/session" $tokenA).session
    $sessionId = $session.id
    $cards = @((Invoke-Api GET "/v1/psync/sessions/$sessionId/deck" $tokenA).cards)
    $cardIds = @($cards | ForEach-Object { $_.card.userId; $_.userId } | Where-Object { $_ })
    Add-Result "the deck was dealt" ($cards.Count -gt 0) "$($cards.Count) cards"

    Write-Host ""
    Write-Host "== Both like every card =="
    $likesA = Invoke-LikeEveryCard
    $partnerProgress = Test-TextAppears "Waiting for" 5
    Use-Device $DeviceB
    $finishedA = Test-TextAppears "has finished" 30
    Add-Result "B sees A finished, without A's choices" $finishedA.Found "$($finishedA.Seconds)s"
    Save-Step "partner_finished"
    $likesB = Invoke-LikeEveryCard
    $recapB = Test-TextAppears "Psync recap" 30
    Add-Result "B's recap shows" $recapB.Found
    Save-Step "recap"
    Use-Device $DeviceA
    $recapA = Test-TextAppears "Psync recap" 30
    Add-Result "A's recap shows without a refresh" $recapA.Found "$($recapA.Seconds)s"
    Save-Step "recap"
    $serverRecap = Invoke-Api GET "/v1/psync/sessions/$sessionId/recap" $tokenA
    Add-Result "every card was liked by both" ($serverRecap.bothLikedCount -eq $cards.Count) "likes A=$likesA B=$likesB bothLiked=$($serverRecap.bothLikedCount) reviewed=$($serverRecap.profilesReviewed)"

    Write-Host ""
    Write-Host "== A dealt single likes the couple back (P-3b) =="
    $dealtNames = Invoke-Sql "SELECT p.user_id || '|' || p.display_name FROM psync_session_cards c JOIN profiles p ON p.user_id = c.target_user_id WHERE c.session_id = '$sessionId' ORDER BY c.position;"
    $target = $null
    foreach ($line in @($dealtNames)) {
        $parts = "$line".Split('|')
        if ($parts.Count -eq 2 -and $TargetCandidates -contains $parts[1].ToLowerInvariant()) { $target = [pscustomobject]@{ Id = $parts[0]; Name = $parts[1] }; break }
    }
    Add-Result "a seeded single was dealt to play the target" ($null -ne $target) (@($dealtNames) -join ', ')
    if ($null -eq $target) { throw "No seeded single in the deck." }
    Clear-RateLimits
    $tokenT = Get-ApiToken "$($target.Name.ToLowerInvariant())@pynapli.local"
    $likeBack = Invoke-Api POST "/v1/swipe/like-back" $tokenT @{ targetUserId = $userIdA; pairSessionId = $sessionId }
    Add-Result "$($target.Name)'s like-back matches both partners" ($null -ne $likeBack.match -and $null -ne $likeBack.pairMatch)
    $groupFromResponse = $likeBack.match.conversationId
    Start-Sleep -Seconds 3
    $groupId = Invoke-Sql "SELECT conversation_id FROM psync_match_conversations WHERE target_user_id = '$($target.Id)' AND partner_low_user_id = LEAST('$userIdA'::uuid, '$userIdB'::uuid) AND partner_high_user_id = GREATEST('$userIdA'::uuid, '$userIdB'::uuid);"
    $groupId = "$groupId".Trim()
    Add-Result "one couple group exists for the three" (-not [string]::IsNullOrWhiteSpace($groupId)) $groupId
    Add-Result "the like-back response names the group" ($groupFromResponse -eq $groupId) "$groupFromResponse"

    $expectedTitleA = (Invoke-Sql "SELECT string_agg(p.display_name, ', ' ORDER BY cp.joined_at, p.display_name) FROM conversation_participants cp JOIN profiles p ON p.user_id = cp.user_id WHERE cp.conversation_id = '$groupId' AND cp.user_id <> '$userIdA';").Trim()

    Write-Host ""
    Write-Host "== The group on device A =="
    Use-Device $DeviceA
    # The match moment may already cover the recap; otherwise close the recap first.
    $moment = Test-TextAppears "It's a match" 15
    if (-not $moment.Found) {
        Tap-ExactText "Done" 10
        $moment = Test-TextAppears "It's a match" 10
    }
    if ($moment.Found) {
        Save-Step "match_moment"
        Tap-ExactText "Send a message" 10
    } else {
        Tap-BottomNavText "Messages"
        Start-Sleep -Seconds 3
        Save-Step "messages_rail"
        Tap-Text $target.Name 15
    }
    $openA = Test-TextAppears "PSYNC MATCH" 20
    Add-Result "A opens the couple group ($(if ($moment.Found) { 'from the match moment' } else { 'from the rail' }))" $openA.Found
    $xml = Dump-Ui "group_a"
    Add-Result "A's group header names B and the target" ($null -ne (Find-NodeByText $xml $target.Name) -and $null -ne (Find-NodeByText $xml "Alex")) $expectedTitleA
    Save-Step "group_open"
    Send-ChatMessage "Hi from Maya"
    $sentA = Test-TextAppears "Hi from Maya" 15
    Add-Result "A's message shows in the group" $sentA.Found

    Write-Host ""
    Write-Host "== The group on device B =="
    Use-Device $DeviceB
    Start-Sleep -Seconds 2
    Close-MatchMoment | Out-Null
    if ($null -ne (Find-NodeByExactText (Dump-Ui "recap_check") "Done")) { Tap-ExactText "Done" 10 }
    Start-Sleep -Seconds 2
    Close-MatchMoment | Out-Null
    Tap-BottomNavText "Messages"
    Start-Sleep -Seconds 3
    Close-MatchMoment | Out-Null
    $inboxB = Test-TextAppears "Hi from Maya" 30
    Add-Result "B's inbox shows the group with A's message" $inboxB.Found "$($inboxB.Seconds)s"
    Save-Step "inbox"
    Tap-Text "Hi from Maya" 10
    $openB = Test-TextAppears "PSYNC MATCH" 20
    Add-Result "B opens the couple group" $openB.Found
    Save-Step "group_open"
    Send-ChatMessage "Hi from Alex"
    $sentB = Test-TextAppears "Hi from Alex" 15
    Add-Result "B's reply shows in the group" $sentB.Found

    Use-Device $DeviceA
    $liveA = Test-TextAppears "Hi from Alex" 30
    Add-Result "A sees B's reply in the open group without a refresh" $liveA.Found "$($liveA.Seconds)s"
    Save-Step "group_reply"

    $inboxT = Invoke-Api GET "/v1/messages/threads" $tokenT
    $groupT = @($inboxT.items) | Where-Object { $_.conversationId -eq $groupId } | Select-Object -First 1
    Add-Result "the target's inbox has the group with the latest message" ($null -ne $groupT -and $groupT.lastMessage.body -eq "Hi from Alex") "unread=$($groupT.unreadCount)"
    Add-Result "the target can unmatch the couple from the group" ($groupT.unmatchEndsPsyncMatch -eq $true)
    $oneToOnes = (Invoke-Sql @"
SELECT count(*) FROM direct_conversations dc
WHERE (dc.user_a_id = '$($target.Id)' AND dc.user_b_id IN ('$userIdA', '$userIdB'))
   OR (dc.user_b_id = '$($target.Id)' AND dc.user_a_id IN ('$userIdA', '$userIdB'));
"@).Trim()
    Add-Result "no 1:1 was opened beside the group" ($oneToOnes -eq "0") "1:1s=$oneToOnes"
} catch {
    Add-Result "run completed" $false $_.Exception.Message
    try { Save-Step "error" } catch { }
} finally {
    try {
        Invoke-Sql @"
UPDATE discovery_settings SET swipe_visible = true WHERE user_id IN (SELECT user_id FROM $hiddenTable);
DROP TABLE IF EXISTS $hiddenTable;
"@ | Out-Null
        Write-Host "[ok] load-test users' swipe visibility restored"
    } catch {
        Write-Host "[warn] could not restore load-test visibility: $($_.Exception.Message) (table $hiddenTable kept)"
    }
}

$summaryPath = Join-Path $script:ArtifactDir "qa-summary.json"
$failed = @($script:Results | Where-Object { -not $_.ok })
@{ passed = ($failed.Count -eq 0); devices = @($DeviceA, $DeviceB); results = $script:Results } |
    ConvertTo-Json -Depth 6 | Set-Content -Path $summaryPath -Encoding UTF8
Write-Host ""
Write-Host "Artifacts: $script:ArtifactDir"
if ($failed.Count -gt 0) {
    throw "Two-device Psync QA failed: $($failed.Count) step(s): $(($failed | ForEach-Object { $_.step }) -join '; ')"
}
Write-Host "Two-device Psync QA passed."
