# Testing Reminders on Phone (OnePlus 13)

All commands run from PowerShell on Windows with the phone connected via USB debugging.

## 1. Setup & Permissions
```powershell
adb shell dumpsys package com.vaultflow.core | Select-String "USE_EXACT_ALARM|POST_NOTIFICATIONS|RECEIVE_BOOT_COMPLETED|INTERNET"
```
Expected: `USE_EXACT_ALARM`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED` present; **NO** `INTERNET`.

Grant notifications if prompted on first launch (Android 13+).

Check exact alarm status:
```powershell
adb shell cmd alarm list | Select-String "vaultflow"
```

## 2. Reminder Fires While Screen Locked
1. Create a reminder 2 minutes in the future (or trigger test arm in debug build).
2. Lock the phone screen.
3. Wait until `fireAt` passes.
4. Expected: high-priority notification appears with `Done` and `Snooze 10m` actions.
5. Check logcat / `local_alarm_registry` cleared.

## 3. Reminder Fires in Forced Doze
```powershell
adb shell dumpsys deviceidle force-idle
# Wait until fireAt passes — setAlarmClock is Doze-exempt
adb shell dumpsys deviceidle unforce
```
Expected: notification fires on time while in forced Doze.

## 4. Reminder Survives Reboot (`BOOT_COMPLETED`)
1. Schedule a reminder 3 minutes in the future.
2. Reboot the phone:
```powershell
adb reboot
```
3. Unlock after boot and check alarms re-armed:
```powershell
adb shell dumpsys alarm | Select-String "com.vaultflow.core"
```
Expected: alarm is re-registered and fires on time.

## 5. Time / Timezone Change Re-arm
```powershell
adb shell am broadcast -a android.intent.action.TIMEZONE_CHANGED -p com.vaultflow.core
adb shell dumpsys alarm | Select-String "com.vaultflow.core"
```
Expected: `SystemEventsReceiver` triggers `rearmAll()` and alarm stays armed.

## 6. OnePlus Battery Optimization Test (ON vs OFF)
Record BOTH results in `docs/MILESTONES.md` after testing on the OnePlus 13:
- **Battery Optimization ON (default):** Settings → Apps → VaultFlow CORE → Battery usage → Optimize / Restrict background.
  - Lock screen, run `adb shell dumpsys deviceidle force-idle`, record whether reminder fires on time (PASS/FAIL + delay seconds).
- **Battery Optimization OFF (Unrestricted):** Settings → Apps → VaultFlow CORE → Battery usage → Allow background activity / Don't optimize.
  - Lock screen, run `adb shell dumpsys deviceidle force-idle`, record whether reminder fires on time (PASS/FAIL + delay seconds).
