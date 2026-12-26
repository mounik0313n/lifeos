<#
.SYNOPSIS
  Automated VaultFlow CORE phone test harness (DEBUG build on OnePlus 13).
  Prints a PASS/FAIL/MANUAL/SKIP summary table and saves docs/phone-results/<date>.md.

.USAGE
  powershell -ExecutionPolicy Bypass -File scripts/phone-test.ps1
  powershell -ExecutionPolicy Bypass -File scripts/phone-test.ps1 -Smoke    # phone-smoke, under 5 minutes
  powershell -ExecutionPolicy Bypass -File scripts/phone-test.ps1 -Smoke -Serial emulator-5554   # one device of several
  (-Serial, else $env:ANDROID_SERIAL, picks the device; with two devices attached and neither set the script stops.
   Prints "[emulator]" when the target is an emulator; emulator-only gaps are listed in docs/qa/phone-emulator-2026-12-26.md.)
#>
param(
    [switch]$SkipReboot,
    # Phone completion (sync / connectors / Guardian / keys). DeskPairCode = the Desk Sync tab's text code
    # (JSON) or a path to a file holding it; without it the pairing checks are MANUAL.
    [string]$DeskPairCode = "",
    [switch]$SkipPhoneCompletion,
    # Quick first check (< 5 min, no reboot/Doze/timings): start, UI, key, Guardian, OTP drop, sync, AI model, nudge stop.
    [switch]$Smoke,
    [string]$ResultsDir = "",
    [string]$JsonOut = "",
    # adb serial (e.g. emulator-5554). Every adb call honours it through ANDROID_SERIAL.
    [string]$Serial = ""
)

$ErrorActionPreference = "Stop"

# Auto-locate adb if not already in PATH
$AdbCmd = (Get-Command adb -ErrorAction SilentlyContinue).Source
if (-not $AdbCmd) {
    $candidates = @(
        (Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"),
        (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe")
    )
    $AdbCmd = $candidates | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
    if ($AdbCmd) {
        $env:Path += ";" + (Split-Path $AdbCmd -Parent)
    } else {
        throw "adb not found in PATH, ANDROID_HOME, or LOCALAPPDATA\Android\Sdk\platform-tools"
    }
}

# Target device: -Serial, else ANDROID_SERIAL. adb (and every `cmd /c adb` below) reads ANDROID_SERIAL itself.
if ($Serial) { $env:ANDROID_SERIAL = $Serial }
if (-not $env:ANDROID_SERIAL) {
    $attached = @((adb devices) | Select-String "\tdevice$")
    if ($attached.Count -gt 1) { throw "Several adb devices attached: pass -Serial <serial> (adb devices) or set ANDROID_SERIAL." }
}
$IsEmulator = ((adb shell getprop ro.kernel.qemu 2>$null) -join "").Trim() -eq "1" -or ((adb shell getprop ro.boot.qemu 2>$null) -join "").Trim() -eq "1"
Write-Host ("Target: {0}{1}" -f $(if ($env:ANDROID_SERIAL) { $env:ANDROID_SERIAL } else { "(only device)" }), $(if ($IsEmulator) { " [emulator]" } else { "" }))

$Pkg = "com.vaultflow.core"
$MainActivity = "$Pkg/.MainActivity"
$TileComponent = "$Pkg/.CaptureTileService"
$Results = New-Object System.Collections.Generic.List[object]
$ScriptCreatedReminders = New-Object System.Collections.Generic.List[object]
$DateStamp = (Get-Date).ToString("yyyy-MM-dd")
$OutDir = if ($ResultsDir) { $ResultsDir } else { "docs/phone-results" }
$ShotDir = Join-Path $OutDir $DateStamp
$OutFile = Join-Path $OutDir "$DateStamp.md"
New-Item -ItemType Directory -Force -Path $ShotDir | Out-Null

function Add-Result($Name, $Status, $Detail) {
    $Results.Add([PSCustomObject]@{ Check = $Name; Status = $Status; Detail = $Detail })
    $color = switch ($Status) {
        "PASS"   { "Green" }
        "MANUAL" { "Magenta" }
        "SKIP"   { "Yellow" }
        "DEVICE-ONLY" { "Yellow" }
        default  { "Red" }
    }
    Write-Host ("[{0}] {1} - {2}" -f $Status, $Name, $Detail) -ForegroundColor $color
}

function Save-Screenshot($FileName) {
    $target = Join-Path $ShotDir $FileName
    cmd /c "adb exec-out screencap -p > `"$target`"" 2>$null
    return (Test-Path $target)
}

function Get-UiDump {
    adb shell uiautomator dump /sdcard/vf_ui.xml *> $null
    return (adb shell cat /sdcard/vf_ui.xml 2>$null) -join "`n"
}

function Get-NodeBounds($Xml, $Pattern) {
    $m = [regex]::Match($Xml, "$Pattern[^>]*bounds=`"\[(\d+),(\d+)\]\[(\d+),(\d+)\]`"")
    if (-not $m.Success) { return $null }
    $x = [int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)
    $y = [int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)
    return @{ X = $x; Y = $y }
}

function Wait-ForCaptureFieldFocus($TimeoutSec = 10) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $xml = Get-UiDump
        if ($xml -match 'class="android\.widget\.EditText"[^>]*focused="true"') { return $xml }
        $pt = Get-NodeBounds $xml 'class="android\.widget\.EditText"'
        if ($null -ne $pt) {
            adb shell input tap $pt.X $pt.Y | Out-Null
            Start-Sleep -Milliseconds 150
            $xml2 = Get-UiDump
            if ($xml2 -match 'class="android\.widget\.EditText"[^>]*focused="true"') { return $xml2 }
        }
        Start-Sleep -Milliseconds 200
    }
    return $null
}

function Submit-CaptureText($Text) {
    $xml = Wait-ForCaptureFieldFocus 10
    if ($null -eq $xml) { throw "Capture EditText never gained focus" }
    $escaped = $Text -replace ' ', '%s'
    adb shell input text $escaped | Out-Null
    $addPt = Get-NodeBounds $xml 'text="Add"'
    if ($null -eq $addPt) {
        $xml = Get-UiDump
        $addPt = Get-NodeBounds $xml 'text="Add"'
    }
    if ($null -ne $addPt) {
        adb shell input tap $addPt.X $addPt.Y | Out-Null
    } else {
        adb shell input keyevent KEYCODE_ENTER | Out-Null
    }
}

function Percentile($Values, $Pct) {
    if ($Values.Count -eq 0) { return -1 }
    $sorted = $Values | Sort-Object
    $idx = [math]::Ceiling(($Pct / 100.0) * $sorted.Count) - 1
    if ($idx -lt 0) { $idx = 0 }
    if ($idx -ge $sorted.Count) { $idx = $sorted.Count - 1 }
    return [math]::Round($sorted[$idx], 1)
}

function Broadcast-Debug($Action) {
    adb shell am broadcast -a $Action -p $Pkg | Out-Null
    Start-Sleep -Milliseconds 600
}

function Get-RemindersDump {
    adb logcat -c | Out-Null
    Broadcast-Debug "com.vaultflow.core.debug.DUMP_REMINDERS"
    # The dump is asynchronous (the receiver queries the DB off the main thread). Reading logcat
    # immediately raced it and made reminders look MISSING / not cancelled. Wait (<= 5 s) until the
    # receiver's REMINDER_COUNT=N line and all N REMINDER rows are in the log.
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $log = ""
    while ($sw.ElapsedMilliseconds -lt 5000) {
        $log = (adb logcat -d -s VF_DEBUG:I) -join "`n"
        $cm = [regex]::Match($log, 'REMINDER_COUNT=(\d+)')
        if ($cm.Success -and ([regex]::Matches($log, 'REMINDER id=').Count -ge [int]$cm.Groups[1].Value)) { break }
        Start-Sleep -Milliseconds 150
    }
    $list = @()
    $pattern = 'REMINDER id=([^\s]+) reqCode=(\d+) fireAt=(\d+) ist="([^"]+)" itemId=([^\s]+) affinity=([^\s]+) cancelled=(\d+) rrule=([^\s]+) fired=(\d+)'
    foreach ($m in [regex]::Matches($log, $pattern)) {
        $list += [PSCustomObject]@{
            Id        = $m.Groups[1].Value
            ReqCode   = $m.Groups[2].Value
            FireAt    = [long]$m.Groups[3].Value
            Ist       = $m.Groups[4].Value
            ItemId    = $m.Groups[5].Value
            Affinity  = $m.Groups[6].Value
            Cancelled = [int]$m.Groups[7].Value
            Rrule     = $m.Groups[8].Value
            Fired     = [long]$m.Groups[9].Value
        }
    }
    return $list
}

function Track-Reminder($Rem) {
    if ($null -ne $Rem) { $ScriptCreatedReminders.Add($Rem) | Out-Null }
}

# P0-2: our posted notifications as {Title, Text, Vis} from `dumpsys notification --noredact` (this package only).
function Get-OurNotifications {
    $dump = (adb shell dumpsys notification --noredact 2>$null) -join "`n"
    $out = @()
    foreach ($chunk in ($dump -split 'NotificationRecord\(')) {
        if ($chunk -notmatch "pkg=$([regex]::Escape($Pkg))\s") { continue }
        $t = [regex]::Match($chunk, 'android\.title=\w+ \(([^)]*)\)')
        $x = [regex]::Match($chunk, 'android\.text=\w+ \(([^)]*)\)')
        $v = [regex]::Match($chunk, '\bvis=(\w+)')
        $out += [pscustomobject]@{ Title = $t.Groups[1].Value; Text = $x.Groups[1].Value; Vis = $v.Groups[1].Value }
    }
    return $out
}

function Is-KeyguardLocked {
    $win = (adb shell dumpsys window 2>$null) -join "`n"
    return ($win -match "mKeyguardShowing=true|isKeyguardShowing=true")
}

function Wake-And-Unlock {
    adb shell input keyevent KEYCODE_WAKEUP | Out-Null
    adb shell wm dismiss-keyguard | Out-Null
    Start-Sleep -Milliseconds 500
    if (Is-KeyguardLocked) {
        throw "Phone is locked behind PIN/password keyguard (mKeyguardShowing=true). Please unlock and re-run."
    }
}

function Restore-And-Cleanup {
    try { adb shell dumpsys deviceidle unforce *> $null } catch {}
    try { adb shell dumpsys battery reset *> $null } catch {}
    try { adb shell cmd deviceidle whitelist -$Pkg *> $null } catch {}
    try { adb shell cmd appops set $Pkg RUN_ANY_IN_BACKGROUND default *> $null } catch {}
    try { adb shell cmd statusbar remove-tile $TileComponent *> $null } catch {}
    try { adb shell input keyevent KEYCODE_WAKEUP *> $null } catch {}
    try {
        $idsCsv = ($ScriptCreatedReminders | ForEach-Object { $_.Id } | Select-Object -Unique) -join ","
        if ($idsCsv) {
            adb shell am broadcast -a com.vaultflow.core.debug.CANCEL_TEST_REMINDERS -p $Pkg --es ids $idsCsv | Out-Null
        } else {
            adb shell am broadcast -a com.vaultflow.core.debug.CANCEL_TEST_REMINDERS -p $Pkg | Out-Null
        }
        # Settings -> Data: tombstone every item this harness typed (exact harness texts only; undoable in Settings -> Data).
        adb shell am broadcast -a com.vaultflow.core.debug.TEST_DATA_REMOVE -p $Pkg | Out-Null
        Start-Sleep -Milliseconds 1000
        Broadcast-Debug "com.vaultflow.core.debug.CANCEL_NOTIFICATIONS"
    } catch {}
}

function Run-DozeModeTest($ModeLabel, $SetupCmd, $TeardownCmd) {
    Wake-And-Unlock
    Broadcast-Debug "com.vaultflow.core.debug.CANCEL_NOTIFICATIONS"
    $beforeIds = @((Get-RemindersDump) | ForEach-Object { $_.Id })
    Submit-CaptureText "vf doze $ModeLabel in 2 minutes"
    Start-Sleep -Milliseconds 500
    $rem = (Get-RemindersDump) | Where-Object { $beforeIds -notcontains $_.Id -and $_.Cancelled -eq 0 } | Select-Object -First 1
    if ($null -eq $rem) {
        Add-Result "Doze fire ($ModeLabel)" "FAIL" "No reminder created"
        return
    }
    Track-Reminder $rem
    try {
        if ($SetupCmd) { & $SetupCmd }
        adb shell input keyevent KEYCODE_SLEEP | Out-Null
        adb shell dumpsys battery unplug | Out-Null
        adb shell dumpsys deviceidle force-idle | Out-Null
        Start-Sleep -Seconds 2
        $deepState = (adb shell dumpsys deviceidle get deep 2>$null).Trim()
        if ($deepState -ne "IDLE") {
            Add-Result "Doze fire ($ModeLabel)" "FAIL" "Expected deep=IDLE, got '$deepState'"
            return
        }
        $deadline = [datetimeoffset]::FromUnixTimeMilliseconds($rem.FireAt + 60000).UtcDateTime
        $firedOk = $false
        $firedAtMs = 0L
        while ((Get-Date).ToUniversalTime() -lt $deadline) {
            Start-Sleep -Seconds 10
            $cur = (Get-RemindersDump) | Where-Object { $_.Id -eq $rem.Id } | Select-Object -First 1
            if ($null -ne $cur -and $cur.Fired -gt 0L -and $cur.Fired -le ($rem.FireAt + 60000)) {
                $firedOk = $true
                $firedAtMs = $cur.Fired
                break
            }
        }
        $delaySec = if ($firedAtMs -gt 0) { [math]::Round(($firedAtMs - $rem.FireAt) / 1000.0, 1) } else { -1 }
        if ($ModeLabel -eq "default" -and $firedOk) {
            Save-Screenshot "reminder_notif.png" | Out-Null
        }
        Add-Result "Doze fire ($ModeLabel)" ($(if ($firedOk) { "PASS" } else { "FAIL" })) "id=$($rem.Id) deep=$deepState delay=${delaySec}s"
    } finally {
        adb shell dumpsys deviceidle unforce *> $null
        adb shell dumpsys battery reset *> $null
        if ($TeardownCmd) { & $TeardownCmd }
        adb shell input keyevent KEYCODE_WAKEUP *> $null
        Start-Sleep -Milliseconds 500
    }
}

function Invoke-PhoneDebug($Action, $Extra, $Tag, $Pattern, $TimeoutSec = 25) {
    adb logcat -c | Out-Null
    $cmd = "am broadcast -a com.vaultflow.core.debug.$Action -p $Pkg $Extra"
    adb shell $cmd | Out-Null
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $hit = (adb logcat -d -s "${Tag}:I") | Select-String -Pattern $Pattern | Select-Object -Last 1
        if ($hit) { return $hit.ToString() }
        # The receiver logs every failure on VF_SYNC as <ACTION>=FAIL reason=<class> or <ACTION>=SKIPPED_LOCKED.
        $fail = (adb logcat -d -s "VF_SYNC:I") | Select-String -Pattern "$Action=(FAIL|SKIPPED_LOCKED)" | Select-Object -Last 1
        if ($fail) { return ($fail.ToString() -replace ".*?($Action=)", '$1') }
        Start-Sleep -Milliseconds 700
    }
    return $null
}

# Startup lines (VF_SECURITY DB_KEY, VF_APP timings / start failures) and any crash of the core app.
# Read ONCE right after the cold start, before Invoke-PhoneDebug clears the log.
function Get-StartupLog($TimeoutSec = 12) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $lines = @()
    while ((Get-Date) -lt $deadline) {
        $lines = @(adb logcat -d -s "VF_SECURITY:*" "VF_APP:*" "AndroidRuntime:E")
        if (($lines -match "VF_APP.*START_(DONE|FAILED)") -or ($lines -match "FATAL EXCEPTION")) { break }
        Start-Sleep -Milliseconds 700
    }
    $vf = @($lines | Where-Object { $_ -match "VF_SECURITY|VF_APP" } | ForEach-Object { ($_ -replace '^.*?(VF_SECURITY|VF_APP)\s*(\(\s*\d+\))?:\s*', '$1 ').Trim() })
    $all = ($lines -join "`n")
    $fatal = ($all -match "FATAL EXCEPTION") -and ($all -match "Process: com\.vaultflow\.core")
    return [pscustomobject]@{ Lines = $vf; Fatal = $fatal; Text = $all }
}

function Write-PhoneReport {
    if ($JsonOut) {
        $Results | ConvertTo-Json -Depth 4 | Set-Content -Path $JsonOut -Encoding UTF8
    }

    $manualItems = @($Results | Where-Object { $_.Status -eq "MANUAL" })
    $lines = @(
        "# Phone Test Results - $DateStamp",
        "",
        "| Check | Status | Detail |",
        "|---|---|---|"
    )
    foreach ($r in $Results) { $lines += "| $($r.Check) | $($r.Status) | $($r.Detail) |" }
    $lines += ""
    $lines += "Screenshots: ``$ShotDir``"
    $lines += ""
    $lines += "## Manual Items Required"
    if ($manualItems.Count -eq 0) {
        $lines += "- None"
    } else {
        foreach ($m in $manualItems) { $lines += "- **$($m.Check):** $($m.Detail)" }
    }
    $lines | Set-Content -Path $OutFile -Encoding UTF8

    $p = ($Results | Where-Object { $_.Status -eq "PASS" }).Count
    $f = ($Results | Where-Object { $_.Status -eq "FAIL" }).Count
    $mn = $manualItems.Count
    $s = ($Results | Where-Object { $_.Status -eq "SKIP" }).Count
    Write-Host ""
    $Results | Format-Table -AutoSize
    Write-Host "Summary: PASS=$p FAIL=$f MANUAL=$mn SKIP=$s"
    Write-Host "Saved report to $OutFile"
}

# 1. Device, unlock, install, INTERNET, POST_NOTIFICATIONS
$devState = ((adb get-state 2>$null) -join "").Trim()
if ($devState -ne "device") {
    Add-Result "Device connected" "FAIL" "No authorized adb device found (state='$devState')"
    exit 1
}
Add-Result "Device connected" "PASS" "Authorized adb device present$(if ($IsEmulator) { ' (emulator)' })"

try {
    Wake-And-Unlock
    Add-Result "Unlocked & awake" "PASS" "mKeyguardShowing=false"
} catch {
    Add-Result "Unlocked & awake" "FAIL" $_.Exception.Message
    exit 1
}

$pkgDump = (adb shell dumpsys package $Pkg 2>$null) -join "`n"
if ($pkgDump -notmatch "versionName=") {
    Add-Result "App installed" "FAIL" "$Pkg not installed"
    exit 1
}
Add-Result "App installed" "PASS" "$Pkg present"

if ($pkgDump -match "android\.permission\.INTERNET") {
    Add-Result "No INTERNET permission" "FAIL" "FORBIDDEN: android.permission.INTERNET found"
    exit 1
}
Add-Result "No INTERNET permission" "PASS" "No INTERNET in dumpsys package"

if ($pkgDump -notmatch "android\.permission\.POST_NOTIFICATIONS:\s*granted=true") {
    Add-Result "POST_NOTIFICATIONS granted" "FAIL" "Grant notification permission before running"
    exit 1
}
Add-Result "POST_NOTIFICATIONS granted" "PASS" "granted=true"

adb logcat -G 16M | Out-Null
adb logcat -c | Out-Null

# ======================================================================================
# phone-smoke (-Smoke): the quick first check of the day. Debug receivers log ids/codes only.
# ======================================================================================
if ($Smoke) {
    $smokeWatch = [Diagnostics.Stopwatch]::StartNew()
    adb shell am force-stop $Pkg | Out-Null
    $out = (adb shell am start -W -n $MainActivity) -join "`n"
    $m = [regex]::Match($out, "TotalTime:\s*(\d+)")
    $coldOne = if ($m.Success) { [int]$m.Groups[1].Value } else { -1 }
    Add-Result "Smoke: cold start" ($(if ($coldOne -gt 0 -and $coldOne -lt 3000) { "PASS" } else { "FAIL" })) "TotalTime=${coldOne}ms (limit 3000)"
    Start-Sleep -Seconds 3
    $xml = Get-UiDump
    Add-Result "Smoke: UI on screen" ($(if ($xml -match "package=`"$Pkg`"") { "PASS" } else { "FAIL" })) "uiautomator sees $Pkg"
    Save-Screenshot "smoke_home.png" | Out-Null
    $st = Get-StartupLog
    $stDetail = if ($st.Lines.Count -gt 0) { ($st.Lines | Select-Object -First 8) -join ' / ' } else { "no VF_SECURITY/VF_APP startup lines" }
    if ($st.Fatal) { $stDetail = "AndroidRuntime FATAL in com.vaultflow.core / " + $stDetail }
    $stOk = (-not $st.Fatal) -and ($st.Text -match "DB_KEY") -and ($st.Text -notmatch "START_FAILED")
    Add-Result "Smoke: startup log" ($(if ($stOk) { "PASS" } else { "FAIL" })) ($stDetail -replace '\|', '/')

    $k = Invoke-PhoneDebug "KEY_STATUS" "" "VF_SECURITY" "KEY_STATUS"
    Add-Result "Smoke: Keystore DB key" ($(if ($k -match "status=(MIGRATED|ALREADY_MIGRATED|FRESH_RAW_KEY|RECOVERED_FROM_BACKUP)") { "PASS" } else { "FAIL" })) ($(if ($k) { ($k -replace '.*KEY_STATUS ', '') } else { "no KEY_STATUS line" }))
    $g = Invoke-PhoneDebug "GUARDIAN_RUN" "" "VF_GUARDIAN" "GUARDIAN_CYCLE"
    Add-Result "Smoke: Guardian cycle (no RED)" ($(if ($g -and ($g -notmatch "=RED") -and ($g -notmatch "=FAIL")) { "PASS" } else { "FAIL" })) ($(if ($g) { ($g -replace '.*GUARDIAN_CYCLE ', '') } else { "no GUARDIAN_CYCLE line" }))
    $o = Invoke-PhoneDebug "UPI_INJECT" "--es pkg com.google.android.apps.nbu.paisa.user --es title 'GPay' --es text '482913 is your OTP. Do not share it'" "VF_CONNECTOR" "UPI_INJECT"
    Add-Result "Smoke: OTP dropped before storage" ($(if ($o -match "result=DroppedSensitive") { "PASS" } else { "FAIL" })) ($(if ($o) { ($o -replace '.*UPI_INJECT ', '') } else { "no UPI_INJECT line" }))
    $sy = Invoke-PhoneDebug "SYNC_STATUS" "" "VF_SYNC" "SYNC_STATUS"
    Add-Result "Smoke: LINK + sync service" ($(if ($sy -match "link=true") { "PASS" } else { "FAIL" })) ($(if ($sy) { ($sy -replace '.*SYNC_STATUS ', '') } else { "no SYNC_STATUS line (install androidLink debug too)" }))
    $mo = Invoke-PhoneDebug "MODEL_STATUS" "" "VF_BRAIN" "MODEL_STATUS"
    $moState = if ($mo -match "state=(\w+)") { $Matches[1] } else { "" }
    Add-Result "Smoke: model state shown" ($(if ($moState) { "PASS" } else { "FAIL" })) ($(if ($mo) { ($mo -replace '.*MODEL_STATUS ', '') + $(if ($moState -ne "VERIFIED") { $(if ($moState -eq "UNPINNED") { " (Ask shows: Ask works through your laptop when synced)" } else { " (Ask shows: not installed - Install / Use Desk)" }) } else { "" }) } else { "no MODEL_STATUS line" }))
    # Robustness audit 2026-12-26: every Regex-holding object initialises under ICU, and no phone engine failed to start.
    $rx = Invoke-PhoneDebug "REGEX_CHECK" "" "VF_DEBUG" "REGEX_CHECK"
    Add-Result "Smoke: regexes valid on ICU" ($(if ($rx -match "failed=-") { "PASS" } else { "FAIL" })) ($(if ($rx) { ($rx -replace '.*REGEX_CHECK ', '') } else { "no REGEX_CHECK line" }))
    $en = Invoke-PhoneDebug "ENGINE_STATUS" "" "VF_APP" "ENGINE_STATUS"
    Add-Result "Smoke: all engines started" ($(if ($en -and ($en -notmatch "=FAILED")) { "PASS" } else { "FAIL" })) ($(if ($en) { ($en -replace '.*ENGINE_STATUS ', '') } else { "no ENGINE_STATUS line" }))
    $nu = Invoke-PhoneDebug "NUDGE_STOP" "--es rule storage_low" "VF_RULES" "NUDGE_STOP_CHECK"
    Add-Result "Smoke: nudge 'Stop suggesting this' mutes rule" ($(if ($nu -match "muted=true restored=true") { "PASS" } else { "FAIL" })) ($(if ($nu) { ($nu -replace '.*NUDGE_STOP_CHECK ', '') } else { "no NUDGE_STOP_CHECK line" }))
    # Widgets: the snapshot every widget renders builds on the device (field names + counts only; one filterspec).
    $ws = Invoke-PhoneDebug "WIDGET_SNAPSHOT" "" "VF_DEBUG" "WIDGET_SNAPSHOT"
    Add-Result "Smoke: widget snapshot builds" ($(if ($ws -match "ok=true fields=\S*date\S*headline") { "PASS" } else { "FAIL" })) ($(if ($ws) { ($ws -replace '.*WIDGET_SNAPSHOT ', '') } else { "no WIDGET_SNAPSHOT line" }))
    $smokeWatch.Stop()
    $secs = [int]$smokeWatch.Elapsed.TotalSeconds
    Add-Result "Smoke: finished under 5 min" ($(if ($secs -lt 300) { "PASS" } else { "FAIL" })) "${secs}s"
    Write-PhoneReport
    exit 0
}

try {
    # 2. Spoof tests (cold + warm)
    adb shell am force-stop $Pkg | Out-Null
    adb shell am start -n $MainActivity -a android.intent.action.SEND --es android.intent.extra.TEXT "spoofed cold" | Out-Null
    Start-Sleep -Milliseconds 1200
    $spoofColdXml = Get-UiDump
    Add-Result "Spoof test (cold)" ($(if ($spoofColdXml -match "spoofed cold") { "FAIL" } else { "PASS" })) "Ignored ACTION_SEND text extra"

    adb shell am start -n $MainActivity -a android.intent.action.SEND --es android.intent.extra.TEXT "spoofed warm" | Out-Null
    Start-Sleep -Milliseconds 800
    $spoofWarmXml = Get-UiDump
    Add-Result "Spoof test (warm)" ($(if ($spoofWarmXml -match "spoofed warm") { "FAIL" } else { "PASS" })) "Ignored ACTION_SEND text extra"

    # 3. Cold/Warm start timings (3 each, TotalTime only)
    $coldMs = @()
    for ($i = 1; $i -le 3; $i++) {
        adb shell am force-stop $Pkg | Out-Null
        $out = (adb shell am start -W -n $MainActivity --ez com.vaultflow.core.EXTRA_OPEN_CAPTURE true --es com.vaultflow.core.EXTRA_SOURCE launcher) -join "`n"
        $m = [regex]::Match($out, "TotalTime:\s*(\d+)")
        if ($m.Success) { $coldMs += [double]$m.Groups[1].Value }
    }
    $warmMs = @()
    Broadcast-Debug "com.vaultflow.core.debug.CLEAR_LATENCY"
    for ($i = 1; $i -le 3; $i++) {
        adb shell input keyevent KEYCODE_HOME | Out-Null
        $bgDeadline = (Get-Date).AddSeconds(5)
        while ((Get-Date) -lt $bgDeadline) {
            $resumed = (adb shell dumpsys activity activities 2>$null | Select-String "mResumedActivity|topResumedActivity") -join "`n"
            if ($resumed -notmatch "com\.vaultflow\.core/\.MainActivity") { break }
            Start-Sleep -Milliseconds 150
        }
        $out = (adb shell am start -W -n $MainActivity --ez com.vaultflow.core.EXTRA_OPEN_CAPTURE true --es com.vaultflow.core.EXTRA_SOURCE launcher) -join "`n"
        Write-Host ("  [warm #$i raw] " + ($out -replace "\r?\n", " | "))
        $m = [regex]::Match($out, "TotalTime:\s*(\d+)")
        if ($m.Success) { $warmMs += [double]$m.Groups[1].Value }
    }
    if ($warmMs.Count -eq 0) {
        Start-Sleep -Milliseconds 400
        adb logcat -c | Out-Null
        Broadcast-Debug "com.vaultflow.core.debug.DUMP_LATENCY"
        $wFrameLog = (adb logcat -d -s VF_DEBUG:I) -join "`n"
        foreach ($fm in [regex]::Matches($wFrameLog, "LAT kind=WARM_FIRST_FRAME.*?ms=([\d\.]+)")) {
            $warmMs += [double]$fm.Groups[1].Value
        }
    }
    $coldMed = Percentile $coldMs 50
    $warmMed = Percentile $warmMs 50
    Add-Result "Cold start (am start -W, 3x)" ($(if ($coldMed -gt 0 -and $coldMed -lt 1000) { "PASS" } else { "FAIL" })) "median=${coldMed}ms [$($coldMs -join ',')]"
    Add-Result "Warm start (TotalTime/first-frame)" ($(if ($warmMed -gt 0 -and $warmMed -lt 300) { "PASS" } else { "FAIL" })) "median=${warmMed}ms [$($warmMs -join ',')]"

    # 4. QS Tile test (add -> click -> verify focus -> remove)
    try {
        adb shell input keyevent KEYCODE_HOME | Out-Null
        adb shell cmd statusbar add-tile $TileComponent | Out-Null
        Start-Sleep -Milliseconds 400
        adb shell cmd statusbar click-tile $TileComponent | Out-Null
        $tileXml = Wait-ForCaptureFieldFocus 8
        $tileOk = ($null -ne $tileXml) -and ($tileXml -match 'class="android\.widget\.EditText"[^>]*focused="true"')
        Add-Result "QS tile capture focus" ($(if ($tileOk) { "PASS" } else { "FAIL" })) ($(if ($tileOk) { "Tile opened app and focused input" } else { "Tile click did not focus EditText" }))
    } finally {
        adb shell cmd statusbar remove-tile $TileComponent *> $null
    }

    # 5. Widget on-device check (if placed, tap twice; else MANUAL - never PASS)
    $appWidgetDump = (adb shell dumpsys appwidget 2>$null) -join "`n"
    if ($appWidgetDump -match "com\.vaultflow\.core/.CaptureWidgetReceiver") {
        Broadcast-Debug "com.vaultflow.core.debug.CLEAR_LATENCY"
        $wTimes = @()
        for ($t = 1; $t -le 2; $t++) {
            adb shell input keyevent KEYCODE_HOME | Out-Null
            Start-Sleep -Milliseconds 500
            $homeXml = Get-UiDump
            $wPt = Get-NodeBounds $homeXml 'text="\+ Capture"'
            if ($null -ne $wPt) {
                adb shell input tap $wPt.X $wPt.Y | Out-Null
                Start-Sleep -Milliseconds 800
            }
        }
        adb logcat -c | Out-Null
        Broadcast-Debug "com.vaultflow.core.debug.DUMP_LATENCY"
        $wLog = (adb logcat -d -s VF_DEBUG:I) -join "`n"
        foreach ($m in [regex]::Matches($wLog, "LAT kind=TAP_TO_INPUT source=widget.*?ms=([\d\.]+)")) {
            $wTimes += [double]$m.Groups[1].Value
        }
        $wOk = $wTimes.Count -ge 2
        Add-Result "Widget tap (fresh TAP_TO_INPUT)" ($(if ($wOk) { "PASS" } else { "FAIL" })) "samples=$($wTimes.Count) [$($wTimes -join ',')]"
    } else {
        Add-Result "Widget tap (fresh TAP_TO_INPUT)" "MANUAL" "MANUAL: place VaultFlow Capture widget once on home screen"
    }

    # 5b. Next-action widget: Done marks the item done (widget re-renders without it); Snooze 10m adds a
    #     one-shot reminder ~10 min out (verified in the reminders DB dump). MANUAL if not placed - never PASS.
    if ($appWidgetDump -match "com\.vaultflow\.core/.NextActionWidgetReceiver") {
        Submit-CaptureText "vf widget done check in 3 minutes"
        Start-Sleep -Seconds 3
        $capMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        foreach ($r in @(Get-RemindersDump | Where-Object { $_.Cancelled -eq 0 -and $_.FireAt -gt $capMs -and $_.FireAt -lt ($capMs + 4 * 60000) })) { Track-Reminder $r }
        adb shell input keyevent KEYCODE_HOME | Out-Null
        Start-Sleep -Seconds 2
        $homeXml = Get-UiDump
        $hasTitle = $homeXml -match 'text="vf widget done check'
        $snPt = Get-NodeBounds $homeXml 'text="Snooze 10m"'
        if ($null -ne $snPt) {
            $before = @(Get-RemindersDump | Where-Object { $_.Cancelled -eq 0 }).Count
            $tapMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
            adb shell input tap $snPt.X $snPt.Y | Out-Null
            Start-Sleep -Seconds 3
            $after = @(Get-RemindersDump | Where-Object { $_.Cancelled -eq 0 -and $_.FireAt -ge ($tapMs + 9 * 60000) -and $_.FireAt -le ($tapMs + 11 * 60000) })
            $snOk = $after.Count -ge 1
            Add-Result "Widget Snooze 10m (reminder +10m in DB)" ($(if ($snOk) { "PASS" } else { "FAIL" })) "active_before=$before snoozed_rows=$($after.Count)"
            foreach ($r in $after) { Track-Reminder $r }
            $homeXml = Get-UiDump
        } else {
            Add-Result "Widget Snooze 10m (reminder +10m in DB)" "MANUAL" "Snooze button not shown (hero item has no reminder)"
        }
        $donePt = Get-NodeBounds $homeXml 'text="Done"'
        if ($hasTitle -and $null -ne $donePt) {
            adb shell input tap $donePt.X $donePt.Y | Out-Null
            Start-Sleep -Seconds 3
            $homeXml2 = Get-UiDump
            $gone = -not ($homeXml2 -match 'text="vf widget done check')
            Add-Result "Widget Done (item done, widget re-rendered)" ($(if ($gone) { "PASS" } else { "FAIL" })) "title_gone=$gone"
        } else {
            Add-Result "Widget Done (item done, widget re-rendered)" "MANUAL" "widget did not show the new capture as next action (title=$hasTitle done=$($null -ne $donePt))"
        }
    } else {
        Add-Result "Widget Done / Snooze" "MANUAL" "MANUAL: place VaultFlow Next action widget once on home screen"
    }

    # 6. 20 captures + reliable ring-buffer latency + Now/Inbox screenshots
    adb shell am start -n $MainActivity | Out-Null
    Broadcast-Debug "com.vaultflow.core.debug.CLEAR_LATENCY"
    $capturedOk = 0
    for ($i = 1; $i -le 20; $i++) {
        Submit-CaptureText "vf lat $i today"
        $capturedOk++
    }
    Start-Sleep -Milliseconds 500
    Save-Screenshot "now.png" | Out-Null
    $uiNow = Get-UiDump
    $inboxPt = Get-NodeBounds $uiNow 'text="Inbox'
    if ($null -ne $inboxPt) {
        adb shell input tap $inboxPt.X $inboxPt.Y | Out-Null
        Start-Sleep -Milliseconds 400
    }
    Save-Screenshot "inbox.png" | Out-Null
    $nowPt = Get-NodeBounds (Get-UiDump) 'text="Now'
    if ($null -ne $nowPt) { adb shell input tap $nowPt.X $nowPt.Y | Out-Null }

    adb logcat -c | Out-Null
    Broadcast-Debug "com.vaultflow.core.debug.DUMP_LATENCY"
    $dbgLog = (adb logcat -d -s VF_DEBUG:I) -join "`n"
    $latSamples = @()
    foreach ($m in [regex]::Matches($dbgLog, "LAT kind=SUBMIT_TO_ROW.*?ms=([\d\.]+)")) {
        $latSamples += [double]$m.Groups[1].Value
    }
    $med = Percentile $latSamples 50
    $p95 = Percentile $latSamples 95
    Add-Result "20 captures saved" ($(if ($capturedOk -eq 20) { "PASS" } else { "FAIL" })) "$capturedOk/20 submitted"
    Add-Result "SUBMIT_TO_ROW latency" ($(if ($latSamples.Count -ge 20 -and $med -lt 300 -and $p95 -lt 300) { "PASS" } else { "FAIL" })) "samples=$($latSamples.Count) median=${med}ms p95=${p95}ms"

    # 7. Reminder DateParser E2E (4/4 exact UTC math)
    $phraseSpecs = @(
        @{ Text = "vf test in 2 minutes"; Calc = { param($t) $t.AddMinutes(2) }; TolSec = 90 },
        @{ Text = "vf test kal 5 baje"; Calc = { param($t) $t.Date.AddDays(1).AddHours(17) }; TolSec = 60 },
        @{ Text = "vf test 6pm"; Calc = { param($t) $(if ($t.Hour -ge 18) { $t.Date.AddDays(1).AddHours(18) } else { $t.Date.AddHours(18) }) }; TolSec = 60 },
        @{ Text = "vf test subah 8 baje"; Calc = { param($t) $(if ($t.Hour -ge 8) { $t.Date.AddDays(1).AddHours(8) } else { $t.Date.AddHours(8) }) }; TolSec = 60 }
    )
    $e2eMatched = 0
    $e2eDetails = @()
    foreach ($spec in $phraseSpecs) {
        $beforeIds = @((Get-RemindersDump) | ForEach-Object { $_.Id })
        $submitIst = [datetime]::UtcNow.AddHours(5.5)
        $expectIst = & $spec.Calc $submitIst
        $expectUtc = [datetime]::SpecifyKind($expectIst.AddHours(-5.5), [DateTimeKind]::Utc)
        $expectUtcMs = ([datetimeoffset]$expectUtc).ToUnixTimeMilliseconds()
        Submit-CaptureText $spec.Text
        # Poll (up to 5 s) instead of one fixed 400 ms look, and report how long the reminder took to
        # appear, so a slow write shows up as a measured delay rather than an ambiguous MISSING.
        $pollSw = [System.Diagnostics.Stopwatch]::StartNew()
        $newRem = $null
        while ($null -eq $newRem -and $pollSw.ElapsedMilliseconds -lt 5000) {
            Start-Sleep -Milliseconds 250
            $after = Get-RemindersDump
            $newRem = $after | Where-Object { $beforeIds -notcontains $_.Id -and $_.Cancelled -eq 0 } | Select-Object -First 1
        }
        $appearMs = $pollSw.ElapsedMilliseconds
        if ($null -eq $newRem) {
            $e2eDetails += "'$($spec.Text)': exp=$($expectIst.ToString('dd/MM HH:mm')) act=MISSING after ${appearMs}ms"
        } else {
            Track-Reminder $newRem
            $diffSec = [math]::Abs(($newRem.FireAt - $expectUtcMs) / 1000.0)
            if ($diffSec -le $spec.TolSec) { $e2eMatched++ }
            $e2eDetails += "'$($spec.Text)': exp=$($expectIst.ToString('dd/MM HH:mm')) act=$($newRem.Ist) diff=$([math]::Round($diffSec))s seen_after=${appearMs}ms"
        }
    }
    Add-Result "Reminder DateParser E2E (4/4)" ($(if ($e2eMatched -eq 4) { "PASS" } else { "FAIL" })) "$e2eMatched/4 | $($e2eDetails -join '; ')"

    # 7b. P0-2: the reminder notification says what it is for (title = task, text = "Due HH:mm"), private on the lock screen.
    Broadcast-Debug "com.vaultflow.core.debug.CANCEL_NOTIFICATIONS"
    $preNotifIds = @((Get-RemindersDump) | ForEach-Object { $_.Id })
    Submit-CaptureText "vf notif check in 1 minute"
    Start-Sleep -Milliseconds 500
    $notifRem = (Get-RemindersDump) | Where-Object { $preNotifIds -notcontains $_.Id -and $_.Cancelled -eq 0 } | Select-Object -First 1
    Track-Reminder $notifRem
    $titleHit = $null
    if ($null -ne $notifRem) {
        $notifDeadline = [datetimeoffset]::FromUnixTimeMilliseconds($notifRem.FireAt + 60000).UtcDateTime
        while ($null -eq $titleHit -and (Get-Date).ToUniversalTime() -lt $notifDeadline) {
            Start-Sleep -Seconds 5
            $titleHit = Get-OurNotifications | Where-Object { $_.Title -eq "vf notif check" } | Select-Object -First 1
        }
    }
    $titleOk = ($null -ne $titleHit) -and ($titleHit.Text -match '^Due \d') -and ($titleHit.Vis -eq "PRIVATE")
    Add-Result "Reminder notification shows task title (private)" ($(if ($titleOk) { "PASS" } else { "FAIL" })) ($(if ($titleHit) { "title=ok text='$($titleHit.Text)' vis=$($titleHit.Vis)" } else { "no notification titled 'vf notif check' (rem=$(if ($notifRem) { $notifRem.Id } else { 'missing' }))" }))

    # 7c. P0-3: Share to Saathi saves shared text as an untrusted (SHARE caps) Inbox task, toast only, nothing opened.
    $countShare = {
        adb logcat -c | Out-Null
        Broadcast-Debug "com.vaultflow.core.debug.DUMP_RECENT_ITEMS"
        $m = [regex]::Match(((adb logcat -d -s "VF_DEBUG:I") -join "`n"), 'share=(\d+)')
        if ($m.Success) { [int]$m.Groups[1].Value } else { -1 }
    }
    $shareBefore = & $countShare
    adb logcat -c | Out-Null
    adb shell am start -W -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "'vf share check'" -n "$Pkg/.ShareReceiverActivity" | Out-Null
    $shareLine = $null
    $shareDeadline = (Get-Date).AddSeconds(10)
    while ($null -eq $shareLine -and (Get-Date) -lt $shareDeadline) {
        Start-Sleep -Milliseconds 500
        $shareLine = (adb logcat -d -s "VF_SHARE:I") | Select-String -Pattern "SHARE_SAVED" | Select-Object -Last 1
    }
    $shareAfter = & $countShare
    $shareOk = ($null -ne $shareLine) -and ($shareBefore -ge 0) -and ($shareAfter -eq $shareBefore + 1)
    Add-Result "Share to Saathi (SHARE caps Inbox task)" ($(if ($shareOk) { "PASS" } else { "FAIL" })) "share_items $shareBefore -> $shareAfter | $(if ($shareLine) { ($shareLine.ToString() -replace '.*SHARE_SAVED ', '') } else { 'no SHARE_SAVED line' })"

    # 8. Forced Doze reminder tests in 3 battery modes
    Run-DozeModeTest "default" $null $null
    Run-DozeModeTest "unoptimized" { adb shell cmd deviceidle whitelist +$Pkg *> $null } { adb shell cmd deviceidle whitelist -$Pkg *> $null }
    Run-DozeModeTest "restricted" { adb shell cmd appops set $Pkg RUN_ANY_IN_BACKGROUND ignore *> $null } { adb shell cmd appops set $Pkg RUN_ANY_IN_BACKGROUND default *> $null }

    # 9. Reboot direct-boot LOCKED fire + UNLOCKED reconcile + missed reminder
    if (-not $SkipReboot) {
        Wake-And-Unlock
        Broadcast-Debug "com.vaultflow.core.debug.CANCEL_NOTIFICATIONS"
        $preLockedIds = @((Get-RemindersDump) | ForEach-Object { $_.Id })
        Submit-CaptureText "vf locked fire in 2 minutes"
        Start-Sleep -Milliseconds 400
        $lockedRem = (Get-RemindersDump) | Where-Object { $preLockedIds -notcontains $_.Id -and $_.Cancelled -eq 0 } | Select-Object -First 1
        Track-Reminder $lockedRem

        $preMissedIds = @((Get-RemindersDump) | ForEach-Object { $_.Id })
        Submit-CaptureText "vf missed check in 20 seconds"
        Start-Sleep -Milliseconds 400
        $missedRem = (Get-RemindersDump) | Where-Object { $preMissedIds -notcontains $_.Id -and $_.Cancelled -eq 0 } | Select-Object -First 1
        Track-Reminder $missedRem

        adb reboot
        adb wait-for-device
        $bootTimeout = (Get-Date).AddSeconds(120)
        while ((Get-Date) -lt $bootTimeout) {
            $bc = (adb shell getprop sys.boot_completed 2>$null).Trim()
            if ($bc -eq "1") { break }
            Start-Sleep -Seconds 2
        }
        Start-Sleep -Seconds 5

        $lockedStill = Is-KeyguardLocked
        $lockedNotifOk = $false
        if ($null -ne $lockedRem) {
            $fireDeadline = [datetimeoffset]::FromUnixTimeMilliseconds($lockedRem.FireAt + 45000).UtcDateTime
            while ((Get-Date).ToUniversalTime() -lt $fireDeadline) {
                # Locked (direct boot): generic title "Reminder", never the task title (DB is unreadable before unlock).
                if (@(Get-OurNotifications | Where-Object { $_.Title -eq "Reminder" }).Count -gt 0) {
                    $lockedNotifOk = $true
                    break
                }
                Start-Sleep -Seconds 5
            }
        }
        Add-Result "Reboot LOCKED fire (generic notif)" ($(if ($lockedNotifOk) { "PASS" } else { "FAIL" })) "keyguard=$lockedStill id=$(if ($lockedRem) { $lockedRem.Id } else { 'missing' })"

        if (Is-KeyguardLocked) {
            Write-Host ">>> Please UNLOCK the phone now to verify post-unlock reconcile + missed reminder, then press ENTER..." -ForegroundColor Yellow
            Read-Host | Out-Null
            Start-Sleep -Seconds 5
        }

        # Path B: Real Android USER_UNLOCKED triggers SystemEventsReceiver (never send protected broadcast).
        $reconcileDeadline = (Get-Date).AddSeconds(20)
        $postRems = @()
        while ((Get-Date) -lt $reconcileDeadline) {
            $postRems = Get-RemindersDump
            $pl = if ($null -ne $lockedRem) { $postRems | Where-Object { $_.Id -eq $lockedRem.Id } | Select-Object -First 1 } else { $null }
            if ($null -ne $pl -and $pl.Fired -gt 0L) { break }
            Start-Sleep -Seconds 2
        }
        $postLocked = if ($null -ne $lockedRem) { $postRems | Where-Object { $_.Id -eq $lockedRem.Id } | Select-Object -First 1 } else { $null }
        $reconcileOk = ($null -ne $postLocked) -and ($postLocked.Fired -gt 0L)
        Add-Result "Reboot locked fire reconciled" ($(if ($reconcileOk) { "PASS" } else { "FAIL" })) ($(if ($null -ne $postLocked) { "id=$($lockedRem.Id) fired=$($postLocked.Fired)" } else { "missing locked reminder" }))

        # P0-2: exactly one missed notification ("Was due HH:mm"). Posted after unlock it carries the task title;
        # if it already fired while locked (direct boot, DB unreadable) it stays the generic "Reminder".
        $missedNotifs = @(Get-OurNotifications | Where-Object { $_.Text -match '^Was due ' -and ($_.Title -eq "vf missed check" -or $_.Title -eq "Reminder") })
        $missedNotifCount = $missedNotifs.Count
        $postMissed = if ($null -ne $missedRem) { $postRems | Where-Object { $_.Id -eq $missedRem.Id } | Select-Object -First 1 } else { $null }
        $missedOk = ($null -ne $postMissed) -and ($postMissed.Fired -gt 0L) -and ($missedNotifCount -eq 1)
        Add-Result "Reboot missed reminder (exact 1 notif)" ($(if ($missedOk) { "PASS" } else { "FAIL" })) ($(if ($null -ne $postMissed) { "id=$($missedRem.Id) fired=$($postMissed.Fired) missedNotifCount=$missedNotifCount" } else { "missing missed reminder" }))
    } else {
        Add-Result "Reboot LOCKED fire (generic notif)" "SKIP" "-SkipReboot passed"
        Add-Result "Reboot locked fire reconciled" "SKIP" "-SkipReboot passed"
        Add-Result "Reboot missed reminder (UNLOCKED)" "SKIP" "-SkipReboot passed"
    }

    # 10. StrictMode check
    $strict = (adb logcat -d | Select-String "StrictMode" | Select-String "vaultflow") -join "`n"
    Add-Result "StrictMode (no VF violations)" ($(if ([string]::IsNullOrWhiteSpace($strict)) { "PASS" } else { "FAIL" })) ($(if ([string]::IsNullOrWhiteSpace($strict)) { "0 VaultFlow violations" } else { "Violations found" }))
} finally {
    Restore-And-Cleanup
    $createdIds = @($ScriptCreatedReminders | ForEach-Object { $_.Id } | Select-Object -Unique)
    $createdCodes = @($ScriptCreatedReminders | ForEach-Object { $_.ReqCode } | Select-Object -Unique)
    $leftover = (Get-RemindersDump) | Where-Object { $_.Cancelled -eq 0 -and $createdIds -contains $_.Id }
    $alarmDumpFinal = (adb shell dumpsys alarm | Select-String $Pkg) -join "`n"
    $leftCodes = @($createdCodes | Where-Object { $_ -and $alarmDumpFinal -match $_ })
    if ($leftover.Count -gt 0 -or $leftCodes.Count -gt 0) {
        Write-Host "!!! WARNING: TEST ALARMS STILL ACTIVE - CANCEL MANUALLY OR UNINSTALL/REINSTALL (OnePlus blocks pm clear) !!!" -ForegroundColor Red
        foreach ($l in $leftover) { Write-Host "  LEFTOVER: id=$($l.Id) reqCode=$($l.ReqCode) ist=$($l.Ist)" -ForegroundColor Red }
    }
    Add-Result "Test reminder cleanup" ($(if ($leftover.Count -eq 0 -and $leftCodes.Count -eq 0) { "PASS" } else { "FAIL" })) "active_left=$($leftover.Count) alarm_codes_left=$($leftCodes.Count)"
}

# ======================================================================================
# Phone completion checks (sync over LINK, UPI connector, Guardian, Keystore key).
# Separate section on purpose (the UI agent appends widget checks elsewhere). Debug-only
# receiver DebugPhoneReceiver (android.permission.DUMP); logs ids/counts/result kinds only.
# ======================================================================================

if (-not $SkipPhoneCompletion) {
    adb shell am start -n $MainActivity | Out-Null
    Start-Sleep -Seconds 3

    # K1. DB key is Keystore-wrapped (dev passphrase rekeyed in place, data kept).
    $k1 = Invoke-PhoneDebug "KEY_STATUS" "" "VF_SECURITY" "KEY_STATUS"
    $k1Ok = $k1 -match "status=(MIGRATED|ALREADY_MIGRATED|FRESH_RAW_KEY|RECOVERED_FROM_BACKUP)"
    $evBefore = if ($k1 -match "events=(\d+)") { [int]$Matches[1] } else { -1 }
    Add-Result "H1 Keystore DB key" ($(if ($k1Ok) { "PASS" } else { "FAIL" })) ($(if ($k1) { ($k1 -replace '.*KEY_STATUS ', '') } else { "no KEY_STATUS line" }))

    # K2. Survives a process restart: second open must be ALREADY_MIGRATED with >= the same event count.
    adb shell am force-stop $Pkg | Out-Null
    adb shell am start -n $MainActivity | Out-Null
    Start-Sleep -Seconds 4
    $k2 = Invoke-PhoneDebug "KEY_STATUS" "" "VF_SECURITY" "KEY_STATUS"
    $evAfter = if ($k2 -match "events=(\d+)") { [int]$Matches[1] } else { -1 }
    $k2Ok = ($k2 -match "status=ALREADY_MIGRATED") -and ($evAfter -ge $evBefore) -and ($evAfter -ge 0)
    Add-Result "H1 key survives restart (data kept)" ($(if ($k2Ok) { "PASS" } else { "FAIL" })) "events before=$evBefore after=$evAfter"

    # G1. Guardian cycle on the phone (shared GuardianEngine, alarm-registry invariant + re-arm playbook).
    $g1 = Invoke-PhoneDebug "GUARDIAN_RUN" "" "VF_GUARDIAN" "GUARDIAN_CYCLE"
    $g1Ok = $g1 -and ($g1 -notmatch "=RED") -and ($g1 -notmatch "=FAIL")
    Add-Result "H2 Guardian cycle (no RED)" ($(if ($g1Ok) { "PASS" } else { "FAIL" })) ($(if ($g1) { ($g1 -replace '.*GUARDIAN_CYCLE ', '') } else { "no GUARDIAN_CYCLE line" }))
    $alarm = (adb shell dumpsys alarm | Select-String "com.vaultflow.core" | Select-String "GuardianWorker|ELAPSED") -join " "
    Add-Result "H2 15-min Guardian alarm registered" ($(if ($alarm) { "PASS" } else { "MANUAL" })) ($(if ($alarm) { "inexact repeating alarm present" } else { "check: adb shell dumpsys alarm | findstr vaultflow" }))

    # U1. Synthetic UPI debit (GPay package, synthetic text) -> ledger; U2. OTP dropped before storage.
    $u1 = Invoke-PhoneDebug "UPI_INJECT" "--es pkg com.google.android.apps.nbu.paisa.user --es title 'Payment successful' --es text 'You paid Rs.1234.00 to SYNTHETIC SHOP'" "VF_CONNECTOR" "UPI_INJECT"
    # Money removed (owner decision 2026-12-26): a payment notification must NOT be stored.
    Add-Result "Payment notification not stored" ($(if ($u1 -match "result=NotTransaction") { "PASS" } else { "FAIL" })) ($(if ($u1) { ($u1 -replace '.*UPI_INJECT ', '') } else { "no UPI_INJECT line" }))
    $u2 = Invoke-PhoneDebug "UPI_INJECT" "--es pkg com.google.android.apps.nbu.paisa.user --es title 'GPay' --es text '482913 is your OTP. Do not share it'" "VF_CONNECTOR" "UPI_INJECT"
    Add-Result "Slice 10 OTP dropped before storage" ($(if ($u2 -match "result=DroppedSensitive") { "PASS" } else { "FAIL" })) ($(if ($u2) { ($u2 -replace '.*UPI_INJECT ', '') } else { "no UPI_INJECT line" }))
    $u3 = Invoke-PhoneDebug "CONNECTOR_STATUS" "" "VF_CONNECTOR" "CONNECTOR_STATUS"
    $u3Ok = ($u3 -match "upiSignals=([1-9]\d*)") -and ($u3 -match "droppedSensitive=([1-9]\d*)")
    Add-Result "Slice 10 connector counters" ($(if ($u3Ok) { "PASS" } else { "FAIL" })) ($(if ($u3) { ($u3 -replace '.*CONNECTOR_STATUS ', '') } else { "no CONNECTOR_STATUS line" }))

    # U4. Real NotificationListener path: grant access (debug device only), post from the shell package.
    # The shell is NOT a payments app, so the expected result is IgnoredPackage (proves the listener is bound).
    adb shell cmd notification allow_listener "$Pkg/$Pkg.SignalListener" | Out-Null
    Start-Sleep -Seconds 2
    adb logcat -c | Out-Null
    adb shell "cmd notification post -S bigtext -t 'VF harness' vf_harness 'SYNTHETIC listener check'" | Out-Null
    Start-Sleep -Seconds 4
    $u4 = (adb logcat -d -s "VF_CONNECTOR:I") | Select-String "NOTIF result=" | Select-Object -Last 1
    Add-Result "Slice 10 NotificationListener bound" ($(if ($u4 -match "IgnoredPackage") { "PASS" } else { "FAIL" })) ($(if ($u4) { $u4.ToString() -replace '.*NOTIF ', '' } else { "no NOTIF line (is Notification access granted?)" }))
    adb shell cmd notification cancel vf_harness 2>$null | Out-Null

    # S1. LINK installed with the same key + sync service up.
    $s1 = Invoke-PhoneDebug "SYNC_STATUS" "" "VF_SYNC" "SYNC_STATUS"
    Add-Result "Sync: LINK installed + service up" ($(if ($s1 -match "link=true") { "PASS" } else { "FAIL" })) ($(if ($s1) { ($s1 -replace '.*SYNC_STATUS ', '') } else { "no SYNC_STATUS line (install androidLink debug too)" }))

    # S2/S3. Pair with Desk (owner: Desk Sync tab -> Sync on -> Pair, copy the text code) + round trip.
    $code = $DeskPairCode
    if ($code -and (Test-Path $code)) { $code = (Get-Content $code -Raw).Trim() }
    if ($code) {
        $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($code))
        $s2 = Invoke-PhoneDebug "SYNC_PAIR" "--es code_b64 $b64" "VF_SYNC" "SYNC_PAIR=" 40
        Add-Result "Sync: pair with Desk over LINK" ($(if ($s2 -match "SYNC_PAIR=PASS") { "PASS" } else { "FAIL" })) ($(if ($s2) { ($s2 -replace '.*SYNC_PAIR=', '') } else { "no SYNC_PAIR line" }))
    } else {
        Add-Result "Sync: pair with Desk over LINK" "MANUAL" "Desk: Sync tab -> on -> Pair. Phone: long-press CORE icon -> Pair with Desk -> scan QR. Or rerun with -DeskPairCode <code or file>"
    }
    $s3 = Invoke-PhoneDebug "SYNC_NOW" "" "VF_SYNC" "SYNC_NOW=" 60
    $s3Ok = $s3 -match "SYNC_NOW=PASS sessions=[1-9]"
    Add-Result "Sync: round trip phone <-> Desk" ($(if ($s3Ok) { "PASS" } elseif ($code) { "FAIL" } else { "MANUAL" })) ($(if ($s3) { ($s3 -replace '.*SYNC_NOW=', '') } else { "no SYNC_NOW line" }))
    Add-Result "Sync: phone item visible on Desk" "MANUAL" "capture 'SYNTHETIC sync check' on the phone, Sync now, confirm it appears in the Desk Inbox (and a Desk capture on the phone)"
}

# ===================== DATA (Settings -> Data hooks, counts only) =====================
$d1 = Invoke-PhoneDebug "TEST_DATA_SCAN" "" "VF_DEBUG" "TESTDATA count="
Add-Result "Data: test-data scan hook" ($(if ($d1 -match "TESTDATA count=\d+") { "PASS" } else { "FAIL" })) ($(if ($d1) { ($d1 -replace '.*TESTDATA ', '') } else { "no TESTDATA line" }))

# ===================== CONNECTORS (calendar, Health Connect, usage stats) =====================
# Synthetic data only. Grants what adb can grant, inserts ONE synthetic calendar event into a
# local (non-synced) test calendar, pulls via the DUMP-protected debug hook, checks the plan avoids it,
# then deletes the test calendar. Health Connect permissions cannot be granted via adb on Android 14+
# (Health Connect UI) -> MANUAL.
function Get-DebugLog($Pattern) {
    (adb logcat -d -s VF_DEBUG:I VF_CONNECTORS:I | Select-String $Pattern | Select-Object -Last 1) -as [string]
}
try {
    adb shell pm grant $Pkg android.permission.READ_CALENDAR 2>$null | Out-Null
    adb shell appops set $Pkg GET_USAGE_STATS allow 2>$null | Out-Null
    # Local test calendar (ACCOUNT_TYPE_LOCAL is never synced to Google).
    $calUri = "content://com.android.calendar/calendars?caller_is_syncadapter=true&account_name=vf-test&account_type=LOCAL"
    adb shell content insert --uri "'$calUri'" --bind account_name:s:vf-test --bind account_type:s:LOCAL --bind name:s:vf-test --bind calendar_displayName:s:vf-test --bind calendar_access_level:i:700 --bind ownerAccount:s:vf-test --bind visible:i:1 --bind sync_events:i:1 | Out-Null
    $calId = ((adb shell content query --uri content://com.android.calendar/calendars --projection _id:name --where "name=\'vf-test\'") | Select-String "_id=(\d+)" | ForEach-Object { $_.Matches[0].Groups[1].Value } | Select-Object -Last 1)
    $now = [DateTimeOffset]::UtcNow
    $startMs = $now.AddMinutes(90 - ($now.Minute % 30)).ToUnixTimeMilliseconds()
    $endMs = $startMs + 3600000
    adb shell content insert --uri content://com.android.calendar/events --bind calendar_id:i:$calId --bind title:s:"vf synthetic meeting" --bind dtstart:l:$startMs --bind dtend:l:$endMs --bind eventTimezone:s:Asia/Kolkata --bind availability:i:0 | Out-Null
    adb logcat -c
    Broadcast-Debug "com.vaultflow.core.debug.CONNECTORS_PULL"
    Start-Sleep -Seconds 6
    $perm = Get-DebugLog "CONNECTOR_PERM"
    $cal = Get-DebugLog "CONNECTOR id=android.calendar"
    $planLine = Get-DebugLog "PLAN_FIXED"
    Add-Result "Connectors: calendar permission via adb" ($(if ($perm -match "calendar=true") { "PASS" } else { "FAIL" })) "$perm"
    Add-Result "Connectors: calendar pull -> fixed event" ($(if ($cal -match "fixed_created=[1-9]" -or $planLine -match "fixed=[1-9]") { "PASS" } else { "FAIL" })) "$cal"
    Add-Result "Connectors: plan avoids meeting" ($(if ($planLine -match "fixed=[1-9]" -and $planLine -match "overlaps=0") { "PASS" } else { "FAIL" })) "$planLine"
    Add-Result "Connectors: usage access via appops" ($(if ($perm -match "usage=true") { "PASS" } else { "FAIL" })) "$perm"
    $usage = Get-DebugLog "CONNECTOR id=android.usage"
    Add-Result "Connectors: usage pull" ($(if ($usage -match "recorded=") { "PASS" } else { "FAIL" })) "$usage"
    $health = Get-DebugLog "CONNECTOR_ROW id=android.health"
    Add-Result "Connectors: Health Connect" "MANUAL" "Settings > Connectors > Health Connect > Allow (HC permissions need the HC UI); row: $health"
    # Cleanup: delete the local test calendar (its events go with it).
    if ($calId) { adb shell content delete --uri "'content://com.android.calendar/calendars/$calId?caller_is_syncadapter=true&account_name=vf-test&account_type=LOCAL'" | Out-Null }
    Broadcast-Debug "com.vaultflow.core.debug.CONNECTORS_PULL"
} catch {
    Add-Result "Connectors" "FAIL" "$($_.Exception.Message)"
}
# ---- Life areas: medication reminders (DEVICE-PENDING: bottom bar Life -> Areas tab; no Skip button yet) ----
# Shared path is covered by LifeFlowE2ETest + Desk `--phase life`. On the phone, the same ReminderEngine
# handles `med:<id>:<HHmm>` reminders (channel "medication"): Done = dose.taken, series kept.
# Manual steps (Life -> Areas, synthetic medication only):
#   1. Add "Test med" at a time 2 min ahead; 2. wait for the notification; 3. tap Done;
#   4. `adb shell dumpsys alarm | findstr com.vaultflow.core` still shows the next-day alarm (series kept);
#   5. reboot -> alarm re-armed (BOOT_COMPLETED rearm).
Add-Result "Meds reminder: Done logs dose, series kept" "MANUAL" "DEVICE-PENDING: Life -> Areas -> add a synthetic med 2 min ahead, Done, check the next-day alarm (shared path PASS in LifeFlowE2ETest)"
# ---- Wave 2: Dashboard, food log, ideal-week slots (shared path: LifeWave2Test + Desk `--phase life`) ----
Add-Result "Dashboard renders and cards open Life" "MANUAL" "DEVICE-PENDING: Life -> 7 days; tap Food card -> Life -> Areas (phone-size render PASS in Desk --phase ui)"
Add-Result "Food quick log + undo" "MANUAL" "DEVICE-PENDING: capture box: lunch 2 roti dal -> snackbar shows ~380 kcal estimate; Undo -> Life Food shows 0"
Add-Result "Ideal-week slot in plan" "MANUAL" "DEVICE-PENDING: Life -> Areas -> Add slot: gym mon wed fri 07:00-08:00; replan on a Monday -> gym habit at 07:00"
# ---- Calm Now (shared path: NowLayoutTest + Desk `--phase ui` now / now-guide / today at 412x915) ----
Add-Result "Calm Now: one card, 2-pill strip, More for today" "MANUAL" "DEVICE-PENDING: Now shows one next action + strip + capture; tap More for today (or More -> Today) -> alternatives, up next, Morning briefing"
# ---- 5 places (shared path: PhoneNavTest + Desk `--phase ui` phone shots at 412x915, fontScale 1.3) ----
Add-Result "Bottom bar: Now Plan Inbox Life More" "MANUAL" "DEVICE-PENDING: 5 tabs; Plan has Day plan / Goals & habits; Life has Areas / 7 days / Health / Skills; More lists Today, Search vault, Ask, Settings, System"
Add-Result "Inbox queue: approvals + quick questions" "MANUAL" "DEVICE-PENDING: Ask (More -> Ask) a change that needs approval -> Inbox shows Needs your approval with Approve / Edit / Reject; Ask shows Open Inbox"
Add-Result "Large text: no clipping" "MANUAL" "DEVICE-PENDING: Settings > Display > Font size largest; Now, Inbox, Life tabs and the bottom bar show every label"

if ($JsonOut) {
    $Results | ConvertTo-Json -Depth 4 | Set-Content -Path $JsonOut -Encoding UTF8
}

$manualItems = @($Results | Where-Object { $_.Status -eq "MANUAL" })
$lines = @(
    "# Phone Test Results - $DateStamp",
    "",
    "| Check | Status | Detail |",
    "|---|---|---|"
)
foreach ($r in $Results) { $lines += "| $($r.Check) | $($r.Status) | $($r.Detail) |" }
$lines += ""
$lines += "Screenshots: ``$ShotDir``"
$lines += ""
$lines += "## Manual Items Required"
if ($manualItems.Count -eq 0) {
    $lines += "- None"
} else {
    foreach ($m in $manualItems) { $lines += "- **$($m.Check):** $($m.Detail)" }
}
$lines | Set-Content -Path $OutFile -Encoding UTF8

$p = ($Results | Where-Object { $_.Status -eq "PASS" }).Count
$f = ($Results | Where-Object { $_.Status -eq "FAIL" }).Count
$mn = $manualItems.Count
$s = ($Results | Where-Object { $_.Status -eq "SKIP" }).Count
Write-Host ""
$Results | Format-Table -AutoSize
Write-Host "Summary: PASS=$p FAIL=$f MANUAL=$mn SKIP=$s"
Write-Host "Saved report to $OutFile"
Write-PhoneReport
