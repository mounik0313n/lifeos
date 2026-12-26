# Laptop test-data removal (2026-12-26, 18:22 IST)

Done under the owner's autonomy grant (remove test-made items without showing the list first; Undo kept).

- Where: laptop Saathi (Desk, `%APPDATA%\VaultFlow`), Settings > Data > Remove test data.
- Removed: **97 items**, all harness strings `vf lat <n>` (latency checks) plus other `vf ...` selftest captures,
  as ONE undoable saga (Settings > Data > Undo, or the event log).
- Left behind (not on the detector list yet, fixed in the next build): `vf survival check in 5 minutes`,
  `vf doze check in 2 minutes`.

Bugs found while doing it:
1. Plan > "Not today" still lists 56 deleted `vf lat` items after Re-plan (stale overflow list).
2. One launch of the new build showed an EMPTY vault (Inbox zero, setup screen, Focus 0m) though the data was
   intact. A relaunch showed everything. When the vault cannot be read, the app must show an error, not an empty vault.
3. The detector misses the two strings above.

## 20:00 IST re-run on build 0771975
- Phone: Remove test data found 2 harness items and removed them in one undoable saga; rescan = 0.
- Laptop: "No test data found. Your vault is clean." Inbox zero; Plan "Not today" no longer lists deleted items.
- Real data visible on the laptop: phone sleep estimate synced, goals show measured progress, Work focus shown.
