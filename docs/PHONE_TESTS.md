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

### C. Capture Latency (20 captures, `VF_CAPTURE_LAT`)
Clear logcat before starting:
```powershell
adb logcat -c
adb logcat -v time -s VF_CAPTURE_LAT:*
```
1. Submit 20 captures (mix of English & Hinglish, e.g. `Buy milk kal`, `Call back 5 baje`, `Test note today`).
2. Trigger 3 cold taps (force-stop app, tap widget) and 3 warm taps (app in background, tap widget/tile) to record `TAP_TO_INPUT`.
3. Paste all `VF_CAPTURE_LAT` lines here so we can compute exact median + p95:
   - Target `SUBMIT_TO_ROW`: median **< 300 ms** and p95 **< 300 ms** over 20 captures.
   - Target `TAP_TO_INPUT`: cold **< 1000 ms**, warm **< 300 ms**.

### D. Undo Snackbar
1. Capture a synthetic item.
2. Tap **Undo** on the snackbar.
3. Expected: item disappears from Now/Inbox immediately; event log retains `CaptureReceived` + `ItemCreated` + `ItemDeleted`.

### E. Reminders (see `docs/TESTING_REMINDERS.md` for full adb commands)
- Fires while locked
- Fires in forced Doze (`dumpsys deviceidle force-idle`)
- Survives reboot (`BOOT_COMPLETED`)
- OnePlus battery optimization ON vs OFF recorded
- Notification actions: `Done` and `Snooze 10m`

### F. Desk Restart Persistence
1. Run:
```powershell
.\gradlew.bat :desk:run --no-daemon
```
2. Capture 1 synthetic item (e.g. `Desk restart test tomorrow`).
3. Confirm DB created under `%APPDATA%\VaultFlow\vaultflow.db` (NOT inside `C:\Dev\lifeos`).
4. Close and relaunch Desk.
5. Expected: captured item is still present in Now/Inbox.
