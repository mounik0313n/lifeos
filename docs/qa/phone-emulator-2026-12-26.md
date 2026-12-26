# Phone basics on the Android emulator — 2026-12-26 (P0-5, emulator pass)

Target: `emulator-5554` (AVD `Medium_Phone_API_37.0`, API 37). Real phone (OnePlus 13) was unplugged, so this
does **not** close P0-5: the DEVICE-ONLY legs below still need `docs/qa/phone-device-<date>.md` on the phone.
Builds: `androidCore` + `androidLink` debug from this worktree (16:50). Desk side: the headless
`--selftest --phase sync-peer` process (temp profile, loopback listener 127.0.0.1, auto-Match), started from the
15:17 `Saathi` distributable jars with JDK 21, because the RAM gate held the Desk Gradle build until 17:00.
Ids, codes and counts only. No digits, PSKs, nonces or pairing codes were printed.

## Leg table

| # | Leg | Result | Evidence |
|---|---|---|---|
| 1 | `phone-test.ps1 -Smoke -Serial emulator-5554` | PASS 17/18, 1 FAIL (env) | Keystore `ALREADY_MIGRATED events=14`; Guardian all GREEN; OTP `DroppedSensitive`; `link=true`; model `UNPINNED`; regex `ok=30 failed=-`; every engine `OK`; nudge `muted=true restored=true`; widget `ok=true`; 22 s. FAIL = cold start `TotalTime=7026ms` (see leg 9) |
| 2 | First launch: onboarding, capture, item shown | PASS | After `pm clear`: `Step 1 of 5` … `Step 5 of 5`, then `Finish` opens Now (`0 open`). Capture typed through the capture box with `adb shell input`: Now hero shows the task, `Due 16:48`, counter `1 open` |
| 3 | Reminder fires (1 min ahead) | PASS | `reqCode=1094015829 fireAt=1798283884864 fired=1798283884886` (+22 ms). `dumpsys notification`: `id=1094015829 channel=vaultflow_reminders actions=3 vis=PUBLIC`, title `Saathi reminder`, text `Reminder due` (**no task title**, see bug B3) |
| 4 | Doze `force-idle` | DEVICE-ONLY (partial PASS) | Emulator can't enter deep idle: `Unable to go deep idle; stopped at INACTIVE` (`mUseMotionSensor=true mMotionSensor=null`; quick-doze and `step deep` also stop at INACTIVE). With screen off, keyguard on and battery unplugged (state INACTIVE): `reqCode=603882608 fired=+36 ms`. Real Doze needs the phone |
| 5 | Reboot: re-armed | PASS | `adb reboot` → `VF_REMINDER DIRECT_BOOT_REARM count=1`, `VF_APP START_DONE … rearmMs=305 totalMs=6239`; `dumpsys alarm` "Next alarm clock" = the reminder (one alarm, `setAlarmClock`); fired `reqCode=214007540` at +465 ms after boot. Locked (credential) direct-boot fire: DEVICE-ONLY (emulator has swipe lock only) |
| 6 | Time zone change: re-arm | PASS | `cmd alarm set-timezone Asia/Dubai`: `reqCode=460054347 armedAt 1798284339563 → 1798284345088` (rearmAll ran), `fireAt` unchanged (UTC), alarm clock same instant. Restored to `Asia/Calcutta` |
| 7 | Widgets (WIDGET_SNAPSHOT) | PASS | `ok=true fields=date,headline,next,water,focus tasks=2 habits=0 placed=0`. Placing a widget on the home screen + taps: DEVICE-ONLY (MANUAL in the full harness) |
| 8a | 6-digit pairing phone → Desk at `10.0.2.2:<port>` | PASS (after permission grant) | First try `SYNC_PAIR_SAS=FAIL reason=PipeException`: LINK had `ACCESS_LOCAL_NETWORK: granted=false` (bug B1). After `pm grant`: `digits_len=6 pair_ms=1780`, Desk `peers=1` |
| 8b | Desk → phone: 1 capture | PASS (with `adb reverse`) | `SYNC_NOW=PASS sessions=1`, phone `ITEM_MATCH found=true`, 1.8 s. Without `adb reverse` every session after pairing failed `err=PipeException` (bug B2) |
| 8c | Phone → Desk: 1 capture | PASS | phone capture via capture box, `SYNC_NOW=PASS sessions=1 sent=3`, Desk `PEER_ITEM 01a2b21d…`, 1.2 s |
| 8d | Real Wi-Fi LAN / Tailscale sync | DEVICE-ONLY | Emulator reaches the host only through `10.0.2.2` (host loopback); no NSD, no tailnet |
| 9 | Crashes / cold start | PASS (crashes), FAIL-env (cold start) | `logcat -b crash`: 0 lines for `com.vaultflow.core`; no `FATAL EXCEPTION` across install, onboarding, reboot, TZ change, sync. Cold start `am start -W`: first launch 3995 ms; later 5775–8472 ms while the host had **0.4 GB RAM free** (4 Gradle builds in parallel). Not a valid number; re-measure on the phone (limit 3000 ms smoke / 1000 ms full) |

## How to rerun

```
adb -s emulator-5554 shell pm grant com.vaultflow.link android.permission.ACCESS_LOCAL_NETWORK   # until B1 is fixed
powershell -File scripts/phone-test.ps1 -Smoke -Serial emulator-5554
powershell -File scripts/qa/emulator-desk-sync.ps1 -Serial emulator-5554 -DeskClasspathFile <file with desk runtime classpath> [-Java <java.exe>]
```
The sync script removes its pins (`SYNC_UNPAIR_ALL`), its harness captures (`TEST_DATA_REMOVE`), the `adb reverse`
rule and the temp Desk profile on exit. It never touches `%APPDATA%\VaultFlow`.

## Bugs for other lanes (not fixed here)

| Id | Severity | Where | Bug | Fix |
|---|---|---|---|---|
| B1 | **P0 on Android 17** | `androidLink` + CORE pairing UI (`PairActivity`, `PipeSync.pairFailureText`) | LINK's `ACCESS_LOCAL_NETWORK` is a runtime permission, `granted=false` after install. LINK asks only when its own `MainActivity` is opened, which nothing tells the user to do. Pairing then fails with "Could not reach the laptop: PipeException". | LINK returns a distinct error code (e.g. `LOCAL_NETWORK_DENIED`) when the permission is missing; CORE shows "Open Saathi Link once and allow Local network" with a button that starts LINK's `MainActivity`. Add a smoke check that `ACCESS_LOCAL_NETWORK` is granted for LINK |
| B2 | P1 | `shared/sync/SasPairing.kt` `routesFor()` + `SyncAddresses.isLanV4` | A Desk lan hint of `127.x` counts as "dialable" (`isLanV4` includes 127), so it wins over the address the phone actually dialed. The phone then dials its own loopback and every session fails. Only loopback-mode Desks advertise 127.x today, but nothing stops it | In `routesFor`, reject loopback hints from the peer (`127.0.0.0/8`) and keep `dialed`; or remove 127 from `isDialable` for remote hints |
| B3 | P1 (known, other lane) | `androidCore/src/main/.../ReminderReceivers.kt` | Notification says `Saathi reminder` / `Reminder due`: no task title, so the user can't tell what it is | Being fixed in the reminder lane: title in the unlocked notification, generic text only in direct boot |
| B4 | P2 | `SystemEventsReceiver` (ReminderReceivers.kt) | Re-arm on TIME_SET / TIMEZONE_CHANGED / BOOT_COMPLETED logs nothing, so the harness can only see it through `armedAt` | Log `REARM_DONE action=<action> armed=<n>` (ids/counts only) |
| B5 | P2 | onboarding (`OnboardingScreen.kt`) | Step indicator a11y label is `Step 1 of 5: ` (empty step name after the colon). Step 4 is still "Health basics (optional)": P0-6 says drop it | Owned by the P0-6 lane |
| B6 | P2 | `VaultFlowApplication` start | Boot path `START_DONE totalMs=6239` on the emulator (key 439 ms): BOOT_COMPLETED work reached the app ~40 s after `sys.boot_completed`. Probably emulator load; check on the phone | Measure on the phone |

## Harness changes in this lane

- `scripts/phone-test.ps1`: `-Serial` (sets `ANDROID_SERIAL`, which every `adb` call honours), refuses to run when two
  devices are attached and none is chosen, prints `[emulator]`, `adb get-state` instead of "any device".
- `scripts/qa/emulator-desk-sync.ps1` (new): legs 8a–8c above.
- `androidCore/src/debug/.../DebugInspectReceiver.kt`: `DUMP_REMINDERS` adds `osReg=` and `armedAt=` (re-arm
  evidence); `DUMP_RECENT_ITEMS --es title_b64 <b64>` logs `ITEM_MATCH found=<bool> id=<id>` (never the title).
