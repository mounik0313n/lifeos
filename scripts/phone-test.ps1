<#
.SYNOPSIS
  Automated VaultFlow CORE phone test harness (DEBUG build on OnePlus 13).
  Prints a PASS/FAIL summary table and saves docs/phone-results/<date>.md.

.USAGE
  powershell -ExecutionPolicy Bypass -File scripts/phone-test.ps1
#>
param(
    [switch]$SkipReboot
)

$ErrorActionPreference = "Stop"
$Pkg = "com.vaultflow.core"
$MainActivity = "$Pkg/.MainActivity"
$Results = New-Object System.Collections.Generic.List[object]
$DateStamp = (Get-Date).ToString("yyyy-MM-dd")
$OutDir = "docs/phone-results"
$OutFile = "$OutDir/$DateStamp.md"

function Add-Result($Name, $Status, $Detail) {
    $Results.Add([PSCustomObject]@{ Check = $Name; Status = $Status; Detail = $Detail })
    $color = if ($Status -eq "PASS") { "Green" } elseif ($Status -eq "SKIP") { "Yellow" } else { "Red" }
    Write-Host ("[{0}] {1} — {2}" -f $Status, $Name, $Detail) -ForegroundColor $color
}

function Get-UiDump {
    adb shell uiautomator dump /sdcard/vf_ui.xml *> $null
    $xml = (adb shell cat /sdcard/vf_ui.xml 2>$null) -join "`n"
    return $xml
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
    Start-Sleep -Milliseconds 500
}

function Wake-And-Unlock {
    adb shell input keyevent KEYCODE_WAKEUP | Out-Null
    adb shell wm dismiss-keyguard | Out-Null
    Start-Sleep -Milliseconds 500
    $policy = (adb shell dumpsys window policy 2>$null) -join "`n"
    if ($policy -match "mDreamingLockscreen=true|isKeyguardLocked=true|showing=true") {
        throw "Phone appears locked behind PIN/password keyguard. Please unlock the phone and re-run."
    }
}

# 1. Device, unlock, install, INTERNET check
$devs = (adb devices) -join "`n"
if ($devs -notmatch "\tdevice(\r|\n|$)") {
    Add-Result "Device connected" "FAIL" "No authorized adb device found"
    exit 1
}
Add-Result "Device connected" "PASS" "Authorized adb device present"

try {
    Wake-And-Unlock
    Add-Result "Unlocked & awake" "PASS" "Screen awake, keyguard dismissed"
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

# Increase logcat buffer to 16M
adb logcat -G 16M | Out-Null
adb logcat -c | Out-Null

# 2. Spoof tests (cold + warm)
adb shell am force-stop $Pkg | Out-Null
adb shell am start -n $MainActivity -a android.intent.action.SEND --es android.intent.extra.TEXT "spoofed cold" | Out-Null
Start-Sleep -Milliseconds 1200
$spoofColdXml = Get-UiDump
if ($spoofColdXml -match "spoofed cold") {
    Add-Result "Spoof test (cold)" "FAIL" "Spoofed text appeared in UI"
} else {
    Add-Result "Spoof test (cold)" "PASS" "Ignored ACTION_SEND text extra"
}

adb shell am start -n $MainActivity -a android.intent.action.SEND --es android.intent.extra.TEXT "spoofed warm" | Out-Null
Start-Sleep -Milliseconds 800
$spoofWarmXml = Get-UiDump
if ($spoofWarmXml -match "spoofed warm") {
    Add-Result "Spoof test (warm)" "FAIL" "Spoofed text appeared in UI"
} else {
    Add-Result "Spoof test (warm)" "PASS" "Ignored ACTION_SEND text extra"
}

# 3. Cold/Warm start timings (3 each via am start -W)
$coldMs = @()
for ($i = 1; $i -le 3; $i++) {
    adb shell am force-stop $Pkg | Out-Null
    $out = (adb shell am start -W -n $MainActivity --ez com.vaultflow.core.EXTRA_OPEN_CAPTURE true --es com.vaultflow.core.EXTRA_SOURCE launcher) -join "`n"
    $m = [regex]::Match($out, "TotalTime:\s*(\d+)")
    if ($m.Success) { $coldMs += [double]$m.Groups[1].Value }
}
$warmMs = @()
for ($i = 1; $i -le 3; $i++) {
    adb shell input keyevent KEYCODE_HOME | Out-Null
    Start-Sleep -Milliseconds 400
    $out = (adb shell am start -W -n $MainActivity --ez com.vaultflow.core.EXTRA_OPEN_CAPTURE true --es com.vaultflow.core.EXTRA_SOURCE launcher) -join "`n"
    $m = [regex]::Match($out, "TotalTime:\s*(\d+)")
    if ($m.Success) { $warmMs += [double]$m.Groups[1].Value }
}
$coldMed = Percentile $coldMs 50
$warmMed = Percentile $warmMs 50
Add-Result "Cold start (am start -W, 3x)" ($(if ($coldMed -lt 1000) { "PASS" } else { "FAIL" })) "median=${coldMed}ms [$($coldMs -join ',')]"
Add-Result "Warm start (am start -W, 3x)" ($(if ($warmMed -lt 300) { "PASS" } else { "FAIL" })) "median=${warmMed}ms [$($warmMs -join ',')]"

# 4. 20 captures + reliable ring-buffer latency
Broadcast-Debug "com.vaultflow.core.debug.CLEAR_LATENCY"
adb logcat -c | Out-Null
$capturedOk = 0
for ($i = 1; $i -le 20; $i++) {
    $phrase = "vf lat $i today"
    try {
        Submit-CaptureText $phrase
        $capturedOk++
    } catch {
        Write-Host "Capture $i failed: $($_.Exception.Message)" -ForegroundColor Red
    }
}
Start-Sleep -Milliseconds 500
Broadcast-Debug "com.vaultflow.core.debug.DUMP_LATENCY"
Broadcast-Debug "com.vaultflow.core.debug.DUMP_RECENT_ITEMS"
$dbgLog = (adb logcat -d -s VF_DEBUG:I VF_CAPTURE_LAT:I) -join "`n"

$latSamples = @()
foreach ($m in [regex]::Matches($dbgLog, "VF_DEBUG.*LAT kind=SUBMIT_TO_ROW.*?ms=([\d\.]+)")) {
    $latSamples += [double]$m.Groups[1].Value
}
$med = Percentile $latSamples 50
$p95 = Percentile $latSamples 95
Add-Result "20 captures saved" ($(if ($capturedOk -eq 20) { "PASS" } else { "FAIL" })) "$capturedOk/20 submitted"
Add-Result "SUBMIT_TO_ROW latency" ($(if ($latSamples.Count -ge 20 -and $med -lt 300 -and $p95 -lt 300) { "PASS" } else { "FAIL" })) "samples=$($latSamples.Count) median=${med}ms p95=${p95}ms"

# 5. Reminder DateParser end-to-end correctness
$nowIst = (Get-Date).ToUniversalTime().AddHours(5.5)
$phrases = @(
    @{ Text = "vf test in 2 minutes"; Expect = $nowIst.AddMinutes(2); TolMin = 2 },
    @{ Text = "vf test kal 5 baje"; Expect = $nowIst.Date.AddDays(1).AddHours(17); TolMin = 1 },
    @{ Text = "vf test 6pm"; Expect = (if ($nowIst.Hour -ge 18) { $nowIst.Date.AddDays(1).AddHours(18) } else { $nowIst.Date.AddHours(18) }); TolMin = 1 },
    @{ Text = "vf test subah 8 baje"; Expect = (if ($nowIst.Hour -ge 8) { $nowIst.Date.AddDays(1).AddHours(8) } else { $nowIst.Date.AddHours(8) }); TolMin = 1 }
)
adb logcat -c | Out-Null
foreach ($p in $phrases) { Submit-CaptureText $p.Text }
Start-Sleep -Milliseconds 600
Broadcast-Debug "com.vaultflow.core.debug.DUMP_REMINDERS"
$remLog = (adb logcat -d -s VF_DEBUG:I) -join "`n"
$alarmDump = (adb shell dumpsys alarm | Select-String $Pkg) -join "`n"
$remMatches = [regex]::Matches($remLog, 'REMINDER id=([^\s]+) fireAt=(\d+) ist="([^"]+)"')
$remFound = 0
foreach ($p in $phrases) {
    $expStr = $p.Expect.ToString("dd/MM HH:mm")
    $hit = $remMatches | Where-Object { $_.Groups[3].Value -like "$expStr*" }
    if ($hit) { $remFound++ }
}
Add-Result "Reminder DateParser E2E" ($(if ($remFound -ge 3) { "PASS" } else { "FAIL" })) "matched=$remFound/$($phrases.Count) reminders=$($remMatches.Count) alarms=$(($alarmDump -split "`n").Count)"

# 6. Forced Doze fire (ALWAYS restore in finally)
try {
    adb logcat -c | Out-Null
    Submit-CaptureText "vf doze check in 2 minutes"
    adb shell dumpsys battery unplug | Out-Null
    adb shell dumpsys deviceidle force-idle | Out-Null
    Start-Sleep -Seconds 135
    $dozeNotif = (adb shell dumpsys notification --noredact | Select-String "VaultFlow reminder") -join "`n"
    Add-Result "Forced Doze fire" ($(if ($dozeNotif -match "VaultFlow") { "PASS" } else { "FAIL" })) ($(if ($dozeNotif -match "VaultFlow") { "Notification fired in Doze" } else { "No notification seen" }))
} finally {
    adb shell dumpsys deviceidle unforce | Out-Null
    adb shell dumpsys battery reset | Out-Null
}

# 7. Reboot survival + missed reminder check
if (-not $SkipReboot) {
    Submit-CaptureText "vf missed check in 1 minute"
    Start-Sleep -Seconds 5
    adb reboot
    adb wait-for-device
    $bootTimeout = (Get-Date).AddSeconds(120)
    while ((Get-Date) -lt $bootTimeout) {
        $bc = (adb shell getprop sys.boot_completed 2>$null).Trim()
        if ($bc -eq "1") { break }
        Start-Sleep -Seconds 2
    }
    Start-Sleep -Seconds 65
    Broadcast-Debug "com.vaultflow.core.debug.DUMP_REMINDERS"
    $postBootLog = (adb logcat -d -s VF_DEBUG:I) -join "`n"
    $firedOk = $postBootLog -match "fired=[1-9]"
    Add-Result "Reboot & missed reminder" ($(if ($firedOk) { "PASS" } else { "FAIL" })) ($(if ($firedOk) { "ReminderFired recorded after boot" } else { "No fired timestamp after boot" }))
} else {
    Add-Result "Reboot & missed reminder" "SKIP" "-SkipReboot passed"
}

# 8. StrictMode check
$strict = (adb logcat -d | Select-String "StrictMode" | Select-String "vaultflow") -join "`n"
Add-Result "StrictMode (no VF violations)" ($(if ([string]::IsNullOrWhiteSpace($strict)) { "PASS" } else { "FAIL" })) ($(if ([string]::IsNullOrWhiteSpace($strict)) { "0 VaultFlow violations" } else { "Violations found" }))

# Save report + print summary
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$lines = @(
    "# Phone Test Results — $DateStamp",
    "",
    "| Check | Status | Detail |",
    "|---|---|---|"
)
foreach ($r in $Results) {
    $lines += "| $($r.Check) | $($r.Status) | $($r.Detail) |"
}
$lines += ""
$lines += "## Manual-Only Checks"
$lines += "- Add **VaultFlow Capture** widget to home screen, tap twice, verify `VF_CAPTURE_LAT` `TAP_TO_INPUT` shows distinct timestamps."
$lines += "- Add **Capture** QS tile to Quick Settings and tap it."
$lines += "- Toggle OnePlus battery optimization ON vs OFF and verify reminder firing."
$lines | Set-Content -Path $OutFile -Encoding UTF8

Write-Host ""
$Results | Format-Table -AutoSize
Write-Host "Saved report to $OutFile"
