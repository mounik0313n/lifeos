<#
.SYNOPSIS
  Emulator <-> Desk sync leg (P0-5): pairs the Android emulator's CORE (through LINK) with a headless Desk
  on THIS laptop by the 6-digit path, then checks one capture each way.

.HOW
  The Desk side is the existing `--selftest --phase sync-peer` process (temp profile, real SQLCipher DB,
  real Noise listener in loopback mode = 127.0.0.1, auto-Match in 6-digit pairing; selftest only). The
  emulator reaches the host loopback at 10.0.2.2, so no LAN bind and no firewall rule are needed.
  Never touches %APPDATA%\VaultFlow. Prints ids / counts / PASS-FAIL only: never digits, PSKs, nonces or codes.

.USAGE
  # desk runtime classpath (one line, File.pathSeparator) from: gradlew :desk:vfPrintRuntimeCp (init script)
  powershell -NoProfile -File scripts/qa/emulator-desk-sync.ps1 -Serial emulator-5554 -DeskClasspathFile <file>
#>
param(
    [string]$Serial = "emulator-5554",
    [Parameter(Mandatory = $true)][string]$DeskClasspathFile,
    [string]$Java = "",
    [string]$HostAlias = "10.0.2.2"
)
$ErrorActionPreference = "Stop"
$env:ANDROID_SERIAL = $Serial
$Pkg = "com.vaultflow.core"
$Rows = New-Object System.Collections.Generic.List[object]
function Row($Leg, $Status, $Detail) {
    $Rows.Add([pscustomobject]@{ Leg = $Leg; Status = $Status; Detail = $Detail })
    Write-Host ("[{0}] {1} - {2}" -f $Status, $Leg, $Detail)
}

function Wait-Log($Tag, $Pattern, $TimeoutSec) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $hit = (adb logcat -d -s "${Tag}:I") | Select-String -Pattern $Pattern | Select-Object -Last 1
        if ($hit) { return $hit.ToString() }
        Start-Sleep -Milliseconds 700
    }
    return $null
}

function Phone-Broadcast($Action, $Extra = "") {
    adb shell "am broadcast -a com.vaultflow.core.debug.$Action -p $Pkg $Extra" | Out-Null
}

function Phone-HasTitle($Title) {
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($Title))
    adb logcat -c | Out-Null
    Phone-Broadcast "DUMP_RECENT_ITEMS" "--es title_b64 $b64"
    $l = Wait-Log "VF_DEBUG" "ITEM_MATCH" 10
    return $l -match "found=true"
}

# ---- Desk peer (headless, temp profile, loopback listener) ----
if (-not $Java) {
    $Java = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
}
$cp = (Get-Content $DeskClasspathFile -Raw).Trim()
$deskProfile = Join-Path ([IO.Path]::GetTempPath()) ("vf-emu-desk-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $deskProfile | Out-Null
$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = $Java
$psi.Arguments = "-cp `"$cp`" com.vaultflow.desk.MainKt --selftest --phase sync-peer --profile `"$deskProfile`""
$psi.UseShellExecute = $false
$psi.RedirectStandardInput = $true
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
$psi.CreateNoWindow = $true
$desk = [System.Diagnostics.Process]::Start($psi)
$errTask = $desk.StandardError.ReadToEndAsync()
$pendingRead = $null
function Desk-Expect($Prefix, $TimeoutSec) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if ($null -eq $script:pendingRead) { $script:pendingRead = $desk.StandardOutput.ReadLineAsync() }
        $left = [int]([math]::Max(1, ($deadline - (Get-Date)).TotalMilliseconds))
        if (-not $script:pendingRead.Wait($left)) { break }
        $line = $script:pendingRead.Result
        $script:pendingRead = $null
        if ($null -eq $line) { return $null }
        if ($line.StartsWith("PEER_FAIL")) { return "FAIL " + $line.Substring(9).Trim() }
        if ($line.StartsWith($Prefix)) { return $line.Substring($Prefix.Length).Trim() }
    }
    return $null
}
function Desk-Send($Cmd) { $desk.StandardInput.WriteLine($Cmd); $desk.StandardInput.Flush() }

$sw = [Diagnostics.Stopwatch]::StartNew()
try {
    $ready = Desk-Expect "PEER_READY" 120
    if (-not $ready) { Row "Desk peer started (temp profile, 127.0.0.1)" "FAIL" "no PEER_READY"; throw "desk peer did not start" }
    $deskNode = ($ready -split " ")[0]
    Row "Desk peer started (temp profile, 127.0.0.1)" "PASS" "node=$($deskNode.Substring(0,4))... listening=$(($ready -split ' ')[1] -replace '^.*:', '127.0.0.1:')"

    # Start clean on the phone: no old pins to this test Desk (UNPAIR_ALL only drops sync pins).
    adb logcat -c | Out-Null
    Phone-Broadcast "SYNC_STATUS"
    $st = Wait-Log "VF_SYNC" "SYNC_STATUS" 15
    Row "Phone LINK + sync service" ($(if ($st -match "link=true") { "PASS" } else { "FAIL" })) ($(if ($st) { $st -replace '.*SYNC_STATUS ', '' } else { "no SYNC_STATUS line" }))

    Desk-Send "SAS_OPEN"
    $open = Desk-Expect "PEER_SAS_OPEN" 15
    if (-not $open) { Row "Desk pairing window" "FAIL" "no PEER_SAS_OPEN"; throw "no window" }
    $port = ($open -split ":")[-1]
    Row "Desk pairing window" "PASS" "listener port=$port (loopback)"
    # The loopback Desk advertises lanHint 127.0.0.1:<port>, and SasPairing.routesFor() accepts 127.x as a
    # dialable LAN hint, so after pairing the phone dials ITS OWN loopback. adb reverse forwards the
    # emulator's 127.0.0.1:<port> to the host listener (emulator-only workaround; bug filed in the QA doc).
    adb reverse "tcp:$port" "tcp:$port" | Out-Null

    # 6-digit pairing from the phone to 10.0.2.2:<port> (emulator alias of the host loopback).
    adb logcat -c | Out-Null
    $t0 = $sw.ElapsedMilliseconds
    Phone-Broadcast "SYNC_PAIR_SAS" "--es addr ${HostAlias}:$port"
    $shown = Wait-Log "VF_SYNC" "SAS_SHOWN|SYNC_PAIR_SAS=FAIL" 40
    if ($shown -notmatch "SAS_SHOWN") {
        Row "6-digit pairing (phone -> 10.0.2.2)" "FAIL" ($(if ($shown) { $shown -replace '.*(SYNC_PAIR_SAS=)', '$1' } else { "no SAS_SHOWN line" }))
        throw "pairing"
    }
    $len = if ($shown -match "digits_len=(\d+)") { $Matches[1] } else { "?" }
    Phone-Broadcast "SYNC_PAIR_CONFIRM"
    $pr = Wait-Log "VF_SYNC" "SYNC_PAIR_SAS=(PASS|FAIL)" 40
    $pairMs = $sw.ElapsedMilliseconds - $t0
    Row "6-digit pairing (phone -> 10.0.2.2)" ($(if ($pr -match "SYNC_PAIR_SAS=PASS") { "PASS" } else { "FAIL" })) "digits_len=$len pair_ms=$pairMs $(if ($pr -match 'FAIL') { $pr -replace '.*(reason=\S+).*', '$1' })"
    if ($pr -notmatch "PASS") { throw "pairing" }
    Desk-Send "PEERS"
    $peers = Desk-Expect "PEER_PEERS" 10
    Row "Desk pinned the phone" ($(if ($peers -eq "1") { "PASS" } else { "FAIL" })) "peers=$peers"

    # Desk -> phone: one Desk capture (fixed synthetic title from the selftest peer).
    Desk-Send "SEED 1"
    $seeded = Desk-Expect "PEER_SEEDED" 20
    $deskTitle = "vf sync selftest history b 0"
    $t0 = $sw.ElapsedMilliseconds
    $gotOnPhone = $false
    for ($i = 0; $i -lt 4 -and -not $gotOnPhone; $i++) {
        adb logcat -c | Out-Null
        Phone-Broadcast "SYNC_NOW"
        $sn = Wait-Log "VF_SYNC" "SYNC_NOW=" 60
        $gotOnPhone = Phone-HasTitle $deskTitle
        if (-not $gotOnPhone) { Start-Sleep -Seconds 3 }
    }
    Row "Sync Desk -> phone (1 capture)" ($(if ($gotOnPhone) { "PASS" } else { "FAIL" })) "desk_events=$seeded ms=$($sw.ElapsedMilliseconds - $t0) last=$(if ($sn) { ($sn -replace '.*SYNC_NOW=', '') } else { 'no SYNC_NOW line' })"

    # Phone -> Desk: capture typed through the real capture box (adb input), then Sync now.
    $phoneTitle = "vf emu sync p2d " + (Get-Random -Minimum 1000 -Maximum 9999)
    adb shell am start -n "$Pkg/.MainActivity" | Out-Null
    Start-Sleep -Seconds 3
    adb shell uiautomator dump /sdcard/vf_ui.xml *> $null
    $xml = (adb shell cat /sdcard/vf_ui.xml) -join "`n"
    $m = [regex]::Match($xml, 'class="android\.widget\.EditText"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
    $typed = $false
    if ($m.Success) {
        adb shell input tap ([int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)) ([int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)) | Out-Null
        Start-Sleep -Milliseconds 500
        adb shell input text ($phoneTitle -replace ' ', '%s') | Out-Null
        adb shell input keyevent KEYCODE_ENTER | Out-Null
        Start-Sleep -Seconds 2
        $typed = Phone-HasTitle $phoneTitle
    }
    if (-not $typed) {
        Row "Sync phone -> Desk (1 capture)" "FAIL" "capture box not found or capture not saved on the phone (EditText=$($m.Success))"
    } else {
        $t0 = $sw.ElapsedMilliseconds
        adb logcat -c | Out-Null
        Phone-Broadcast "SYNC_NOW"
        $sn2 = Wait-Log "VF_SYNC" "SYNC_NOW=" 60
        Desk-Send "WAIT_TITLE 40000 $phoneTitle"
        $item = Desk-Expect "PEER_ITEM" 50
        $ok = $item -and -not $item.StartsWith("FAIL")
        Row "Sync phone -> Desk (1 capture)" ($(if ($ok) { "PASS" } else { "FAIL" })) "ms=$($sw.ElapsedMilliseconds - $t0) desk_item=$(if ($ok) { $item.Substring(0, [math]::Min(8, $item.Length)) + '...' } else { 'none' }) phone=$(if ($sn2) { ($sn2 -replace '.*SYNC_NOW=', '') } else { 'no SYNC_NOW line' })"
    }
} catch {
    if ($Rows.Count -eq 0) { Row "Emulator <-> Desk sync" "FAIL" $_.Exception.Message }
} finally {
    try { Desk-Send "QUIT" } catch {}
    try { if ($port) { adb reverse --remove "tcp:$port" *> $null } } catch {}
    if (-not $desk.WaitForExit(20000)) { $desk.Kill() }
    # Clean up: drop the phone's pin to the throw-away Desk, tombstone harness captures, delete the temp profile.
    adb logcat -c | Out-Null
    Phone-Broadcast "SYNC_UNPAIR_ALL"
    Phone-Broadcast "TEST_DATA_REMOVE"
    Start-Sleep -Seconds 2
    Remove-Item -Recurse -Force $deskProfile -ErrorAction SilentlyContinue
}
Write-Host ""
$Rows | Format-Table -AutoSize
$Rows | ConvertTo-Json | Set-Content -Path (Join-Path ([IO.Path]::GetTempPath()) "vf-emu-desk-sync.json") -Encoding UTF8
if (@($Rows | Where-Object { $_.Status -ne "PASS" }).Count -gt 0) { exit 1 } else { exit 0 }
