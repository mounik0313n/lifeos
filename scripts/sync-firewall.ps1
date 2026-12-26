<#
.SYNOPSIS
  Windows firewall rules for VaultFlow Desk sync (ARCHITECTURE 9/19, owner decision 2026-12-26).

  Allows INBOUND TCP to the Desk sync port on exactly two places:
    1. the home LAN (Private network profile only, local subnet only);
    2. the Tailscale adapter only (remote 100.64.0.0/10 and fd7a:115c:a1e0::/48).
  Nothing is allowed on Public networks or any other adapter. The Desk listener itself never binds
  0.0.0.0; these rules are a second fence.

.USAGE
  Show what would change (default, changes nothing):
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts/sync-firewall.ps1
  Apply (run from an ADMIN PowerShell):
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts/sync-firewall.ps1 -Apply
  Remove both rules:
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts/sync-firewall.ps1 -Remove
#>
param(
    [int]$Port = 47811,
    [string]$TailscaleAlias = "Tailscale",
    [switch]$Apply,
    [switch]$Remove
)

$ErrorActionPreference = "Stop"
$LanRule = "VaultFlow Desk sync (LAN, Private)"
$TsRule = "VaultFlow Desk sync (Tailscale only)"

function Remove-VfRule([string]$Name) {
    $existing = Get-NetFirewallRule -DisplayName $Name -ErrorAction SilentlyContinue
    if ($existing) {
        $existing | Remove-NetFirewallRule
        Write-Host "removed: $Name"
    }
}

if ($Remove) {
    Remove-VfRule $LanRule
    Remove-VfRule $TsRule
    exit 0
}

$ts = Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object { $_.Name -like "*$TailscaleAlias*" -or $_.InterfaceDescription -like "*Tailscale*" } | Select-Object -First 1
$tsAlias = if ($ts) { $ts.Name } else { $TailscaleAlias }

Write-Host "Desk sync port : $Port"
Write-Host "LAN rule       : inbound TCP $Port, profile Private, remote LocalSubnet"
Write-Host "Tailscale rule : inbound TCP $Port, interface '$tsAlias' only, remote 100.64.0.0/10 + fd7a:115c:a1e0::/48"
if (-not $ts) { Write-Host "note: no Tailscale adapter found yet; install Tailscale first (docs/sync-tailscale.md)." }

if (-not $Apply) {
    Write-Host ""
    Write-Host "Dry run: nothing changed. Re-run with -Apply from an admin PowerShell."
    exit 0
}

Remove-VfRule $LanRule
Remove-VfRule $TsRule
New-NetFirewallRule -DisplayName $LanRule -Direction Inbound -Action Allow -Protocol TCP -LocalPort $Port `
    -Profile Private -RemoteAddress LocalSubnet | Out-Null
Write-Host "added: $LanRule"
if ($ts) {
    New-NetFirewallRule -DisplayName $TsRule -Direction Inbound -Action Allow -Protocol TCP -LocalPort $Port `
        -InterfaceAlias $tsAlias -Profile Any -RemoteAddress @("100.64.0.0/10", "fd7a:115c:a1e0::/48") | Out-Null
    Write-Host "added: $TsRule"
} else {
    Write-Host "skipped: $TsRule (no Tailscale adapter)"
}
