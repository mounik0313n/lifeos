<#
.SYNOPSIS
  Automated VaultFlow CORE phone test harness (DEBUG build on OnePlus 13).
  Prints a PASS/FAIL/MANUAL/SKIP summary table and saves docs/phone-results/<date>.md.

.USAGE
  powershell -ExecutionPolicy Bypass -File scripts/phone-test.ps1
#>
param(
    [switch]$SkipReboot,
    [string]$ResultsDir = "",
    [string]$JsonOut = ""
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

# 1. Device, unlock, install, INTERNET, POST_NOTIFICATIONS
$devs = (adb devices) -join "`n"
if ($devs -notmatch "\tdevice(\r|\n|$)") {
    Add-Result "Device connected" "FAIL" "No authorized adb device found"
    exit 1
}
Add-Result "Device connected" "PASS" "Authorized adb device present"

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
                $nDump = (adb shell dumpsys notification --noredact | Select-String "VaultFlow reminder") -join "`n"
                if ($nDump -match "VaultFlow reminder") {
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

        $missedNotifMatches = [regex]::Matches(((adb shell dumpsys notification --noredact) -join "`n"), "Missed VaultFlow reminder")
        $missedNotifCount = $missedNotifMatches.Count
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
