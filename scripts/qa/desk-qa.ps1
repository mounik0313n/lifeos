<#
Desk QA runner (synthetic data, temp profiles only; never touches %APPDATA%\VaultFlow).
Runs every Desk selftest phase on a fresh temp profile (pairs share one), then the QA harness
(shared/src/desktopTest/.../qa/DeskQaHarness.kt): tz, ui (PNGs), perf (1000 items), robust (kill -9 + double launch)
and, with -Model, 25 real-model requests through runAgentRequest on llama.cpp (127.0.0.1 only).

  powershell -ExecutionPolicy Bypass -File scripts/qa/desk-qa.ps1 [-Model] [-ChatPort 18093] [-EmbedPort 18094]

Needs: JDK 21 on PATH; for model phases C:\Dev\lifeos-models\ (llama-server + pinned GGUFs).
Real-model phases refuse to start when nvidia-smi reports >= 2500 MiB used.
#>
param(
    [switch]$Model,
    [int]$ChatPort = 18093,
    [int]$EmbedPort = 18094
)
$ErrorActionPreference = "Stop"
$repo = Resolve-Path (Join-Path $PSScriptRoot "..\..")
$out = Join-Path ([System.IO.Path]::GetTempPath()) ("vf-desk-qa-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force $out | Out-Null
$init = Join-Path $out "qa-init.gradle"
@'
allprojects {
  if (path == ':desk') {
    afterEvaluate {
      tasks.register('qaPrintCp') {
        def cp = project.sourceSets.main.runtimeClasspath
        dependsOn(project.tasks.named('classes'))
        doLast { new File(System.getenv('QA_CP_OUT')).text = cp.files.join(File.pathSeparator) }
      }
    }
  }
}
'@ | Set-Content -Encoding ascii $init
$env:QA_CP_OUT = Join-Path $out "desk-cp.txt"
Push-Location $repo
try {
    & .\gradlew.bat -I $init --no-configuration-cache :desk:qaPrintCp :shared:compileTestKotlinDesktop -q
    if ($LASTEXITCODE -ne 0) { throw "build failed" }
} finally { Pop-Location }
$deskCp = Get-Content $env:QA_CP_OUT -Raw
$qaCp = (Join-Path $repo "shared\build\classes\kotlin\desktop\test") + ";" + $deskCp

function New-Profile([string]$name) {
    $p = Join-Path $out $name
    New-Item -ItemType Directory -Force $p | Out-Null
    "{`"port`":$ChatPort}" | Set-Content -Encoding ascii (Join-Path $p "brain.json")
    "{`"port`":$EmbedPort}" | Set-Content -Encoding ascii (Join-Path $p "embedder.json")
    return $p
}
function Test-Gpu {
    $used = [int]((& nvidia-smi --query-gpu=memory.used --format=csv,noheader,nounits) | Select-Object -First 1)
    return $used -lt 2500
}
$results = @()
function Invoke-Phase([string]$profile, [string]$phase) {
    $log = Join-Path $out "selftest-$phase.log"
    $sw = [Diagnostics.Stopwatch]::StartNew()
    & java -Xmx512m -cp $deskCp com.vaultflow.desk.MainKt --selftest --profile $profile --phase $phase *> $log
    $rc = $LASTEXITCODE
    $sw.Stop()
    $line = (Select-String -Path $log -Pattern "DESK_SELFTEST" | Select-Object -Last 1).Line
    $script:results += [pscustomobject]@{ Phase = $phase; Rc = $rc; Ms = $sw.ElapsedMilliseconds; Line = $line }
}
$p12 = New-Profile "p12"; Invoke-Phase $p12 "1"; Invoke-Phase $p12 "2"
$p34 = New-Profile "p34"; Invoke-Phase $p34 "3"; Invoke-Phase $p34 "4"
$p56 = New-Profile "p56"; Invoke-Phase $p56 "5"; Invoke-Phase $p56 "6"
Invoke-Phase (New-Profile "p7") "7"
$p89 = New-Profile "p89"; Invoke-Phase $p89 "8"; Invoke-Phase $p89 "9"
Invoke-Phase (New-Profile "pvoice") "voice"
if (Test-Gpu) {
    foreach ($ph in "brain", "vault", "night") { Invoke-Phase (New-Profile "p$ph") $ph }
} else { Write-Host "GPU busy (>= 2500 MiB): brain/vault/night BLOCKED" -ForegroundColor Yellow }

foreach ($mode in "tz", "ui", "perf", "robust") {
    $arg = if ($mode -eq "tz") { @() } else { @((Join-Path $out $mode)) }
    & java -Xmx768m -cp $qaCp com.vaultflow.shared.qa.DeskQaHarness $mode @arg *> (Join-Path $out "qa-$mode.log")
}
if ($Model) {
    if (Test-Gpu) {
        $mp = New-Profile "pmodel"
        & java -Xmx768m -cp $qaCp com.vaultflow.shared.qa.DeskQaHarness model $mp (Join-Path $out "model-ui") *> (Join-Path $out "qa-model.log")
    } else { Write-Host "GPU busy: model run BLOCKED" -ForegroundColor Yellow }
}
$results | Format-Table -AutoSize
Write-Host "Logs + PNGs: $out"
