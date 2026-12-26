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
