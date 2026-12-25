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
