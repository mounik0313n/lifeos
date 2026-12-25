# Phone completion (overnight 2026-12-25 → 26)

Scope: the PHONE half of §9 sync, §10 connectors, §14 Guardian, §2.4/H1 keys, and the phone harness.
The phone was NOT connected: everything that needs the device is `DEVICE-PENDING`, never PASS.
Host evidence = compile + host tests + guards listed below.

## Scope table

| Bullet | Files | Tests / evidence | Status |
|---|---|---|---|
| ONE shared §9 initiator (pairing + HELLO/PUSH/ACK) used by Desk TCP AND phone | `shared/commonMain/sync/SyncInitiator.kt` (moved from Desk `TcpSyncTransport.kt`: wire types, `parseLanHint`, handshake); `desktopMain/sync/TcpSyncTransport.kt` now wraps it (`SocketFrameChannel`) | `DeskToDeskSyncE2ETest` 6/6, `SyncCoordinatorTest` 7/7 (shared desktop), `:desk:test` `DeskSyncE2ETest` 11/11 + `PairingQrTest` 1/1 still green after the refactor | DONE (host) |
| Phone ↔ Desk contract over a dumb byte pipe | `commonMain/sync/BytePipe.kt`, `PipeSync.kt` (`PipeFrameChannel`, `PipeSyncPeerConnector`, `LocalBytePipe`, `PhoneSyncService`) | `PhoneDeskPipeSyncContractTest` 2/2: phone pairs with the REAL `DesktopTcpSyncServer` + `KeyringResponderPolicy` + one-time `PairingOfferBook` through a 7-byte-chunk TCP pipe, syncs both ways, 2nd round idempotent, pairing code single use, unpaired phone refused; the recorded pipe bytes contain no capture text, no PSK, no protocol JSON (LINK never sees plaintext) | DONE (host) |
| LINK `PipeService`: signature permission + per-call caller UID/cert check, LAN-only TCP, NSD fallback | `androidLink/…/PipeService.kt`, `SocketPipeEngine.kt`, `CallerVerifier.kt`, `NsdLanResolver.kt`, `shared/androidMain/sync/PipeBinder.kt` (hand-written Binder, no AIDL codegen), LINK manifest (`<queries>` core, `ACCESS_LOCAL_NETWORK`) | `:androidLink:compileDebugKotlin` green; NO host tests (see gaps) | DEVICE-PENDING |
| CORE binds LINK, all crypto in CORE | `androidCore/…/LinkPipeConnection.kt`, manifest (`permission`/`uses-permission` PIPE, `<queries><package com.vaultflow.link>`), guard: `<queries>` allowed only for allowlisted `queries-package:` entries (`GuardTasks.kt`) | `:androidCore:compileDebugKotlin`, `:androidCore:lintDebug`, `verifyNoInternet`, `verifyNoOutboundIntents`, `verifyCoreManifestPermissions`, `verifyAuditGuards`, `verifyWiring`, `verifyNoContentLogging` green | DEVICE-PENDING |
| Pair by QR scan or pasted code | `PairActivity.kt` (long-press CORE icon → "Pair with Desk", `res/xml/shortcuts.xml`), `Camera2QrScanner.kt`, `QrLumaDecoder.kt` (ZXing core 3.5.4, already pinned), `CAMERA` (already in permission allowlist) | compile only | DEVICE-PENDING |
| Sync triggers: 5 s after writes + 15 min | `PhoneSyncService` attaches the shared `SyncCoordinator` to the runtime; `GuardianWorker` (15-min inexact alarm) calls `syncNow("interval")` | `SyncCoordinatorTest` (shared trigger logic) | DEVICE-PENDING |
| UPI NotificationListener → shared parser (OTP/PIN dropped first) → ledger + signal events → SignalBus → rules + nudge budget | `SignalListener.kt` (BIND_NOTIFICATION_LISTENER_SERVICE), `PhoneComposition.kt` (`ConnectorService` + `RulesEngine` + `AndroidNudgeSink`), `wiring-allowlist.txt` entry for `ConnectorService` removed (now wired) | existing `ConnectorsFlowE2ETest` / `ConnectorMinimizationTest` (synthetic notifications, real path); harness U1–U4 | DEVICE-PENDING |
| Battery / storage connector | `AndroidDeviceConnector.kt` (numbers only), pulled every Guardian cycle | compile only | DEVICE-PENDING |
| Usage-stats connector | — | — | NOT DONE (owned by the connectors agent) |
| Phone Guardian (shared engine, alarm-registry invariant, re-arm playbook, safe mode) | `PhoneComposition.kt` (`GuardianComponents.core(..., rearmReminders = rearmAll)`, `PhoneStartGuard` 2-unfinished-starts safe mode: no sync/connectors/rules), `GuardianWorker.kt` | shared Guardian tests (existing); harness G1/G2 | DEVICE-PENDING |
| H1 phone: DB key wrapped by Android Keystore (StrongBox if available), in-place rekey keeping data, no app lock | `shared/androidMain/store/AndroidDbKeys.kt` (`AndroidKeystoreDbKeyProvider`, `AndroidDbKeyMigration`), `AndroidDbFactory.createDriver(name, bytes)`, `PhoneDbKey.kt` | compile only (Keystore + SQLCipher native are device-only); harness K1/K2 | DEVICE-PENDING |
| Phone AI executor (LiteRT-LM) | — | — | OWNER-PENDING (dependency not pinned; see below) |
| Phone harness | `scripts/phone-test.ps1` new section "Phone completion" + `-DeskPairCode`, `-SkipPhoneCompletion`; debug receiver `DebugPhoneReceiver.kt` (DUMP-protected, ids/counts only) | PowerShell parse check 0 errors | DEVICE-PENDING |

## Honest gaps
- **Not one byte has crossed a real phone.** Binder pipe, Keystore, SQLCipher rekey, Camera2, NotificationListener,
  NSD and the LINK local-network permission are all unexercised.
- **WorkManager was NOT used.** Declaring `work-runtime-ktx` directly pulls `androidx.lifecycle` POM/module files that
  are not in `gradle/verification-metadata.xml`; to avoid new downloads, the 15-min loop is an inexact
  `AlarmManager.setInexactRepeating` (ELAPSED_REALTIME, no wakeup) → `GuardianWorker` receiver with `goAsync()`.
  A slow sync can hit the broadcast time limit (sync budget 40 s). Switch to WorkManager once those artifacts are pinned.
- **Key migration has no host test** (Android Keystore + SQLCipher native lib are device-only). Order of steps mirrors
  Desk `DbKeyMigration` (key stored → verified byte backup → rekey → verify fingerprint → delete backup; WAL checkpointed
  and journal set to DELETE first), but the fingerprint is only event count + max HLC, and there is no crash-injection test.
- **NSD fallback finds nothing yet:** Desk does not advertise `_vaultflow._tcp` (no mDNS library pinned). Pairing and
  sync use the `lan_hint` from the QR; a DHCP change still needs a re-pair.
- **`ACCESS_LOCAL_NETWORK`** (Android 17 local-network protection) is declared/requested on LINK from memory of the
  platform change; verify the exact permission name on the OnePlus 13.
- ~~Nudges have no "Stop suggesting this" action~~ → follow-up: notification action → `NudgeActionReceiver` → `RulesEngine.mute`.
- ~~**LINK has no host tests on main.**~~ Follow-up: wired with `kotlin("test-junit")`, 17/17 pass. Old note: The earlier WIP's `SocketPipeEngineTest` / `CallerVerifierTest` did not compile
  with `testImplementation(kotlin("test"))` (no JUnit variant resolved) and were parked, not shipped. Wiring
  `kotlin("test-junit")` (kotlin-test-junit 2.4.21 + junit 4.13.2 are pinned) is the next step. The pipe semantics
  are covered on the host only through the recorded TCP pipe in `PhoneDeskPipeSyncContractTest`.
- Phone Ask over Desk sync: noted, not built.

## Owner actions (tomorrow)
1. Install both debug APKs (same keystore): `.\gradlew.bat :androidCore:installDebug :androidLink:installDebug`.
2. Open LINK once and allow the local-network prompt if shown.
3. Desk: Sync tab → pick Wi-Fi interface → on → Pair (accept the Windows Firewall prompt: Private only).
4. Run `powershell -ExecutionPolicy Bypass -File scripts/phone-test.ps1 -SkipReboot -DeskPairCode <Desk text code>`
   (or long-press the CORE icon → Pair with Desk → scan the QR).
5. Grant "Notification access" to VaultFlow CORE (the harness does it with `cmd notification allow_listener` on debug).
6. Phone AI: pin `androidCore/src/main/assets/brain/phone-models.json` (file, exact size, sha256, version) from
   `docs/research/latest-stack-2026-12.md`; until then every pick is refused `unpinned`. Approve the LiteRT-LM dependency.
7. First check of the day: `powershell -ExecutionPolicy Bypass -File scripts/phone-test.ps1 -Smoke` (under 5 min).

## Follow-up (phone AI installer, nudge stop, LINK tests, smoke)
| Bullet | Files | Tests | Status |
|---|---|---|---|
| §3.1 installer: SAF pick → streaming SHA-256 + exact size vs bundled manifest → `.part` copy → rename → `local_models` row; previous version kept inactive (file kept) | `shared/.../brain/install/PinnedModelInstaller.kt`, `androidCore/.../PhoneBrain.kt`, `ModelInstallActivity.kt`, `assets/brain/phone-models.json` (placeholders) | `PinnedModelInstallerTest` (correct, wrong hash, truncated/oversized, wrong version, unknown, unpinned, keep previous, missing file, I/O codes) | DONE (host) / DEVICE-PENDING (SAF) |
| Ask "AI model not installed — Install / Use Desk" | `PhoneBrainControl` as the phone `BrainControl`; Ask banner "Install model" button (Brain rail is hidden < 600 dp) → `AskIntent.BrainStart` → picker; `AskMessages.unavailable` → `PhoneModelText.askMessage` | `phoneAskStateSaysNotInstalledOnlyForPhoneStatuses` | DONE / DEVICE-PENDING |
| "Stop suggesting this" | `PhoneComposition.AndroidNudgeSink` action → `NudgeActionReceiver` (not exported) → `RulesEngine.mute` | harness `NUDGE_STOP` (real stop path, restores) | DEVICE-PENDING |
| LINK host tests | `androidLink/build.gradle.kts`, `androidLink/src/test/...` | SocketPipeEngineTest 9, CallerVerifierTest 8 | DONE |
| phone-smoke | `scripts/phone-test.ps1 -Smoke` | parse check 0 errors | DEVICE-PENDING |

Gaps: no on-phone LLM runtime (Ask stays "not installed"/"use Desk" even after a verified install); the Brain card
is hidden on phones (UI lane), so install is the Ask banner button, shown after the first Ask; SAF copy of a ~2 GB file runs in the app process
with no foreground service, so the system may kill it if the app is backgrounded (the `.part` file is then left for
the next attempt to overwrite).
