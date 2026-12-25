<#
.SYNOPSIS
  ONE command to run ALL VaultFlow tests and write docs/test-results/<date>.md:
    1. .\gradlew.bat check --no-daemon --rerun-tasks (host tests, guards, lint)
    2. scripts/phone-test.ps1 (phone harness, QS tile, 3 battery modes, widget, screenshots)
    3. Desk --selftest against a temp profile (phase 1 write + quit, phase 2 relaunch + verify,
       phase 3 plan + lock, phase 4 relaunch + verify locked block,
       phase 5 goal -> project -> linked task + habit -> plan, phase 6 relaunch + verify,
       phase 7 JNA probe + hotkey, phase 8 desk reminder + work sensor, phase 9 relaunch + verify)
    4. Two-device LAN sync test hook (SKIP until Slice 7)

.USAGE
  powershell -ExecutionPolicy Bypass -File scripts/test-all.ps1
  powershell -ExecutionPolicy Bypass -File scripts/test-all.ps1 -SkipReboot
#>
param(
    [switch]$SkipReboot,
    [switch]$SkipPhone
)

$ErrorActionPreference = "Stop"
$DateStamp = (Get-Date).ToString("yyyy-MM-dd")
$OutDir = "docs/test-results"
$OutFile = Join-Path $OutDir "$DateStamp.md"
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$AllResults = New-Object System.Collections.Generic.List[object]
function Add-Row($Suite, $Check, $Status, $Detail) {
    $AllResults.Add([PSCustomObject]@{ Suite = $Suite; Check = $Check; Status = $Status; Detail = $Detail })
}

# 1. Host build, tests, guards, strict lint
Write-Host "=== [1/4] gradlew check --rerun-tasks ===" -ForegroundColor Cyan
$sw = [System.Diagnostics.Stopwatch]::StartNew()
.\gradlew.bat check --no-daemon --rerun-tasks
$checkOk = ($LASTEXITCODE -eq 0)
$sw.Stop()
Add-Row "Host" "gradlew check --rerun-tasks" ($(if ($checkOk) { "PASS" } else { "FAIL" })) "exit=$LASTEXITCODE elapsed=$([math]::Round($sw.Elapsed.TotalSeconds))s"

# 2. Desk --selftest (temp profile outside repo)
Write-Host "=== [2/4] Desk --selftest (temp profile) ===" -ForegroundColor Cyan
$tmpProfile = Join-Path ([System.IO.Path]::GetTempPath()) ("vf-desk-selftest-" + [guid]::NewGuid().ToString("N"))
try {
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 1"
    $p1Ok = ($LASTEXITCODE -eq 0)
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 2"
    $p2Ok = ($LASTEXITCODE -eq 0)
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 3"
    $p3Ok = ($LASTEXITCODE -eq 0)
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 4"
    $p4Ok = ($LASTEXITCODE -eq 0)
    Add-Row "Desk" "selftest plan: capture -> plan -> lock -> reopen" ($(if ($p3Ok -and $p4Ok) { "PASS" } else { "FAIL" })) "p3=$p3Ok p4=$p4Ok"
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 5"
    $p5Ok = ($LASTEXITCODE -eq 0)
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 6"
    $p6Ok = ($LASTEXITCODE -eq 0)
    Add-Row "Desk" "selftest goals: goal -> project -> linked task + habit -> plan -> reopen" ($(if ($p5Ok -and $p6Ok) { "PASS" } else { "FAIL" })) "p5=$p5Ok p6=$p6Ok"
    # Slice 6: phase 7 real JNA probe + hotkey register/release (prints lengths/hashes only),
    # phase 8 desk reminder fire + work sensor -> signals -> timeline, phase 9 relaunch + verify.
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 7"
    $p7Ok = ($LASTEXITCODE -eq 0)
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 8"
    $p8Ok = ($LASTEXITCODE -eq 0)
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase 9"
    $p9Ok = ($LASTEXITCODE -eq 0)
    Add-Row "Desk" "selftest JNA probe + hotkey register" ($(if ($p7Ok) { "PASS" } else { "FAIL" })) "p7=$p7Ok (Windows only)"
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase rules"
    $rulesOk = ($LASTEXITCODE -eq 0)
    Add-Row "Desk" "selftest rules: drift -> SignalBus -> rules engine (nudge, cooldown, budget, quiet, OTP drop)" ($(if ($rulesOk) { "PASS" } else { "FAIL" })) "rules=$rulesOk"
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$tmpProfile`" --phase life"
    $lifeOk = ($LASTEXITCODE -eq 0)
    Add-Row "Desk" "selftest life: med reminders armed -> Done = dose.taken (series kept) -> quick logs -> evening + missed-dose cards" ($(if ($lifeOk) { "PASS" } else { "FAIL" })) "life=$lifeOk"
    Add-Row "Desk" "selftest desk reminders + work sensor -> timeline -> reopen" ($(if ($p8Ok -and $p9Ok) { "PASS" } else { "FAIL" })) "p8=$p8Ok p9=$p9Ok"
    # H1: dev-passphrase DB -> DPAPI-wrapped raw key (in-place rekey), open timings, lock state machine.
    # Own fresh temp profile (the phase refuses a non-empty profile and the real one).
    $secProfile = Join-Path ([System.IO.Path]::GetTempPath()) ("vf-desk-security-" + [guid]::NewGuid().ToString("N"))
    .\gradlew.bat :desk:run --no-daemon --args="--selftest --profile `"$secProfile`" --phase security"
    $pSecOk = ($LASTEXITCODE -eq 0)
    Add-Row "Desk" "selftest H1 security: dev DB -> DPAPI raw-key rekey -> reopen + lock" ($(if ($pSecOk) { "PASS" } else { "FAIL" })) "security=$pSecOk (CredUI dialog OWNER-PENDING)"
    Remove-Item -Recurse -Force $secProfile -ErrorAction SilentlyContinue
    $dbExists = Test-Path (Join-Path $tmpProfile "vaultflow.db")
    $repoDbs = Get-ChildItem -Recurse -Filter "*.db" -File | Where-Object { $_.FullName -notmatch '\\build\\' }
    $noRepoWrites = ($repoDbs.Count -eq 0)
    $deskOk = $p1Ok -and $p2Ok -and $dbExists -and $noRepoWrites
    Add-Row "Desk" "selftest persistence & location" ($(if ($deskOk) { "PASS" } else { "FAIL" })) "p1=$p1Ok p2=$p2Ok dbExists=$dbExists repoDbs=$($repoDbs.Count)"
} finally {
    if (Test-Path $tmpProfile) { Remove-Item -Recurse -Force $tmpProfile -ErrorAction SilentlyContinue }
}

# 3. Phone harness
if (-not $SkipPhone) {
    Write-Host "=== [3/4] Phone test harness ===" -ForegroundColor Cyan
    $phoneJson = Join-Path $OutDir "$DateStamp-phone.json"
    $phoneArgs = @("-ExecutionPolicy", "Bypass", "-File", "scripts/phone-test.ps1", "-ResultsDir", $OutDir, "-JsonOut", $phoneJson)
    if ($SkipReboot) { $phoneArgs += "-SkipReboot" }
    powershell @phoneArgs
    if (Test-Path $phoneJson) {
        $rows = Get-Content $phoneJson -Raw | ConvertFrom-Json
        foreach ($r in $rows) {
            Add-Row "Phone" $r.Check $r.Status $r.Detail
        }
    } else {
        Add-Row "Phone" "phone-test.ps1" "FAIL" "No JSON results produced"
    }
} else {
    Add-Row "Phone" "phone-test.ps1" "SKIP" "-SkipPhone passed"
}

# 4. Two-device LAN sync test (starts in Slice 7)
Add-Row "Sync" "Phone <-> Desk LAN sync" "SKIP" "Starts in Slice 7"

# Write unified report
$manualItems = @($AllResults | Where-Object { $_.Status -eq "MANUAL" })
$passCount = ($AllResults | Where-Object { $_.Status -eq "PASS" }).Count
$failCount = ($AllResults | Where-Object { $_.Status -eq "FAIL" }).Count
$manualCount = $manualItems.Count
$skipCount = ($AllResults | Where-Object { $_.Status -eq "SKIP" }).Count

$md = @(
    "# VaultFlow Full Test Report - $DateStamp",
    "",
    "**Summary:** PASS=$passCount | FAIL=$failCount | MANUAL=$manualCount | SKIP=$skipCount",
    "",
    "> Rule: MANUAL and SKIP are never counted as PASS.",
    "",
    "| Suite | Check | Status | Detail |",
    "|---|---|---|---|"
)
foreach ($r in $AllResults) {
    $md += "| $($r.Suite) | $($r.Check) | $($r.Status) | $($r.Detail) |"
}
$md += ""
$md += "## Manual Items Required"
if ($manualItems.Count -eq 0) {
    $md += "- None"
} else {
    foreach ($m in $manualItems) { $md += "- **[$($m.Suite)] $($m.Check):** $($m.Detail)" }
}
$md | Set-Content -Path $OutFile -Encoding UTF8

Write-Host ""
$AllResults | Format-Table -AutoSize
Write-Host "Summary: PASS=$passCount FAIL=$failCount MANUAL=$manualCount SKIP=$skipCount"
Write-Host "Saved unified report to $OutFile"
if ($failCount -gt 0) { exit 1 } else { exit 0 }
