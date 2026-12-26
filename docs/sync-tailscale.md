# Sync when apart: Tailscale setup (owner, about 10 minutes)

Owner decision 2026-12-26: phone and laptop also sync over your own Tailscale tailnet. The data stays end-to-end encrypted by VaultFlow (Noise); Tailscale only carries the encrypted bytes. VaultFlow CORE still has no internet permission; LINK carries the bytes.

1. Laptop: install Tailscale for Windows from tailscale.com and sign in.
2. Phone: install Tailscale from the Play Store and sign in with the SAME account. Leave the VPN on.
3. Check both show "Connected" and the laptop has a 100.x.y.z address (Tailscale app -> This device).
4. Laptop: open VaultFlow -> More -> Sync. It should say "Reachable over Tailscale: 100.x.y.z". If not, press "Apply" once.
5. Optional firewall fence (admin PowerShell): `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/sync-firewall.ps1 -Apply` (allows the sync port on the Private LAN and the Tailscale adapter only).
6. Re-pair once: Sync -> "Show pairing code", then on the phone long-press the VaultFlow icon -> "Pair Desk" -> scan. The new code carries the Tailscale address.
7. Test: turn the phone's Wi-Fi off (mobile data on), add a capture on the phone, tap "Sync now"; it appears on the laptop.
8. Old pairing kept? The pairing screen shows "Laptop address (Tailscale)": type the laptop's 100.x address there instead of re-pairing.
9. At home, sync still goes over the LAN first; Tailscale is only tried when the LAN does not answer.
10. To stop: Sync -> "Tailscale off" (laptop), or sign out of Tailscale.

## If the phone can't reach the laptop over Tailscale (checklist)

Desk shows a one-line hint under "Reachable over Tailscale" whenever a Tailscale interface is up. The app only shows it: it never runs `netsh` or any admin command. Go through these in order:

1. **Tailscale adapter must be Private.** Admin PowerShell: `Get-NetConnectionProfile -InterfaceAlias Tailscale` must say `NetworkCategory : Private`. If it says Public: `Set-NetConnectionProfile -InterfaceAlias Tailscale -NetworkCategory Private`.
2. **Apply the firewall fence:** `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/sync-firewall.ps1 -Apply` (allows the sync port on the Private LAN profile and the Tailscale adapter only).
3. **Remove any inbound Block rule for VaultFlow or java.** A Block rule beats every Allow rule. Check: `Get-NetFirewallRule -Direction Inbound -Action Block | Where-Object { $_.DisplayName -match 'VaultFlow|java|OpenJDK' }`. Windows adds such a rule when its "allow on networks" prompt was answered with Cancel; delete it in Windows Defender Firewall -> Inbound Rules.
4. **The laptop must not sleep.** A sleeping laptop is unreachable. Settings -> System -> Power -> Screen and sleep: "When plugged in, put my device to sleep after" = Never (or at least longer than you are away). Desk re-binds a dead listener by itself within a minute of waking (health check every 60 s).
5. **Open LINK once** on the phone after installing it, so Android asks for and records the local network / nearby devices permission (Android 16+). Allow it.
6. **LINK must not be in Tailscale's excluded apps.** Phone: Tailscale -> Settings -> Split tunneling / Excluded apps: VaultFlow LINK must NOT be ticked (CORE has no internet and does not matter here).
7. **Test with Wi-Fi off on the phone:** turn Wi-Fi off (mobile data on, Tailscale connected), add a capture on the phone, open Sync and tap "Sync now". The capture appears on the laptop within a few seconds. Turn Wi-Fi back on afterwards; at home the LAN is tried first again.
