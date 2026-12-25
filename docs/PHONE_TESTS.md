# VaultFlow — Manual Phone Test Sessions

Run these steps on the OnePlus 13 (DEBUG build only until H3) and report PASS/FAIL + pasted output.

---

## Slice 3+4 — Capture → item → Now screen + Reminders

### Install
```powershell
.\gradlew.bat :androidCore:installDebug --no-daemon
```
Confirm no `INTERNET` permission in installed package:
```powershell
adb shell dumpsys package com.vaultflow.core | Select-String "INTERNET|USE_EXACT_ALARM|POST_NOTIFICATIONS|RECEIVE_BOOT_COMPLETED"
```

### A. Widget & QS Tile Capture
1. Add the **VaultFlow Capture** widget to the home screen.
2. Add the **Capture** tile to Quick Settings.
3. Tap the widget → confirm VaultFlow CORE opens with the capture input focused (no text pre-filled).
4. Pull down Quick Settings → tap **Capture** → confirm capture input focuses.

### B. Spoofed Intent Check
```powershell
adb shell am start -n com.vaultflow.core/.MainActivity -a android.intent.action.SEND --es android.intent.extra.TEXT "spoofed task"
```
Expected: NO item created; capture input stays empty and unfocused.

### C. Capture Latency (20 captures, `VF_CAPTURE_LAT`) + StrictMode Check
Clear logcat before starting:
```powershell
adb logcat -c
adb logcat -v time -s VF_CAPTURE_LAT:*
```
1. Submit 20 captures (mix of English & Hinglish, e.g. `Buy milk kal`, `call back kal 5 baje`, `Test note today`).
   - Confirm `call back kal 5 baje` displays a **bell icon** (🔔) next to the IST time.
   - Confirm date-only `Buy milk kal` displays NO bell icon.
2. Trigger 3 cold taps (force-stop app, tap widget) and 3 warm taps (app in background, tap widget/tile) to record `TAP_TO_INPUT`.
3. Undo one capture and dismiss a card if present.
4. Check `StrictMode` (debug builds detect main-thread disk reads/writes):
```powershell
adb logcat -d | Select-String StrictMode
```
Expected: **NO** VaultFlow disk read/write violations on the main thread.
5. Paste all `VF_CAPTURE_LAT` lines here so we can compute exact median + p95:
   - Target `SUBMIT_TO_ROW`: median **< 300 ms** and p95 **< 300 ms** over 20 captures.
   - Target `TAP_TO_INPUT`: cold **< 1000 ms**, warm **< 300 ms**.

### D. Undo Snackbar
1. Capture a synthetic item.
2. Tap **Undo** on the snackbar.
3. Expected: item disappears from Now/Inbox immediately; event log retains `CaptureReceived` + `ItemCreated` + `ItemDeleted`.

### E. Reminders (using REAL UI captures — see `docs/TESTING_REMINDERS.md`)
1. Capture **`test alarm in 2 minutes`** in the app UI → confirm bell icon appears.
2. **Locked screen:** lock phone, wait 2 min → notification fires with `Done` and `Snooze 10m`.
3. **Forced Doze:** capture `doze test in 2 minutes`, run `adb shell dumpsys deviceidle force-idle`, wait 2 min → fires on time → run `adb shell dumpsys deviceidle unforce`.
4. **Reboot:** capture `reboot test in 3 minutes`, run `adb reboot`, unlock after boot → check `adb shell dumpsys alarm | Select-String "com.vaultflow.core"` → fires on time.
5. **Missed reminder:** capture `missed test in 1 minute`, power off the phone for 2+ minutes past its scheduled time, boot and unlock → **Missed VaultFlow reminder** notification appears once with scheduled IST time.
6. **OnePlus battery optimization ON vs OFF:** record PASS/FAIL + delay seconds for both settings.
7. **Snooze 10m:** tap `Snooze 10m` on a fired notification → confirm a separate one-shot alarm fires 10 min later without moving any recurring series.

### F. Desk Restart Persistence
1. Run:
```powershell
.\gradlew.bat :desk:run --no-daemon
```
2. Capture 1 synthetic item (e.g. `Desk restart test tomorrow`).
3. Confirm DB created under `%APPDATA%\VaultFlow\vaultflow.db` (NOT inside `C:\Dev\lifeos`).
4. Close and relaunch Desk.
5. Expected: captured item is still present in Now/Inbox.

---

## Slice 5b — Plan tab (DEVICE-PENDING)

### Install (upgrades the DB from schema v2 to v3 in place)
```powershell
.\gradlew.bat :androidCore:installDebug --no-daemon
```

### Steps (report PASS/FAIL for each)
1. Open the app: existing Now/Inbox items are all still there (migration kept data).
2. Capture `write report` and `call bank`. Tap **Plan**: both appear as 30-min blocks on today's timeline after the current time; header says "Plan for <today>".
3. Tap a block → **+15**: it moves 15 min later and shows the lock icon. Snackbar **Undo** → it returns and unlocks.
4. Long-press a block and drag it about an hour down → release: it snaps to a 15-min mark and locks.
5. Drag a block onto another block → refused with "That overlaps another block."; nothing moves.
6. **+ Fixed event**: title `Standup`, start/end covering an unlocked block (24 h `HH:mm`) → **Add**: grey fixed block appears; the unlocked block moves clear of it (10 min buffer); locked blocks don't move.
7. Tap the fixed event → **Remove**: it disappears and the plan re-flows.
8. Tap energy **1**: deep tasks (if any) move to "Not today" with "needs more energy…".
9. Swipe the app away, reopen, tap **Plan**: blocks, locks and fixed events are unchanged.
10. Quick check for main-thread disk access: `adb logcat -d | Select-String "StrictMode"` should show no new violations from the Plan tab.

## GUIDE — Now "Do this now", routines, close the day (DEVICE-PENDING)
Plan: `docs/plans/guide-agentic.md`. Synthetic tasks only. Report PASS/FAIL per step.
- G1 Now shows "DO THIS NOW" with a why-line and one-tap buttons; tap Done on a task → it leaves Now.
- G2 Capture a task due in 1 h and one overdue → the overdue one is primary; "I'm stuck" shows a 3-step next-hour plan.
- G3 Ask "ab kya karu" / "nenu ippudu emi cheyyali" → instant reply (no model needed), nothing new in Inbox.
- G4 Add tasks whose estimates exceed today's free time → "Your day doesn't fit" card → Propose fix → Accept fix moves them to tomorrow; Undo in Ask restores.
- G5 After 06:30, wait for the 15-min worker → one "Good morning" notification (budget 3/day, none in quiet hours) + a draft in Plan; nothing auto-accepted.
- G6 After 22:00 → Close the day card: Tomorrow / Pick day / Someday / Done / Drop (Drop waits in Ask approvals); Pin tomorrow's top 3.
