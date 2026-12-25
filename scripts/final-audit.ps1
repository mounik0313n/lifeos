<#
.SYNOPSIS
  H4 final audit: runs `check --rerun-tasks` (which includes every guard and the SBOM), then writes
  docs/AUDIT_REPORT.md with test counts per suite, guard results, SBOM cross-check against
  gradle/verification-metadata.xml, dependencies added since the last audit, and the open threat items.

.PARAMETER SkipBuild
  Re-use the last build outputs and log (report only). The report then says so.

.PARAMETER KeepBaseline
  Do not move the dependency baseline (docs/audit/dependency-baseline.txt) forward.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts/final-audit.ps1
#>
param(
    [switch]$SkipBuild,
    [switch]$KeepBaseline
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
Set-Location $repo

$auditDir = Join-Path $repo 'build/audit'
New-Item -ItemType Directory -Force $auditDir | Out-Null
$log = Join-Path $auditDir 'gradle-check.log'
$reportPath = Join-Path $repo 'docs/AUDIT_REPORT.md'
$baselinePath = Join-Path $repo 'docs/audit/dependency-baseline.txt'

# ------------------------------------------------------------------ 1. build
$exitCode = 0
$started = Get-Date
if (-not $SkipBuild) {
    Write-Host 'Running: gradlew check sbom verifyAuditGuards --rerun-tasks --continue (this takes several minutes)'
    $gradleArgs = @('check', 'sbom', 'verifyAuditGuards', '--rerun-tasks', '--continue', '--no-daemon', '--console=plain')
    $proc = Start-Process -FilePath (Join-Path $repo 'gradlew.bat') -ArgumentList $gradleArgs -WorkingDirectory $repo `
        -NoNewWindow -Wait -PassThru -RedirectStandardOutput $log -RedirectStandardError "$log.err"
    $exitCode = $proc.ExitCode
} elseif (-not (Test-Path $log)) {
    throw "-SkipBuild given but no previous log at $log"
}
$elapsedMin = [math]::Round(((Get-Date) - $started).TotalMinutes, 1)
$logText = @(Get-Content $log) + @(if (Test-Path "$log.err") { Get-Content "$log.err" })

# ------------------------------------------------------------------ 2. guards
$guardPattern = '^> Task (:(\S+:)?(verify\w+|sbom|sbomFragment|lint|lintDebug|lintRelease))(\s+(\S+))?$'
$guards = [ordered]@{}
foreach ($l in $logText) {
    if ($l -match $guardPattern) {
        $name = $Matches[1]
        $outcome = 'PASS'
        if ($Matches[5]) { $outcome = $Matches[5] }
        if (-not $guards.Contains($name)) { $guards[$name] = $outcome }
    }
}
$failedTasks = @()
foreach ($l in $logText) {
    if ($l -match "Execution failed for task '([^']+)'") { $failedTasks += $Matches[1] }
}
foreach ($f in $failedTasks) { $guards[$f] = 'FAIL' }
$telemetryCounts = @($logText | Where-Object { $_ -match '^verifyNoTelemetryDeps: checked' })
$selfTestLine = @($logText | Where-Object { $_ -match '^H4 audit guard self-tests:' }) | Select-Object -First 1
$sbomLine = @($logText | Where-Object { $_ -match '^SBOM: ' }) | Select-Object -First 1

# ------------------------------------------------------------------ 3. tests
$suites = @{}
Get-ChildItem -Path $repo -Directory | Where-Object { $_.Name -notin @('build-logic', '.gradle', '.claude', 'build') } | ForEach-Object {
    $tr = Join-Path $_.FullName 'build/test-results'
    if (Test-Path $tr) {
        Get-ChildItem -Path $tr -Recurse -Filter 'TEST-*.xml' | ForEach-Object {
            $suiteName = $_.Directory.FullName.Substring($repo.Length + 1).Replace('\', '/').Replace('/build/test-results/', ' : ')
            [xml]$x = Get-Content -LiteralPath $_.FullName -Raw
            $ts = $x.testsuite
            if (-not $suites.ContainsKey($suiteName)) { $suites[$suiteName] = @{ files = 0; tests = 0; failures = 0; errors = 0; skipped = 0 } }
            $s = $suites[$suiteName]
            $s.files++
            $s.tests += [int]$ts.tests; $s.failures += [int]$ts.failures; $s.errors += [int]$ts.errors; $s.skipped += [int]$ts.skipped
        }
    }
}
$totalTests = 0; $totalBad = 0
foreach ($k in $suites.Keys) { $totalTests += $suites[$k].tests; $totalBad += $suites[$k].failures + $suites[$k].errors }

# ------------------------------------------------------------------ 4. CORE manifest INTERNET check (independent of the Gradle guard)
$coreManifests = @(Get-ChildItem -Path (Join-Path $repo 'androidCore/build/intermediates/merged_manifest') -Recurse -Filter 'AndroidManifest.xml' -ErrorAction SilentlyContinue)
$internetHits = @($coreManifests | Where-Object { (Get-Content -LiteralPath $_.FullName -Raw) -match 'android\.permission\.INTERNET' })
$corePerms = @()
foreach ($m in $coreManifests) {
    [xml]$mx = Get-Content -LiteralPath $m.FullName -Raw
    foreach ($up in $mx.manifest.'uses-permission') { $corePerms += $up.GetAttribute('name', 'http://schemas.android.com/apk/res/android') }
}
$corePerms = @($corePerms | Sort-Object -Unique)

# ------------------------------------------------------------------ 5. SBOM vs verification-metadata
$sbomPath = Join-Path $repo 'build/reports/sbom/vaultflow-sbom.cdx.json'
$sbomComponents = @(); $sbomModels = 0
$hashMismatch = New-Object System.Collections.Generic.List[string]
$sbomSha = 0; $sbomPgp = 0
if (Test-Path $sbomPath) {
    $sbom = Get-Content -LiteralPath $sbomPath -Raw | ConvertFrom-Json
    [xml]$vm = Get-Content -LiteralPath (Join-Path $repo 'gradle/verification-metadata.xml') -Raw
    $known = @{}
    foreach ($c in $vm.'verification-metadata'.components.component) {
        $key = "$($c.group):$($c.name):$($c.version)"
        foreach ($a in @($c.artifact)) {
            foreach ($s in @($a.sha256)) { if ($s) { $known["$key|$($s.value)"] = $true } }
        }
    }
    # PGP trust rules: <trusted-key group=.. name=.. version=.. regex=..> or nested <trusting .../>.
    $trustRules = New-Object System.Collections.Generic.List[object]
    foreach ($k in @($vm.'verification-metadata'.configuration.'trusted-keys'.'trusted-key')) {
        if ($k.group) { $trustRules.Add($k) }
        foreach ($tr in @($k.trusting)) { if ($tr -and $tr.group) { $trustRules.Add($tr) } }
    }
    function Test-Rule($rule, $attr, $value) {
        $pat = $rule.GetAttribute($attr)
        if (-not $pat) { return $true }
        if ($rule.GetAttribute('regex') -eq 'true') { return [regex]::IsMatch($value, "^(?:$pat)$") }
        return $pat -eq $value
    }
    foreach ($comp in $sbom.components) {
        if ($comp.type -eq 'library') {
            $sbomComponents += "$($comp.group):$($comp.name):$($comp.version)"
            $sha = $comp.hashes[0].content
            if ($known.ContainsKey("$($comp.group):$($comp.name):$($comp.version)|$sha")) { $sbomSha++; continue }
            $trusted = $false
            foreach ($rule in $trustRules) {
                if ((Test-Rule $rule 'group' $comp.group) -and (Test-Rule $rule 'name' $comp.name) -and (Test-Rule $rule 'version' $comp.version)) { $trusted = $true; break }
            }
            if ($trusted) { $sbomPgp++ } else { $hashMismatch.Add("$($comp.group):$($comp.name):$($comp.version) sha256=$sha") }
        } else { $sbomModels++ }
    }
}
$sbomComponents = @($sbomComponents | Sort-Object -Unique)

# ------------------------------------------------------------------ 6. dependency delta
$baselineInfo = 'none (first audit run)'
$added = @(); $removed = @()
if (Test-Path $baselinePath) {
    $base = @(Get-Content $baselinePath | Where-Object { $_ -and -not $_.StartsWith('#') })
    $baselineInfo = (Get-Content $baselinePath -TotalCount 1)
    $added = @($sbomComponents | Where-Object { $base -notcontains $_ })
    $removed = @($base | Where-Object { $sbomComponents -notcontains $_ })
} else {
    $added = $sbomComponents
}

# ------------------------------------------------------------------ 7. open threats
$threatRows = @()
$tm = Join-Path $repo 'docs/THREAT_MODEL.md'
if (Test-Path $tm) {
    foreach ($l in Get-Content $tm) {
        if ($l -match '^\|\s*(T\d+)\s*\|' -and $l -match '\|\s*(OPEN|PARTIAL)\s*\|\s*$') {
            $cols = $l.Split('|') | ForEach-Object { $_.Trim() }
            $threatRows += "| $($cols[1]) | $($cols[2]) | $($Matches[1]) |"
        }
    }
}

# ------------------------------------------------------------------ 8. verdict + report
$guardFails = @($guards.Keys | Where-Object { $guards[$_] -eq 'FAIL' })
$pass = ($exitCode -eq 0) -and ($totalBad -eq 0) -and ($internetHits.Count -eq 0) -and ($hashMismatch.Count -eq 0) -and ($guardFails.Count -eq 0) -and ($totalTests -gt 0)
$verdict = 'FAIL'
if ($pass) { $verdict = 'PASS' }
$commit = (git rev-parse --short HEAD).Trim()
$branch = (git rev-parse --abbrev-ref HEAD).Trim()
$dirty = [bool](git status --porcelain)

$r = New-Object System.Collections.Generic.List[string]
$r.Add('# VaultFlow final audit report (H4)')
$r.Add('')
$r.Add('Generated by `scripts/final-audit.ps1`. Do not edit by hand; re-run the script.')
$r.Add('')
$r.Add("- Date: $((Get-Date).ToString('yyyy-MM-dd HH:mm zzz'))")
$r.Add("- Tree: branch ``$branch`` at ``$commit`` (uncommitted changes present: $dirty)")
if ($SkipBuild) { $r.Add('- Build: SKIPPED (report built from the previous log)') } else { $r.Add("- Build: ``gradlew check sbom verifyAuditGuards --rerun-tasks --continue`` exit code $exitCode, $elapsedMin min") }
$r.Add("- **Verdict: $verdict**")
$r.Add('')
$r.Add('## Hard checks')
$r.Add('')
$r.Add('| Check | Result |')
$r.Add('|---|---|')
$r.Add("| Gradle ``check --rerun-tasks`` green | $(if ($exitCode -eq 0) { 'PASS' } else { 'FAIL (exit ' + $exitCode + ')' }) |")
$r.Add("| Tests: $totalTests run, $totalBad failed/errored | $(if ($totalBad -eq 0 -and $totalTests -gt 0) { 'PASS' } else { 'FAIL' }) |")
$r.Add("| No INTERNET in any merged androidCore manifest ($($coreManifests.Count) variants scanned by the script itself) | $(if ($internetHits.Count -eq 0 -and $coreManifests.Count -gt 0) { 'PASS' } else { 'FAIL' }) |")
$r.Add("| No telemetry SDK in deps/sources/manifests/build scripts (``verifyNoTelemetry``) | $(if ($guards[':verifyNoTelemetry'] -and $guards[':verifyNoTelemetry'] -ne 'FAIL') { 'PASS' } else { 'FAIL / not run' }) |")
$r.Add("| Every SBOM artifact is covered by verification-metadata.xml: sha256 pin or PGP trusted-key rule ($($sbomComponents.Count) components: $sbomSha sha256, $sbomPgp PGP-trusted) | $(if ($hashMismatch.Count -eq 0 -and $sbomComponents.Count -gt 0) { 'PASS' } else { 'FAIL (' + $hashMismatch.Count + ' unmatched)' }) |")

$guardRows = @(
    @(':verifyCommonMainPure', 'No java.*/javax.*/android.* in commonMain/commonTest'),
    @(':verifyLoopbackHttp', 'HTTP only via requireLoopback (llama-server on 127.0.0.1), no remote URL literals'),
    @(':verifyServerSocketsBound', 'No wildcard/unbound listening sockets'),
    @(':verifyNoShellExec', 'No shell execution / Runtime.exec'),
    @(':verifyNoContentLogging', 'No content-like values in log/print calls'),
    @(':verifyNoSecretsInRepo', 'No keys/DBs/backups tracked; .gitignore covers them'),
    @(':verifyAuditGuardSelfTests', 'Guard negative fixtures all flagged, clean fixtures pass'),
    @(':androidCore:verifyCoreManifestPermissions', 'CORE merged-manifest permissions all reviewed (allowlist)')
)
foreach ($g in $guardRows) {
    $res = 'NOT RUN'
    $sub = @($guards.Keys | Where-Object { $_ -eq $g[0] -or $_ -like ($g[0] + '*') })
    if ($sub.Count -gt 0) {
        $res = 'PASS'
        foreach ($s in $sub) { if ($guards[$s] -eq 'FAIL') { $res = 'FAIL' } }
    }
    $r.Add("| $($g[1]) (``$($g[0])``) | $res |")
    if ($res -ne 'PASS') { $pass = $false }
}$r.Add('')
$r.Add("CORE merged-manifest permissions: $($corePerms -join ', ')")
$r.Add('')
$r.Add('## Test suites (from JUnit XML)')
$r.Add('')
$r.Add('| Module : suite | Classes | Tests | Failures | Errors | Skipped |')
$r.Add('|---|---|---|---|---|---|')
foreach ($k in ($suites.Keys | Sort-Object)) {
    $s = $suites[$k]
    $r.Add("| $k | $($s.files) | $($s.tests) | $($s.failures) | $($s.errors) | $($s.skipped) |")
}
$r.Add("| **Total** | | **$totalTests** | | | |")
$r.Add('')
$r.Add('## Guards')
$r.Add('')
$r.Add('| Task | Result |')
$r.Add('|---|---|')
foreach ($k in ($guards.Keys | Sort-Object)) { $r.Add("| ``$k`` | $($guards[$k]) |") }
$r.Add('')
if ($selfTestLine) { $r.Add("- $selfTestLine") }
foreach ($l in $telemetryCounts) { $r.Add("- $l") }
if ($sbomLine) { $r.Add("- $sbomLine") }
if ($failedTasks.Count -gt 0) {
    $r.Add('')
    $r.Add('Failed tasks:')
    foreach ($f in ($failedTasks | Sort-Object -Unique)) { $r.Add("- ``$f``") }
}
$r.Add('')
$r.Add('## SBOM')
$r.Add('')
$r.Add("- File: ``build/reports/sbom/vaultflow-sbom.cdx.json`` (CycloneDX 1.5, $($sbomComponents.Count) library components + $sbomModels pinned model files; not committed, regenerated by every ``check``)")
if ($hashMismatch.Count -gt 0) {
    $r.Add('- Components with neither a matching sha256 nor a PGP trusted-key rule in verification-metadata.xml:')
    foreach ($m in $hashMismatch) { $r.Add("  - $m") }
}
$r.Add('')
$r.Add('## Dependencies added since the last audit')
$r.Add('')
$r.Add("Baseline: $baselineInfo")
$r.Add('')
if ($added.Count -eq 0 -and $removed.Count -eq 0) { $r.Add('No change.') }
if ($added.Count -gt 0) {
    $r.Add("Added ($($added.Count)):")
    $r.Add('')
    foreach ($a in $added) { $r.Add("- $a") }
}
if ($removed.Count -gt 0) {
    $r.Add('')
    $r.Add("Removed ($($removed.Count)):")
    $r.Add('')
    foreach ($a in $removed) { $r.Add("- $a") }
}
$r.Add('')
$r.Add('## Open items from docs/THREAT_MODEL.md (status OPEN or PARTIAL)')
$r.Add('')
if ($threatRows.Count -eq 0) { $r.Add('None found (or THREAT_MODEL.md missing).') } else {
    $r.Add('| ID | Threat | Status |')
    $r.Add('|---|---|---|')
    foreach ($t in $threatRows) { $r.Add($t) }
}
$r.Add('')
$r.Add('## Not covered by this automated audit')
$r.Add('')
$r.Add('- Device behaviour (reminders under Doze/reboot, SQLCipher on the phone, LINK/CORE AIDL): DEVICE-PENDING, see docs/PHONE_TESTS.md.')
$r.Add('- Reproducible build: run `scripts/verify-reproducible.ps1` separately (two clean builds; not part of `check`).')
$r.Add('- Desk outbound firewall rule and LAN-only bind are OS configuration, not verifiable from the build.')

if (-not $pass) { $verdict = 'FAIL'; for ($i = 0; $i -lt $r.Count; $i++) { if ($r[$i] -like '- **Verdict:*') { $r[$i] = '- **Verdict: FAIL**' } } }
New-Item -ItemType Directory -Force (Split-Path $reportPath) | Out-Null
$r | Set-Content -Encoding UTF8 $reportPath
$inHard = $false
foreach ($line in $r) {
    if ($line -eq '## Hard checks') { $inHard = $true; continue }
    if ($inHard -and $line.StartsWith('## ')) { break }
    if ($inHard -and $line.StartsWith('|')) { Write-Host $line }
}
Write-Host "Report written: $reportPath  (verdict $verdict)"

if (-not $KeepBaseline -and $sbomComponents.Count -gt 0 -and $exitCode -eq 0) {
    New-Item -ItemType Directory -Force (Split-Path $baselinePath) | Out-Null
    $hdr = "# dependency baseline written by final-audit.ps1 on $((Get-Date).ToString('yyyy-MM-dd')) at $commit ($($sbomComponents.Count) components)"
    @($hdr) + $sbomComponents | Set-Content -Encoding ASCII $baselinePath
}
if ($pass) { exit 0 } else { exit 1 }
