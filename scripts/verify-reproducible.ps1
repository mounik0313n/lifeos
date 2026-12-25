<#
.SYNOPSIS
  H4 reproducibility check: builds the Desk jars/distribution and the Android dex output twice from a
  clean tree (no build cache) and compares SHA-256 of every output file.

.DESCRIPTION
  Default targets need no signing key:
    :shared:desktopJar, :desk:jar, :desk:createDistributable (jlink app image),
    :androidCore / :androidLink debug dex merge tasks (unsigned dex = the code that goes into the APK).
  -IncludeApk also runs :androidCore:assembleDebug / :androidLink:assembleDebug. Those are signed with the
  persistent keystore (C:\Dev\lifeos-keys, never read by this script) and fail closed without it.
  APK signature blocks are expected to differ only if the signer adds a timestamp; v2/v3 APK signing
  with the same key is deterministic, so a difference there is still reported, not hidden.

  For every differing .jar/.apk/.zip the script lists the differing archive entries.
  Report: build/reproducibility/report.md (also printed). Exit code 0 = identical, 1 = differences.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts/verify-reproducible.ps1
#>
param(
    [switch]$IncludeApk,
    [int]$MaxWorkers = 2
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
Set-Location $repo
Add-Type -AssemblyName System.IO.Compression.FileSystem

$targets = @(
    ':shared:desktopJar',
    ':desk:jar',
    ':desk:createDistributable',
    ':androidCore:mergeProjectDexDebug', ':androidCore:mergeLibDexDebug', ':androidCore:mergeExtDexDebug',
    ':androidLink:mergeProjectDexDebug', ':androidLink:mergeLibDexDebug', ':androidLink:mergeExtDexDebug'
)
if ($IncludeApk) { $targets += @(':androidCore:assembleDebug', ':androidLink:assembleDebug') }

$outputRoots = @(
    'shared/build/libs',
    'desk/build/libs',
    'desk/build/compose/binaries/main/app',
    'androidCore/build/intermediates/dex/debug',
    'androidLink/build/intermediates/dex/debug'
)
if ($IncludeApk) { $outputRoots += @('androidCore/build/outputs/apk/debug', 'androidLink/build/outputs/apk/debug') }

$work = Join-Path $env:TEMP 'vaultflow-repro'
if (Test-Path $work) { Remove-Item -Recurse -Force $work }
New-Item -ItemType Directory -Force $work | Out-Null

function Get-Sha256([string]$path) {
    return (Get-FileHash -Algorithm SHA256 -LiteralPath $path).Hash.ToLowerInvariant()
}

function Invoke-CleanBuild([int]$run) {
    Write-Host "=== Run $run : clean + build (no build cache) ==="
    $log = Join-Path $work "build-$run.log"
    $gradleArgs = @('clean') + $targets + @('--no-daemon', '--no-build-cache', "--max-workers=$MaxWorkers", '--console=plain')
    $proc = Start-Process -FilePath (Join-Path $repo 'gradlew.bat') -ArgumentList $gradleArgs -WorkingDirectory $repo `
        -NoNewWindow -Wait -PassThru -RedirectStandardOutput $log -RedirectStandardError "$log.err"
    if ($proc.ExitCode -ne 0) {
        Get-Content "$log.err" -Tail 20
        Get-Content $log -Tail 40
        throw "Run $run build failed (log: $log)"
    }
    $snap = Join-Path $work "run$run"
    New-Item -ItemType Directory -Force $snap | Out-Null
    $hashes = @{}
    foreach ($root in $outputRoots) {
        $abs = Join-Path $repo $root
        if (-not (Test-Path $abs)) { $hashes["$root/<missing>"] = 'missing'; continue }
        Get-ChildItem -LiteralPath $abs -Recurse -File | ForEach-Object {
            $rel = $_.FullName.Substring($repo.Length + 1).Replace('\', '/')
            $hashes[$rel] = Get-Sha256 $_.FullName
            if ($_.Extension -in @('.jar', '.apk', '.zip')) {
                $dest = Join-Path $snap ($rel.Replace('/', '__'))
                Copy-Item -LiteralPath $_.FullName -Destination $dest
            }
        }
    }
    return $hashes
}

function Get-EntryHashes([string]$zipPath) {
    $map = @{}
    $zip = [System.IO.Compression.ZipFile]::OpenRead($zipPath)
    try {
        foreach ($e in $zip.Entries) {
            $s = $e.Open()
            try {
                $sha = [System.Security.Cryptography.SHA256]::Create()
                $map[$e.FullName] = ([BitConverter]::ToString($sha.ComputeHash($s))).Replace('-', '').ToLowerInvariant()
            } finally { $s.Dispose() }
        }
    } finally { $zip.Dispose() }
    return $map
}

$h1 = Invoke-CleanBuild 1
$h2 = Invoke-CleanBuild 2

$all = @(@($h1.Keys) + @($h2.Keys) | Sort-Object -Unique)
$same = 0
$diffs = New-Object System.Collections.Generic.List[string]
$details = New-Object System.Collections.Generic.List[string]
foreach ($k in $all) {
    $a = $h1[$k]; $b = $h2[$k]
    if ($a -eq $b) { $same++; continue }
    $diffs.Add("$k  run1=$a  run2=$b")
    if ($a -and $b -and ($k -match '\.(jar|apk|zip)$')) {
        $f1 = Join-Path $work ("run1/" + $k.Replace('/', '__'))
        $f2 = Join-Path $work ("run2/" + $k.Replace('/', '__'))
        $e1 = Get-EntryHashes $f1; $e2 = Get-EntryHashes $f2
        $names = @(@($e1.Keys) + @($e2.Keys) | Sort-Object -Unique)
        $bad = @($names | Where-Object { $e1[$_] -ne $e2[$_] })
        $details.Add("$k : $($bad.Count) of $($names.Count) entries differ: " + (($bad | Select-Object -First 10) -join ', '))
    }
}

# Unsigned content: compare every APK's zip entries (v2/v3 signatures live outside the entries; minSdk 31 => no v1 META-INF signature files).
$apkContent = New-Object System.Collections.Generic.List[string]
foreach ($k in ($all | Where-Object { $_ -match '\.apk$' })) {
    $f1 = Join-Path $work ("run1/" + $k.Replace('/', '__'))
    $f2 = Join-Path $work ("run2/" + $k.Replace('/', '__'))
    if ((Test-Path $f1) -and (Test-Path $f2)) {
        $e1 = Get-EntryHashes $f1; $e2 = Get-EntryHashes $f2
        $names = @(@($e1.Keys) + @($e2.Keys) | Sort-Object -Unique)
        $bad = @($names | Where-Object { $e1[$_] -ne $e2[$_] })
        $state = 'IDENTICAL'
        if ($bad.Count -gt 0) { $state = 'DIFFERENT: ' + (($bad | Select-Object -First 10) -join ', ') }
        $apkContent.Add("$k : $($names.Count) entries, unsigned content $state; whole file (incl. signing block) " + $(if ($h1[$k] -eq $h2[$k]) { 'identical' } else { 'differs' }))
    }
}

$verdict = 'IDENTICAL'
if ($diffs.Count -gt 0) { $verdict = 'DIFFERENT' }
$lines = New-Object System.Collections.Generic.List[string]
$lines.Add('# Reproducibility check')
$lines.Add('')
$lines.Add("- Date: $((Get-Date).ToString('yyyy-MM-dd HH:mm zzz'))")
$lines.Add("- Commit: $(git rev-parse --short HEAD) (dirty: $([bool](git status --porcelain)))")
$lines.Add("- Targets: $($targets -join ' ')")
$lines.Add("- Files compared: $($all.Count); identical: $same; different: $($diffs.Count)")
$lines.Add("- Verdict: **$verdict**")
$lines.Add('')
if ($apkContent.Count -gt 0) {
    $lines.Add('## APK unsigned content')
    foreach ($a in $apkContent) { $lines.Add("- $a") }
    $lines.Add('')
}
if ($diffs.Count -gt 0) {
    $lines.Add('## Differing files')
    foreach ($d in $diffs) { $lines.Add("- $d") }
    $lines.Add('')
    $lines.Add('## Differing archive entries')
    foreach ($d in $details) { $lines.Add("- $d") }
}
$reportDir = Join-Path $repo 'build/reproducibility'
New-Item -ItemType Directory -Force $reportDir | Out-Null
$report = Join-Path $reportDir 'report.md'
$lines | Set-Content -Encoding ASCII $report
$lines | ForEach-Object { Write-Host $_ }
if ($diffs.Count -gt 0) { exit 1 } else { exit 0 }
