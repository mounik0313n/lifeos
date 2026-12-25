# H1 (Desk-first): DB key wrapping, app lock, auto-lock + Android FLAG_SECURE

Status: **PARTIAL** (rebased onto main @85b5a50, which has 9b, Slice 10 voice and 8d tools). Desk is host-DONE. The real Windows Security dialog check is OWNER-PENDING. Android Keystore wrapping is not built, and FLAG_SECURE is DEVICE-PENDING.
Spec: ARCHITECTURE §2.4, §19; BUILD_PLAN H1.

## Plan (as built)

### 1. Key provider and raw-key SQLCipher
- `DbKey` (commonMain, `store/DbKey.kt`) has two cases: `Passphrase(value)` (dev / tests, KDF on every open) and `Raw(32 bytes)` (SQLCipher raw-key mode, `x'<64 hex>'`, no KDF). `toString()` is always redacted.
- `DbKeyProvider` (commonMain) has a contract: `loadOrCreateKey()` durably stores a new key before returning it, and a stored key that fails to unwrap throws `DbKeyUnavailableException` and is never replaced.
- `DpapiKeyProvider` (desk, `security/DpapiKeyProvider.kt`):
  - Uses JNA `Crypt32Util.cryptProtectData/cryptUnprotectData` with CurrentUser scope, `CRYPTPROTECT_UI_FORBIDDEN` and the fixed entropy `VaultFlow/H1/db-key/v1`.
  - Stores the blob in `<profile>/keys/db.key.dpapi` (temp file + fsync + atomic rename), then reads it back and unwraps it to verify.
  - The raw key is never written to disk.
- Key transport (`SqlCipherKeys`, desktopMain):
  - The key is no longer in the JDBC URL. The URL is `jdbc:sqlite:file:<path>` only.
  - The key goes in the connection `Properties` built by willena's `SQLiteMCSqlCipherConfig.getV4Defaults()` (`withKey` / `withRawUnsaltedKey`). The driver runs `PRAGMA cipher/legacy/…; PRAGMA key` on every connection.
  - Verified by experiment and test:
    - a v4-defaults passphrase open reads DBs created by the old `?cipher=sqlcipher&legacy=4&key=` URL;
    - raw-key mode opens with the right key;
    - wrong raw key, dev passphrase and plain SQLite all get `SQLITE_NOTADB`;
    - the file header is not `SQLite format 3`.
  - Plain `PRAGMA key` issued after a URL open does NOT work with this driver (it runs statements first), so the Properties route is the supported one.
- Cipher settings are unchanged: SQLCipher v4 (`legacy=4`: 4096-byte pages, HMAC-SHA512, PBKDF2-SHA512 256000 iterations for passphrases). Only the key changes.
- `DesktopDbFactory`:
  - new `createDriver(dbName, key: DbKey)` and `openExisting(file, key: DbKey)`;
  - the String overloads (`createDriver(name, passphrase)`, `openExisting(file, passphrase = DEV)`) still work, so 9b's restore drill, the tests and the selftests are unchanged;
  - open failures pass through `SqlCipherKeys.redact` (secrets are replaced by `<redacted>` if they ever appear in a message chain).

### 2. In-place migration (`DbKeyMigration`, desktopMain)
It runs inside Desk's `openDatabase` (IO thread) before anything else opens the DB. Each start first checks which key opens the DB. For a DB still on the dev passphrase:

1. **KEY_READY**: the wrapped key is stored durably. The marker is set to `IN_PROGRESS`.
2. **BACKUP_WRITTEN**: `vaultflow.db.h1-backup` is a byte copy, fsynced, and verified. Verification means it opens with the dev passphrase and has the same fingerprint, where fingerprint = row count of every table + per-node hash-chain head `(node, max seq, hash)`.
3. **REKEYED**: `PRAGMA rekey = "x'…'"`.
4. **VERIFIED**: the DB reopens with the raw key and its fingerprint equals step 2. Otherwise the backup is restored and the status becomes `FAILED_KEPT_DEV`.
5. **MARKER_WRITTEN**: `<profile>/keys/h1-migration.json` gets the status, time, event count and row count. It never holds key material.
6. **BACKUP_DELETED**: the backup is deleted, and only at this point.

Recovery rules:
- DB opens with the raw key, a backup exists, and the marker is already verified (`MIGRATED` / `ALREADY_MIGRATED` / `RECOVERED`): the stale backup is just deleted. It is never compared against the DB or restored, because newer data may exist.
- DB opens with the raw key, a backup exists, and the marker is `IN_PROGRESS`: the run compares the backup's fingerprint with the DB's, then finishes. On a mismatch it restores the backup and migrates again.
- DB opens with neither key (torn rekey): the broken file is moved to `vaultflow.db.h1-failed-<ms>` (never deleted), the verified backup is restored, and migration runs again. The status is `RECOVERED_FROM_BACKUP`.
- The key cannot be created: the DB is untouched and stays on the dev key (`FAILED_KEPT_DEV`).
- The stored key cannot be unwrapped: it is never regenerated. If the DB still opens with the dev key, the app keeps using the dev key. Otherwise `DbKeyUnavailableException` is thrown.
- A second run only checks the keys. It does not rewrite a single byte of the DB (tested byte-for-byte).

### 3. App lock (Desk)
- `AppLock` (commonMain, `security/AppLock.kt`) is a pure state machine with an injected clock and a `DeviceCredentialPrompt`:
  - `Locked` on start → `Unlocking` → `Unlocked(since)`;
  - `tick()` locks after 15 min without `onUserActivity()`;
  - `lockNow()`;
  - `authorizeSensitive("health"|"money")` re-prompts when the last credential is older than 5 min;
  - with `requireUnlock=false` it never locks by itself, but Lock now still works.
- Idle is measured from Compose/AWT input events, using one global `AWTEventListener` (key, mouse, motion, wheel) that covers every VaultFlow window. It is not Slice 6 system idle: system idle would never lock Desk while the owner works in other apps with Desk visible.
- While locked:
  - the main window composes only `LockScreen` (the VaultFlowApp, Work and Security tabs are not in the composition);
  - the command bar is not shown, and the hotkey or tray "Quick capture" brings the lock screen up instead;
  - the focus overlay shows "Focus" without the block title;
  - the tray tooltip and menu read "Locked";
  - tray notifications become generic ("Reminder" / "Unlock VaultFlow to see details").
- Unlock goes through `WindowsCredentialPrompt`:
  1. `CredUIPromptForWindowsCredentialsW` with `CREDUIWIN_ENUMERATE_CURRENT_USER`;
  2. `CredUnPackAuthenticationBufferW(CRED_PACK_PROTECTED_CREDENTIALS)` into native `Memory` buffers;
  3. `LogonUserW(LOGON32_LOGON_INTERACTIVE)`, with the password passed as a native pointer. It is never a Java String.
  4. In `finally`, the password, user and domain buffers and the packed CredUI buffer are zeroed, then `CoTaskMemFree` is called. The token handle is closed.
  - Nothing is stored or logged.
- Settings → **Security** tab (`SecurityPanel`):
  - key mode, key protection, last migration result (ms and events verified);
  - a "Require unlock" switch, persisted in `<profile>/security.json`, default ON;
  - the re-auth rule text;
  - a **Lock now** button. The main tab bar also has a "Lock" button.
- `--no-lock`: starts unlocked and never auto-locks. It is not persisted, and the panel shows a red notice. It is for automation only.
- Sensitive detail: `ItemUiModel.sensitivity` (from `items.sensitivity`) and a shared `LocalSensitiveOpenGate` (default allow-all). `TaskItemCard`'s Edit button (the item detail on Now/Inbox/Vault) asks the gate. Desk's gate is backed by `AppLock.authorizeSensitive`.

### 4. Android (code only)
- `MainActivity` sets `FLAG_SECURE` on the whole CORE UI. It is the only activity, and every screen shows vault content.
- `AndroidDbFactory` is unchanged and still uses the dev passphrase. No permissions were added.

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Key provider interface (commonMain) | `shared/.../store/DbKey.kt` | used by every test below | DONE |
| DPAPI-wrapped 256-bit key, `<profile>/keys/db.key.dpapi`, never raw on disk | `desk/.../security/DpapiKeyProvider.kt` | `DeskSecurityTest.dpapiRoundTripStoresOnlyTheWrappedKey`, `corruptBlobIsNeverReplaced` (real DPAPI; skipped off Windows) | DONE |
| Raw-key mode; wrong key refuses; right key opens | `shared/.../store/SqlCipherKeys.kt`, `DesktopDbFactory.kt` | `DbKeyMigrationTest.rawKeyOpensWrongKeyAndDevAndPlainSqliteRefuse` | DONE |
| Key out of the JDBC URL; no secret in exceptions or logs | `SqlCipherKeys.kt` (Properties + `redact`) | `DbKeyMigrationTest.secretsNeverAppearInExceptionsOrLogs` (captures stdout/stderr + full cause chains; planted leaky exception gets redacted) | DONE |
| In-place dev→raw rekey: backup, rekey, verify, delete, marker | `shared/.../store/DbKeyMigration.kt` | `devToWrappedMigrationKeepsAllRowsEventsAndHashHead` (+ seq stays gapless after rekey) | DONE |
| Crash at any step → recoverable | same | `crashAfterEachStepIsRecoverable` (all 6 steps), `tornRekeyIsRecoveredFromTheVerifiedBackup`, `staleVerifiedBackupIsNeverRestoredOverNewerData`, `keyCreationFailureLeavesTheDevDbUntouched`, `unreadableWrappedKeyIsNeverReplaced` | DONE |
| Idempotent second run | same | `secondRunIsIdempotent` (byte-identical file), `freshProfileGetsRawKeyFromTheStart` | DONE |
| `legacy=4` settings kept | `SqlCipherKeys.properties` (`getV4Defaults`) | old-URL-created DB opens via Properties (all migration tests seed through the dev path) | DONE |
| Lock on start + 15 min idle auto-lock | `shared/.../security/AppLock.kt`, `desk/.../security/DeskSecurity.kt` | `AppLockTest.startsLockedUnlocksAndAutoLocksAfter15MinIdle` | DONE |
| Nothing rendered while locked; tray/notifications/overlay redacted | `desk/.../DeskApp.kt`, `DeskTray.kt`, `FocusOverlayWindow.kt`, `security/SecurityScreens.kt` | `DeskSecurityTest.lockedNotificationsCarryNoTitles`; composition gating is code review only (no Compose UI test harness in desk) | PARTIAL (visual OWNER-PENDING) |
| Windows credential unlock (CredUI + unpack + LogonUserW, buffers zeroed) | `desk/.../security/WindowsCredentialPrompt.kt` | `DeskSecurityTest.windowsUserNamesSplitForLogonUser`; state machine with a fake prompt (`AppLockTest.failedOrCancelledPromptStaysLocked`) | OWNER-PENDING (real dialog, see manual check) |
| Windows Hello via the same CredUI flow | same | none | NOT DONE (a PIN/Hello tile gives a credential LogonUserW can't check → "choose your Windows password") |
| "Require unlock" setting (default ON) + `--no-lock` | `DeskSecurity.kt` (`SecuritySettingsStore`), `Main.kt` | `DeskSecurityTest.deskSecurityMigratesADevProfileAndGatesUnlock`, `noLockFlagStartsUnlockedWithoutPersisting`, `AppLockTest.requireUnlockOffNeverLocksByItselfButLockNowWorks` | DONE |
| Sensitive (health/money) re-auth after 5 min | `AppLock.authorizeSensitive`, `shared/.../ui/SensitiveOpenGate.kt`, `TaskEditor.kt`, `VaultFlowModels.kt`, `VaultFlowRuntime.kt` (2 lines: `sensitivity = …`) | `AppLockTest.sensitiveItemsNeedFreshCredentialAfter5Min` | DONE (host). Note: nothing in the app can mark an item health/money yet, so this is dormant in practice |
| Settings → Security section | `security/SecurityScreens.kt` (`SecurityPanel`), `DeskApp.kt` Security tab | visual OWNER-PENDING | DONE (code) |
| 9b backup / restore drill on the raw-keyed DB (merge fix) | `shared/.../backup/DeskBackupService.kt` (`dbKey`), `desk/.../NightDesk.kt`, `Main.kt` | `DbKeyMigrationTest.nightBackupAndRestoreDrillWorkOnTheRawKeyedDb` | DONE |
| Desk selftest `--phase security` | `security/SecuritySelfTest.kt`, `DeskSelfTest.kt`, `scripts/test-all.ps1` | `DESK_SELFTEST_SECURITY=PASS` (9/9 checks) | DONE |
| Android FLAG_SECURE | `androidCore/.../MainActivity.kt` | none on host | DEVICE-PENDING |
| Android Keystore wrapping | none | none | NOT DONE (PARTIAL: needs a device) |

## Real numbers (this laptop, 2026-12-25, five other agents running)
- `DbKeyMigrationTest.rawKeyOpensMuchFasterThanThePassphraseKdf`: median connection open **206.1 ms** with the dev passphrase (KDF) vs **2.2 ms** with the raw key.
- `--selftest --phase security` (temp profile):
  - seed: 40 synthetic captures = **80 events, 263 rows**, 40 items;
  - migration (real DPAPI + backup + rekey + verify) took **935 ms**;
  - median open: **147.1 ms** with the dev passphrase vs **3.2 ms** with the raw key;
  - the second start (`ALREADY_MIGRATED`) took **19 ms**;
  - all 9 checks PASS.
- Desk GUI smoke on a fresh temp profile: `VF_SECURITY: db key raw 256-bit key (no KDF); migration FRESH_RAW_KEY in 175 ms`. The window came up; the lock screen was not inspected visually.
- Key blob: 294 bytes (DPAPI). Marker: 106 bytes.

## OWNER-PENDING manual check (real Windows Security dialog, about 2 minutes)
1. Run `.\gradlew.bat :desk:run --no-daemon --args="--profile C:\Temp\vf-h1-manual"`. Only the lock screen should show: no items, tray tooltip "VaultFlow · Locked". Click **Unlock**, then type a wrong password in the Windows Security dialog. It should say "Wrong password" and stay locked. Then use your real Windows password: VaultFlow unlocks.
2. In **Security**, check that the key reads "raw 256-bit key (no KDF)" and the protection "Windows DPAPI (CurrentUser)". Click **Lock now**: the lock screen returns. Unlock, then leave the app untouched for 15 minutes: it locks by itself.
3. Optional: press the command-bar hotkey while locked. The lock screen should come up, not the command bar. Delete `C:\Temp\vf-h1-manual` afterwards.

If you sign in only with a PIN or Windows Hello, choose "More choices → password" in the dialog. If you cannot unlock at all, start Desk with `--no-lock` or set `"requireUnlock":false` in `security.json`.

**First start on the real profile:** the next normal Desk start rekeys `%APPDATA%\VaultFlow\vaultflow.db` in place (backup, verify, then delete). Expect `VF_SECURITY: … migration MIGRATED in … ms` on the console and the matching status in the Security tab. If anything fails it stays on the dev key (`FAILED_KEPT_DEV`) and the DB is never deleted. The real profile was **not** touched by any test.

## Gaps (honest)
- **Android Keystore / StrongBox wrapping and the Android biometric/device-credential lock are not built.** The phone still uses the dev passphrase (in git history). This needs a device; next H1-Android step.
- **macOS Keychain:** not built. On non-Windows, Desk falls back to the dev passphrase and turns off the lock (no credential prompt exists there).
- ~~**Backup identity wrapping (age X25519, §2.4) is PARTIAL / not built.**~~ DONE in `docs/plans/security-residuals.md` (2026-12-25): `BackupIdentityStore` + `BackupIdentityDpapi`, one-time crash-safe migration of `backup-identity.txt`. (Original note: 9b's `<profile>/backup-identity.txt` was plaintext age-keygen format.)
- ~~**Voice (Slice 10) is not gated by the lock.**~~ DONE in `docs/plans/security-residuals.md` (2026-12-25): `VoiceSession(isLocked)` refuses to record / transcribe / commit / speak while locked, and `DeskVoice` drops any live run the moment `AppLock.state` leaves Unlocked; the hotkey push-to-talk thread is not started while locked.
- **9b interaction (fixed during the merge with main @908a4fa):** `DeskBackupService` opened the live DB with the dev passphrase in the URL, so after the H1 rekey the nightly backup would have failed.
  - It now takes `dbKey: () -> DbKey` (default: the dev passphrase, so 9b's tests are unchanged) and uses `SqlCipherKeys`, so the key is not in the URL.
  - `deskNightWiring(..., dbKey = security::databaseKey)` is wired in `Main.kt`.
  - Covered by `DbKeyMigrationTest.nightBackupAndRestoreDrillWorkOnTheRawKeyedDb`: rekey, `VACUUM INTO`, age encrypt, restore drill `ok`.
  - `NightSelfTest` still uses dev-key temp profiles.
- **Windows Hello / PIN unlock:** not supported. LogonUserW needs the password. A WinRT `UserConsentVerifier` route would add Hello but needs WinRT interop.
- **Lockout side effects:** each failed LogonUserW counts toward the Windows account-lockout policy and writes a 4625 audit event. A success writes 4624.
- **No lock on Windows session lock or sleep:** H1 locks on idle and on start only. `WTSRegisterSessionNotification` would add it.
- **Key in memory:** the key lives in JVM heap while the DB is open, in the driver's `Properties` (needed to open pooled connections). This is unavoidable with this driver.
- **Titles while locked:** the reminder engine still loads item titles to build notifications. They are replaced before reaching the tray, but they do pass through memory.
- **Phone harness:** with FLAG_SECURE, `adb exec-out screencap` evidence in `scripts/phone-test.ps1` will be black. `uiautomator dump` still works.
- **No Compose UI test:** there is no automated test that the locked composition contains no vault text. It is by construction only (`if (locked) LockScreen else …`).

## Hub files touched
- `desk/src/main/kotlin/com/vaultflow/desk/Main.kt`: composition root wiring (`DeskSecurity`, `openDatabase` key, activity listener, idle ticker).
- `desk/src/main/kotlin/com/vaultflow/desk/DeskApp.kt`: lock gating, Security tab, sensitive gate.
- `desk/src/main/kotlin/com/vaultflow/desk/DeskSelfTest.kt`: `--phase security` dispatch.
- `desk/src/main/kotlin/com/vaultflow/desk/DeskProfile.kt`: `defaultDir()` made internal, for the real-profile guard.
- `shared/src/commonMain/kotlin/com/vaultflow/shared/store/VaultFlowRuntime.kt`: 2 lines (`sensitivity` mapped into `ItemUiModel`).
- `shared/src/desktopMain/kotlin/com/vaultflow/shared/store/DesktopDbFactory.kt`: Properties key and `DbKey` overloads.
- `scripts/test-all.ps1`: security selftest row.
- `shared/src/desktopMain/kotlin/com/vaultflow/shared/backup/DeskBackupService.kt` and `desk/.../NightDesk.kt` (9b): injectable `dbKey`.
- `desk/build.gradle.kts`: `testImplementation(kotlin("test"))`. Same kotlin-test/junit artifacts already in `verification-metadata.xml`; no new dependency.
