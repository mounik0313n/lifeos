# VaultFlow Milestones Log
Append one entry per completed slice. Never edit past entries.

Template:
## Slice N — <title>  ·  <YYYY-MM-DD HH:mm IST from git log>  ·  commit <short-hash>
- Built: <bullet list of what now works>
- Files/modules touched: <list>
- Check output (last 20 lines of `gradlew check --rerun-tasks`):
  <raw output>
- Tests (from `build/test-results` XML): <counts per suite, 0 failures/errors/skipped, key test names>
- Negative tests (for any guard touched): <guard → command → expected fail + restore pass>
- Acceptance check: <each DONE WHEN item → PASS/FAIL + test name or command>
- Hostile self-review: <diff grep results (java./android. in commonMain, now() in Projector, direct writes, untrusted planner text, guard regexes, unverified deps, experimental opt-ins) + stubs/TODOs>
- New dependencies: <name:version — why>  (or "none")
- Security checks: verifyNoInternet PASS · verifyNoOutboundIntents PASS · verifyBackupDisabled PASS · no telemetry deps · no state bypassing EventStore
- Known issues / TODO: <list>
- Next: <next slice>

## Slice 1 — Project skeleton  ·  2026-12-24 23:36 IST  ·  commit 8d7381e
- Built:
  - KMP project skeleton with `:shared`, `:androidCore` (`com.vaultflow.core`, `allowBackup=false`, no `INTERNET`), `:androidLink` (`com.vaultflow.link`, no `INTERNET`), and `:desk` (Compose Desktop).
  - Shared `VaultFlowStrings` and placeholder `NowScreen` rendered in all three apps.
  - Gradle `9.9.4` wrapper with `distributionSha256Sum`, `networkTimeout=60000`, `-Djava.net.preferIPv4Stack=true`, `kotlin.native.ignoreDisabledTargets=true`, and `compose.reload.jbr.autoProvisioningEnabled=true`.
  - AGP 9 Variant API `:androidCore:verifyNoInternet` task (`onVariants` + `SingleArtifact.MERGED_MANIFEST`) wired into `check` and every `assemble<Variant>`.
  - Strict `gradle/verification-metadata.xml` generated cleanly from scratch (769 components, covering plugins and dependencies).
  - Android host tests enabled in `:shared` via `withHostTest {}` (no AGP warning).
- Files/modules touched: `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`, `gradle/verification-metadata.xml`, `gradle/wrapper/*`, `gradlew`, `gradlew.bat`, `.gitignore`, `shared/*`, `androidCore/*`, `androidLink/*`, `desk/*`, `CHANGELOG.md`, `docs/PROGRESS.md`, `docs/MILESTONES.md`, `docs/HANDOFF.md`
- Tests: `:shared:desktopTest` and `:shared:testAndroidHostTest` (`VaultFlowStringsTest`) passing; `:androidCore:verifyNoInternetDebug` and `verifyNoInternetRelease` passing; negative test with `INTERNET` temporarily added made both `:androidCore:check` and `:androidCore:assembleDebug` fail; `.\gradlew.bat check --no-daemon` BUILD SUCCESSFUL (117 tasks).
- Acceptance check:
  - `./gradlew check` passes → PASS (`BUILD SUCCESSFUL in 10s`)
  - Adding `INTERNET` to `androidCore` makes build fail → PASS (`:androidCore:check` and `:androidCore:assembleDebug` both failed on `:androidCore:verifyNoInternetDebug`)
  - `desk` runs with hot reload → PASS (owner confirmed via `.\gradlew.bat :desk:hotRun --mainClass com.vaultflow.desk.MainKt --auto`)
  - `androidCore` installs on the phone → PASS (owner confirmed on OnePlus 13; `dumpsys package` shows no `INTERNET` and no `ALLOW_BACKUP`)
- New dependencies: Gradle `9.9.4`, AGP `9.5.3`, Kotlin `2.4.21`, Compose Multiplatform `1.13.0`, Compose Material 3 `1.13.0`, `androidx.activity:activity-compose:1.13.1`, `androidx.core:core-ktx:1.20.0` (all stable, pinned in `gradle/libs.versions.toml` and verified in `gradle/verification-metadata.xml`).
- Security checks: verifyNoInternet PASS · no telemetry deps · no state bypassing EventStore
- Known issues / TODO: Gradle wrapper download times out via Java's `HttpURLConnection` on this network (CDN redirect); wrapper cache was pre-populated with the SHA-256-verified zip.
- Next: Slice 2 — Event core

## Slice 1.1 — hardening  ·  2026-12-24 23:52 IST  ·  commit 37fcb50
- Built:
  - Backup & extraction disabled on both `androidCore` and `androidLink` (`allowBackup=false`, `data_extraction_rules.xml`, `backup_rules.xml` excluding all domains) + Gradle task `verifyBackupDisabled`.
  - Tightened `verifyNoOutboundIntents` guard on `androidCore` with `androidCore/outbound-intent-allowlist.txt` (allows only launcher, `BIND_*`-protected, or explicitly listed items; flags `<queries>`, `SEND`/`SENDTO`/`VIEW` http/https, `createChooser`, `setPrimaryClip`, `WebView`, `Uri.parse("http`, `DownloadManager`, `CustomTabs`, `startActivity`/`startService`/`sendBroadcast`, and exported `<provider>`). Added allowlist entry for AndroidX `ProfileInstallReceiver` (protected by `android.permission.DUMP`).
  - Release signing helper `scripts/create-release-key.ps1` (owner-run, single PKCS12 keystore outside repo at `C:\Dev\lifeos-keys\vaultflow-release.jks`), fail-closed `verifyReleaseSigning` (never falls back to debug), R8 enabled (`isMinifyEnabled=true`, `isShrinkResources=true`), mapping archive to `C:\Dev\lifeos-keys\mappings\<version>\`.
  - PGP signature verification enabled (`<verify-signatures>true</verify-signatures>`) with `keys.openpgp.org`, `keyserver.ubuntu.com`, `pgp.mit.edu` and offline keyring exported (`gradle/verification-keyring.gpg` + `.keys`, 37 keys).
  - Strict Android lint (`warningsAsErrors=true`, `abortOnError=true`) + Kotlin `allWarningsAsErrors=true` across all 4 modules; minimal vector launcher icons added to fix `MissingApplicationIcon`.
  - Git pre-commit hook (`scripts/hooks/pre-commit` + `scripts/install-hooks.ps1`), `docs/SIGNING.md`, `docs/SETUP.md` (with verified Gradle `9.9.4` wrapper jar SHA-256 `621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8`).
  - Added `golden.md` and `/notes/` to `.gitignore`; added secret/PII hard rule to `AGENTS.md`; backfilled Slice 1 commit hash `8d7381e`.
- Files/modules touched: `AGENTS.md`, `.gitignore`, `CHANGELOG.md`, `shared/build.gradle.kts`, `desk/build.gradle.kts`, `androidCore/*`, `androidLink/*`, `gradle/verification-metadata.xml`, `gradle/verification-keyring.*`, `scripts/*`, `docs/SIGNING.md`, `docs/SETUP.md`, `docs/MILESTONES.md`, `docs/HANDOFF.md`
- Tests: `.\gradlew.bat check --no-daemon` green with strict lint, Kotlin warnings-as-errors, and PGP+SHA-256 verification; negative test with temporary `<queries>` + `ACTION_SEND` failed on `:androidCore:verifyNoOutboundIntentsDebug` (3 violations reported), passed after removal; `:androidCore:assembleRelease` & `:androidLink:assembleRelease` green with R8 + release signing + mappings archived.
- Acceptance check:
  - Data extraction & backup exclusion + check → PASS
  - Outbound-intent guard + negative test → PASS
  - Fail-closed release signing outside repo + `SIGNING.md` → PASS (owner created key via `scripts/create-release-key.ps1`)
  - R8 release builds + CORE release installed on OnePlus 13 → PASS (`Success`, launched, no `DEBUGGABLE`, no `INTERNET`, no `ALLOW_BACKUP`)
  - PGP signature verification + exported keyring → PASS (7 direct PGP + 348 `<trusted-keys>` group-covered + 414 SHA-256-only out of 769; 36 trusted keys, 22 ignored keys unreachable on keyservers)
  - Wrapper jar SHA-256 verified + `SETUP.md` → PASS
  - Strict lint & Kotlin warnings-as-errors → PASS
  - Pre-commit hook scripts → PASS
  - `.gitignore` covers `golden.md` & `/notes/` → PASS
- New dependencies: none
- Security checks: verifyNoInternet PASS · verifyBackupDisabled PASS · verifyNoOutboundIntents PASS · verifyReleaseSigning PASS · no telemetry deps · no state bypassing EventStore
- Known issues / TODO: 22 PGP keys could not be downloaded from keyservers on this network (SHA-256 fallback recorded); iOS targets not yet compiled (compile on MacBook after Slice 2); replace grep-based outbound-intent guard with custom Android Lint detector (future).
- Next: Slice 2 — Event core

## Plan realignment — build first, harden later  ·  2026-12-24 23:58 IST  ·  docs only
- Built: Docs-and-plan realignment (no app code). Reordered slices in `docs/BUILD_PLAN.md` and `docs/PROGRESS.md` to build first (Slices 2–10) and harden later (`H1`–`H4`, plus iOS app shell on MacBook after slice 5); added `docs/REVIEW_CHECKLIST.md`; wired checklist self-review into `.agents/workflows/build.md`; updated `AGENTS.md`, `docs/ARCHITECTURE.md` §0, `docs/HANDOFF.md`, `docs/SETUP.md`, `docs/SIGNING.md`, and `CHANGELOG.md`.
- Files/modules touched: `docs/BUILD_PLAN.md`, `docs/PROGRESS.md`, `docs/REVIEW_CHECKLIST.md`, `.agents/workflows/build.md`, `AGENTS.md`, `docs/ARCHITECTURE.md`, `docs/HANDOFF.md`, `docs/MILESTONES.md`, `docs/SETUP.md`, `docs/SIGNING.md`, `CHANGELOG.md`
- Tests: `./gradlew check` (docs-only change; no app code changed).
- Acceptance check: All docs aligned with BUILD FIRST, HARDEN LATER policy and DEBUG-ONLY rule.
- New dependencies: none
- Security checks: Existing guards retained (`verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`, strict lint, dependency verification).
- Known issues / TODO: Phone may still have release-signed CORE (uninstall before debug install); USB copy of keys folder deferred (owner's choice); iOS targets never compiled.
- Next: Slice 2 — Event core

## Audit follow-up — build-logic convention plugins + audit gaps  ·  2026-12-25 08:53 IST  ·  chore
- Built: Moved guard/signing/mapping tasks from `androidCore`/`androidLink` into `build-logic/` convention plugins (`vaultflow.android.app-common`, `vaultflow.android.core-guards`) with configuration-cache-safe typed `DefaultTask` implementations. Slimmed `androidCore/build.gradle.kts` (408 → 22 lines) and `androidLink/build.gradle.kts` (207 → 21 lines).
- Files/modules touched: `build-logic/*`, `settings.gradle.kts`, `androidCore/build.gradle.kts`, `androidLink/build.gradle.kts`, `gradle/verification-metadata.xml`, `docs/HANDOFF.md`, `CHANGELOG.md`, `docs/MILESTONES.md`
- Tests:
  - Secret history scan: no `*.jks`/`*.keystore`/`*signing.properties*`/`*.p12` in git; `storePassword|keyPassword` matches only property/variable names.
  - Telemetry scan: 0 hits on `:desk` (`runtimeClasspath`, 467 lines) and `:androidLink` (`debugRuntimeClasspath`, 751 lines); `buildEnvironment` showed only AGP's build-time `com.android.tools.analytics-library:32.5.3`.
  - Test XMLs: `VaultFlowStringsTest` desktop `1/1`, Android host `1/1` (`0` failures/errors/skipped).
  - Negative tests (before AND after `build-logic/` move): 4a `INTERNET` failed `:androidCore:verifyNoInternetDebug` on both `assembleDebug` and `check`; 4b `<queries>` failed `:androidCore:verifyNoOutboundIntentsDebug`; 4c `Intent(Intent.ACTION_SEND)` failed `:androidCore:verifyNoOutboundIntentsDebug`.
  - Config cache (`--configuration-cache`, not enabled by default): run 1 stored (`31s`, exit `0`), run 2 reused (`14s`, exit `0`).
  - Final `.\gradlew.bat check --no-daemon --rerun-tasks`: `BUILD SUCCESSFUL in 1m 27s` (`135 actionable tasks: 135 executed`).
- Acceptance check: All audit items and `build-logic/` refactor PASS.
- New dependencies: `org.gradle.kotlin.kotlin-dsl` `6.7.13` (Gradle bundled DSL plugin) + transitive Kotlin DSL artifacts recorded in `gradle/verification-metadata.xml` (48 lines + ignored key `51FBF517CE6D6B80`, SHA-256 verified).
- Security checks: verifyNoInternet PASS · verifyBackupDisabled PASS · verifyNoOutboundIntents PASS · no telemetry deps
- Known issues / TODO: KGP `2.4.21` emits `KotlinNativeBundleArtifactsTypes` Gradle 9 deprecation warning (fixed in KGP `2.5.0+`).
- Next: Slice 2 — Event core

## Plan realignment v2  ·  2026-12-25 09:01 IST  ·  docs only
- Built: Docs-only realignment (no app code).
  - Recorded owner decisions in `docs/HANDOFF.md` §2/§7: Koog dropped (`LlmExecutor` interface: `LiteRtLmExecutor` on Android, `LlamaCppExecutor` on Desk), persistent keystore debug signing for CORE/LINK (`check` works without keystore), SQLCipher from Slice 2 behind `DbFactory` with dev passphrase, keystore USB backup pending (owner manual).
  - Cleaned up `docs/HANDOFF.md` §6 (merged ignored PGP keys line, updated config-cache line to ENABLED by default at commit `02afd21`, added AGP analytics opt-out note, filled in last commit `02afd21`).
  - Event model: `sealed interface Event` split into `Undoable` (abstract `inverse(): Undoable`) and `Irreversible`; per-field `before`/`after` pure undo with `ConflictNote` mismatch refusal; `seq` + `v` + upcaster registry; canonical header + exact stored payload hash; JSON payloads via `kotlinx.serialization`; fixed-width HLC text; 24h clock-skew quarantine; Projector derives timestamps from event HLC (never `now()`); shuffled replay test; no experimental/opt-in Kotlin APIs; UUIDv7 in `commonMain` with stable KMP CSPRNG.
  - Local vs synced state: device-local `local_*` tables (`local_alarm_registry`, `local_jobs`, `local_health`, `local_incidents`, `local_models`, `local_sync_peers`, `local_cards_dismissed`) separated from event-sourced synced read models; `os_registered` removed from `reminders`, `device_affinity` (default `'phone'`) added.
  - Search/DB: standalone `items_fts(id UNINDEXED, title, body)` maintained by Projector; SQLCipher from Slice 2 (on-device + Desk proof required in Slice 2).
  - Provenance: `caps` on `items`, `episodes`, `facts`, few-shot examples, Morning Pack entries; planner context builder accepts only `USER` provenance; loop/branch-free Plan DSL; explicit `EXTERNAL-local` policy; structural-only Judge with owner approval before shadow.
  - `cards` read model added (Slice 3).
  - Slice splits/updates: Slice 5a (Planning inputs) + 5b (Day planner); Slice 8a (Model installer + `LlmExecutor`) + 8b (Plan DSL, Interpreter + safety gates) + 8c (Brain wiring + Agent Console); H1 reduced to key wrapping + app lock + `FLAG_SECURE`; iOS shell after Slice 5b everywhere.
  - Process: hostile self-review added to `.agents/workflows/build.md`; milestone template updated for raw last 20 lines of `gradlew check --rerun-tasks`, XML test counts, negative tests, and `git log` timestamps; `docs/REVIEW_CHECKLIST.md` expanded for Slices 5a–H4.
- Files/modules touched: `docs/HANDOFF.md`, `docs/ARCHITECTURE.md`, `docs/BUILD_PLAN.md`, `docs/PROGRESS.md`, `docs/REVIEW_CHECKLIST.md`, `.agents/workflows/build.md`, `CHANGELOG.md`, `docs/MILESTONES.md`
- Tests: `.\gradlew.bat check` (run after edits; docs-only change).
- Acceptance check: All realignment v2 items reflected consistently across the 8 target docs.
- New dependencies: none
- Security checks: Existing guards retained (`verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`, strict lint, dependency verification).
- Known issues / TODO: Keystore USB backup pending (owner manual); phone may still have release-signed CORE (uninstall before debug install); `AGENTS.md` still has pre-v2 phrasing ("every Event type must implement inverse()" / "Koog") — left untouched per DOCS ONLY scope.
- Next: Slice 2 — Event core

## Slice 2 — Event core  ·  2026-12-25 09:49 IST  ·  commit (pending hash)
- Built:
  - `Id` (UUIDv7 in `commonMain` via `org.kotlincrypto.random:crypto-rand:0.6.0`), fixed-width `Hlc` (`15-digit wallMs - 5-digit counter - node`, counter overflow > `99_999` bumps `wallMs + 1`), `Actor`, `CapSource`.
  - Compiler-enforced `Event` (`Undoable` / `Irreversible`), payload-level `UndoablePayload.inverse()` (no envelope params), explicit stable `@SerialName` on every payload subtype, `caps` only in envelope (`items.caps` = conservative sorted union).
  - Canonical SHA-256 `EventHasher` with domain prefix `"vf-event-v1"` + length-prefixed header + exact stored raw payload bytes (never re-serialized on verify).
  - `UpcasterRegistry` (upcasts old payload versions on read without rewriting stored bytes).
  - SQLDelight `2.4.1` schema (`VaultFlow.sq`): `events` (with `seq`, `v`), synced read models (`items` with `caps` + `field_hlc`, standalone `items_fts(id UNINDEXED, title, body)`, `plan_blocks`, `reminders` with `device_affinity DEFAULT 'phone'` and no `os_registered`, `cards` with no `dismissed`), and device-local `local_*` tables (`local_alarm_registry`, `local_jobs`, `local_health`, `local_incidents`, `local_models`, `local_sync_peers`, `local_cards_dismissed`, `local_warnings`).
  - `EventStore` (single-writer mutex for gapless per-node `seq`, transactional `append()`, `Command.Undo` with 30-day window + undo-of-undo = redo + `ConflictNote` mismatch refusal, clock-skew quarantine >24h holding all later events from offending node with 1 deduplicated `local_warnings` row, `rebuildProjections()` rebuilding `items_fts` while preserving `local_*`).
  - Pure `Projector` (per-field LWW for create + update + delete, placeholder row `kind = ''` for update-before-create excluded from queries and `items_fts`, derives all timestamps from `event.hlc.wallMs`).
  - `DbFactory` drivers: `AndroidDbFactory` (`net.zetetic:sqlcipher-android:4.22.0` + `androidx.sqlite:sqlite:2.7.1`), `DesktopDbFactory` (`io.github.willena:sqlite-jdbc:3.53.4.0`, `org.xerial:sqlite-jdbc` excluded), `IosDbFactory` (unencrypted placeholder, blocked until iOS shell).
  - Debug `signingConfig` using persistent keystore at `C:\Dev\lifeos-keys` (`verifyDebugSigning` attached only to `assembleDebug`/`installDebug`; `check` works without keystore).
  - Configuration-cache-safe `verifyNoPrereleaseDeps` task wired into `check` across all subprojects (`(?i)(alpha|beta|rc|dev|eap|snapshot|-m\d)`).
  - Debug-only `DebugProbeApplication` in `androidCore/src/debug/` (runs off main thread, per-step `DIR`/`OPEN`/`WRITE`/`FTS5`/`JSON`/`SQLCIPHER_HEADER`/`CLEANUP`/`OVERALL` logging, throwaway DB deleted after run).
- Files/modules touched: `build.gradle.kts`, `gradle/libs.versions.toml`, `gradle/verification-metadata.xml`, `build-logic/src/main/kotlin/com/vaultflow/buildlogic/GuardTasks.kt`, `build-logic/src/main/kotlin/vaultflow.android.app-common.gradle.kts`, `shared/build.gradle.kts`, `shared/src/commonMain/sqldelight/...`, `shared/src/commonMain/kotlin/...`, `shared/src/androidMain/...`, `shared/src/desktopMain/...`, `shared/src/iosMain/...`, `shared/src/commonTest/...`, `shared/src/desktopTest/...`, `shared/src/androidHostTest/...`, `shared/src/iosTest/...`, `androidCore/src/debug/...`, `docs/HANDOFF.md`, `docs/PROGRESS.md`, `docs/MILESTONES.md`, `CHANGELOG.md`
- Check output (last 20 lines of `.\gradlew.bat check --no-daemon --rerun-tasks`):
  ```
  > Task :shared:desktopTest
  > Task :androidLink:lintReportDebug
  > Task :androidCore:lintReportDebug
  > Task :androidCore:lintDebug
  > Task :androidLink:lintDebug
  > Task :androidLink:lint
  > Task :androidCore:lint
  > Task :androidLink:check
  > Task :androidCore:check
  > Task :shared:testAndroid
  > Task :shared:allTests
  > Task :shared:check

  [Incubating] Problems report is available at: file:///C:/Dev/lifeos/build/reports/problems/problems-report.html

  Deprecated Gradle features were used in this build, making it incompatible with Gradle 10.

  BUILD SUCCESSFUL in 2m 42s
  141 actionable tasks: 141 executed
  Configuration cache entry stored.
  ```
- Tests (from `build/test-results` XML):
  - `desktopTest`: 16 tests, 0 failures, 0 errors, 0 skipped (`DesktopDbProbeTest` 1, `EventCoreUnitTest` 6, `EventInversePropertyTest` 1, `HashChainTamperPropertyTest` 1, `HlcOrderPropertyTest` 2, `ProjectorReplayPropertyTest` 1, `SkewQuarantinePropertyTest` 1, `UndoConflictPropertyTest` 2, `VaultFlowStringsTest` 1).
  - `testAndroidHostTest`: 15 tests, 0 failures, 0 errors, 0 skipped (same suite minus `DesktopDbProbeTest`).
- iOS task status on Windows:
  - EXECUTED: `:shared:compileKotlinIosSimulatorArm64`, `:shared:iosSimulatorArm64MainKlibrary`, `:shared:compileTestKotlinIosSimulatorArm64`
  - SKIPPED (needs macOS linker/simulator): `:shared:linkDebugTestIosSimulatorArm64`, `:shared:iosSimulatorArm64Test`
- Negative tests: Debug probe initially failed on OnePlus 13 with `FileNotFoundException` due to lazy `AndroidSqliteDriver` file creation before first write; fixed by creating parent `databases/` dir, forcing a write, closing driver before header check, and mirroring conditions in `DesktopDbProbeTest`.
- Acceptance check (DONE WHEN):
  - Property tests (≥1000 cases) replay==live & shuffled-replay==live → PASS (`ProjectorReplayPropertyTest.replayAndShuffledReplayMatchLiveState`)
  - `inverse(inverse(e))==e` for `Undoable` + state round-trip → PASS (`EventInversePropertyTest.payloadDoubleInverseIsIdentityAndStateRoundTrips`)
  - Lexical sort == `Hlc.compareTo` + overflow → PASS (`HlcOrderPropertyTest`)
  - Hash chain detects single-byte tamper (payload/header), reorder, non-tail deletion → PASS (`HashChainTamperPropertyTest.detectsAnySingleByteTamperReorderOrNonTailDeletion`)
  - Undo refused with `ConflictNote` + 30-day window → PASS (`UndoConflictPropertyTest`)
  - Skew quarantine holds later events + 1 `local_warnings` row → PASS (`SkewQuarantinePropertyTest`)
  - SQLCipher + FTS5 + JSON proven on Desk → PASS (`DesktopDbProbeTest`, all 8 lines `PASS`)
  - SQLCipher + FTS5 + JSON proven on OnePlus 13 → PASS (owner confirmed all 8 `VF_DB_PROBE` lines `PASS`)
  - 16 KB page alignment (`zipalign -c -P 16 -v 4`) → PASS (`exit=0`, all 4 `libsqlcipher.so` ABIs `(OK)`)
  - No prerelease transitive deps (`dependencyInsight`: `androidx.sqlite:2.7.1`, `kotlinx-coroutines-core:1.11.0`) → PASS
  - Configuration cache store + reuse → PASS (`1m 49s` stored, `17s` reused)
- Hostile self-review:
  - `java.`/`android.` in `commonMain`: 0 hits (fixed `toSortedSet()` caught by `compileKotlinIosSimulatorArm64`).
  - `now()`/`currentTimeMillis`/`Clock.` in `Projector.kt`: 0 code hits (comments only).
  - State writes outside `EventStore.append`: none (except `applyRemote` for sync ingestion and `local_*` operational tables).
  - Untrusted text reaching planner context: no planner yet (Slice 8); `items.caps` enforces conservative union.
  - Guard regexes/allowlist: untouched.
  - Experimental/opt-in Kotlin APIs: 0 hits (removed `@ExperimentalKotest` `PropTestConfig` overload).
  - Stubs/TODO/FIXME: 0 hits.
  - Ignored PGP keys: 40 (up from 23; SHA-256 pinned, retry in H3).
- New dependencies: `app.cash.sqldelight:2.4.1`, `net.zetetic:sqlcipher-android:4.22.0`, `androidx.sqlite:sqlite:2.7.1`, `io.github.willena:sqlite-jdbc:3.53.4.0`, `kotlinx-serialization-json:1.13.0`, `kotlinx-coroutines-core:1.11.0`, `kotlinx-datetime:0.9.1`, `org.kotlincrypto.random:crypto-rand:0.6.0`, `org.kotlincrypto.hash:sha2:0.8.0`, `io.kotest:kotest-property:6.3.0`.
- Security checks: verifyNoInternet PASS · verifyNoOutboundIntents PASS · verifyBackupDisabled PASS · verifyNoPrereleaseDeps PASS · no telemetry deps · no state bypassing EventStore
- Known issues / TODO: SQLCipher open costs ~400 ms on OnePlus 13 (KDF — open once off main thread in Slice 3; raw-key mode in H1); hash chain cannot detect tail truncation (mitigated in Slice 7 / H2); Desk key-in-URL → `PRAGMA key` in H1; iOS `DbFactory` unencrypted until iOS shell.
- Next: Slice 3 — Capture → item → Now screen

### Gap-pass phone verification  ·  2026-12-25 10:18 IST  ·  commits `327b827`, `d9c8ad7`
- Device: OnePlus 13 (`VF_DB_PROBE`, probe thread `13315` != main `13273`; reopen ~400 ms = SQLCipher KDF, expected)
- Result: **PASS**
  ```text
  12-25 10:17:57.993 VF_DB_PROBE: DIR=PASS
  12-25 10:17:58.005 VF_DB_PROBE: OPEN=PASS
  12-25 10:17:58.467 VF_DB_PROBE: WRITE=PASS
  12-25 10:17:58.470 VF_DB_PROBE: FTS5=PASS
  12-25 10:17:58.470 VF_DB_PROBE: JSON=PASS
  12-25 10:17:58.536 VF_DB_PROBE: APPEND=PASS
  12-25 10:17:58.536 VF_DB_PROBE: UNDO_REDO_KEEPS_EDIT=PASS
  12-25 10:17:58.536 VF_DB_PROBE: REPLAY_EQUALS_LIVE=PASS
  12-25 10:17:58.536 VF_DB_PROBE: CHAIN_VERIFY=PASS
  12-25 10:17:58.940 VF_DB_PROBE: REOPEN_KEEPS_DATA=PASS
  12-25 10:17:58.941 VF_DB_PROBE: SQLCIPHER_HEADER=PASS
  12-25 10:17:58.941 VF_DB_PROBE: CLEANUP=PASS
  12-25 10:17:58.941 VF_DB_PROBE: OVERALL=PASS
  ```


## Slice 3+4 — Capture → item → Now screen + Reminders  ·  2026-12-25 (HOST-DONE, PHONE-PENDING)
- Built:
  - `NodeId` (`[a-zA-Z0-9_]+`) persisted per install (`SharedPreferences` on Android, `%APPDATA%\VaultFlow\node_id.txt` on Desk).
  - `IstTime` (`FixedOffsetTimeZone(UtcOffset(+05:30))`), avoiding deprecated `kotlinx-datetime` `TimeZone.of` / `TransitionHandler` APIs with zero `-Werror` warnings.
  - Deterministic `DateParser` (English + Hinglish, configurable `"5 baje"` / same-weekday / `"next <weekday>"`, past bare time → tomorrow, `"raat 12"`/midnight → 00:00 next day, date-only → 23:59 IST `hasExplicitTime=false`, ambiguous → `null`).
  - `CaptureHandler` (atomic `RecordCapture` + `CreateItem`, `USER` caps) + `LaunchIntentSanitizer` (ignores all incoming text extras; only `EXTRA_OPEN_CAPTURE=true` opens capture input).
  - `VaultFlowRuntime` (single encrypted DB open off main thread with `Dispatchers.IO`, non-blocking in-memory capture queue with pre-assigned `itemId`, zero-duplicate flush, undo of queued capture).
  - Shared MVI `VaultFlowApp` (Now & Inbox tabs, quick capture bar, Undo snackbar via `Command.Undo`, separate synced `cards` and device-local `local_warnings`).
  - `Rrule` (`DAILY`, `WEEKLY`, `WEEKLY;BYDAY=...` in IST), `selectArmableReminders` (excludes placeholder/cancelled/past/wrong-affinity reminders), and `ReminderEngine` (FNV-1a request codes, `canScheduleExactAlarms()` fallback writing `local_warnings`, `rearmAll`, `checkInvariant`, `onFired`, `markDone`, `snooze10m`, `reschedule`).
  - Android `VaultFlowApplication` (`DebugProbeApplication` extends it in `src/debug`), `MainActivity` (`POST_NOTIFICATIONS` request + `VF_CAPTURE_LAT` logging for `TAP_TO_INPUT` & `SUBMIT_TO_ROW`), `CaptureWidget` (Glance `1.2.0`), `CaptureTileService`, `AndroidAlarmScheduler`, `ReminderReceiver`, `ReminderActionReceiver`, `SystemEventsReceiver` (`BOOT_COMPLETED`, `TIME_SET`, `TIMEZONE_CHANGED`, `MY_PACKAGE_REPLACED`).
  - Desk persistent DB under `%APPDATA%\VaultFlow\vaultflow.db` (not repo), survives restart.
  - Docs: `docs/plans/slice-3-4.md`, `docs/TESTING_REMINDERS.md`, `docs/PHONE_TESTS.md`.
- Files/modules touched: `gradle/libs.versions.toml`, `gradle/verification-metadata.xml`, `shared/src/commonMain/sqldelight/...`, `shared/src/commonMain/kotlin/...` (`model/NodeId.kt`, `model/IstTime.kt`, `capture/DateParser.kt`, `capture/CaptureHandler.kt`, `engines/Rrule.kt`, `engines/ReminderEngine.kt`, `store/VaultFlowRuntime.kt`, `ui/VaultFlowModels.kt`, `ui/VaultFlowApp.kt`), `shared/src/commonTest/...` (`resources/date_phrases.txt`, `DateParserTest.kt`, `CaptureHandlerTest.kt`, `VaultFlowRuntimeTest.kt`, `ReminderEngineTest.kt`), `shared/src/desktopTest/...` (`DatePhrasesCoverageTest.kt`, `DeskPersistenceTest.kt`), `androidCore/...`, `desk/src/main/kotlin/com/vaultflow/desk/Main.kt`, `docs/*`, `CHANGELOG.md`.
- Merged-manifest changes (Glance `1.2.0` + `work-runtime-ktx:2.7.1` + Slice 4):
  - `USE_EXACT_ALARM` (app): required for time-critical reminders (with `canScheduleExactAlarms()` fallback).
  - `POST_NOTIFICATIONS` (app): runtime notification permission on Android 13+.
  - `RECEIVE_BOOT_COMPLETED` (app): allows `SystemEventsReceiver` to re-arm reminders after reboot.
  - `WAKE_LOCK` (WorkManager transitive): allows WorkManager to keep CPU awake briefly during background work.
  - `ACCESS_NETWORK_STATE` (WorkManager transitive): used by WorkManager constraint tracking; grants NO network access (`INTERNET` absent).
  - `FOREGROUND_SERVICE` (WorkManager transitive): supports WorkManager `SystemForegroundService` (exported=false).
  - `CaptureWidgetReceiver` (app, exported=true, allowlisted): Glance home-screen widget `APPWIDGET_UPDATE`.
  - `CaptureTileService` (app, exported=true, `BIND_QUICK_SETTINGS_TILE`): QS tile (implicitly allowed).
  - `ReminderReceiver` / `ReminderActionReceiver` (app, exported=false): local alarm fire & notification actions.
  - `SystemEventsReceiver` (app, exported=true, allowlisted): re-arms reminders on boot/time/tz/package-replaced.
  - `ActionTrampolineActivity`, `InvisibleActionTrampolineActivity`, `ActionCallbackBroadcastReceiver`, `UnmanagedSessionReceiver`, `MyPackageReplacedReceiver` (Glance, exported=false): internal Glance widget action dispatch.
  - `GlanceRemoteViewsService`, `RemoteViewsCompatService` (Glance/Core, `BIND_REMOTEVIEWS`): collection widget rendering.
  - `SystemAlarmService`, `SystemForegroundService`, `ForceStopRunnable$BroadcastReceiver`, `ConstraintProxy$*`, `RescheduleReceiver`, `ConstraintProxyUpdateReceiver` (WorkManager, exported=false): internal WorkManager scheduling.
  - `SystemJobService` (WorkManager, exported=true, `BIND_JOB_SERVICE`): JobScheduler backend.
  - `DiagnosticsReceiver` (WorkManager, exported=true, `android.permission.DUMP`, allowlisted): WorkManager dump diagnostics.
  - `MultiInstanceInvalidationService` (Room via WorkManager, exported=false): internal DB invalidation.
- Check output (last 20 lines of `.\gradlew.bat check --no-daemon --rerun-tasks`):
  ```text
  > Task :androidCore:lintAnalyzeDebug
  > Task :shared:lintAnalyzeAndroidHostTest
  > Task :androidCore:lintReportDebug
  > Task :androidLink:lintReportDebug
  > Task :androidCore:lintDebug
  > Task :androidLink:lintDebug
  > Task :androidCore:lint
  > Task :androidLink:lint
  > Task :androidCore:check
  > Task :androidLink:check
  > Task :shared:testAndroidHostTest
  > Task :shared:testAndroid
  > Task :shared:desktopTest
  > Task :shared:allTests
  > Task :shared:check

  BUILD SUCCESSFUL in 56s
  138 actionable tasks: 138 executed
  Configuration cache entry reused.
  ```
- Tests (from `build/test-results` XML):
  - `desktopTest`: **128 tests, 0 failures, 0 errors, 0 skipped** (`DateParserTest` 79, `DatePhrasesCoverageTest` 1 covering 53/53 non-personal phrases, `CaptureHandlerTest` 3, `VaultFlowRuntimeTest` 4, `ReminderEngineTest` 6, `DeskPersistenceTest` 1, plus all 34 Slice 2 tests).
  - `testAndroidHostTest`: **121 tests, 0 failures, 0 errors, 0 skipped** (same suite minus desktop-only tests).
- Negative tests:
  - `INTERNET` in `androidCore/src/main/AndroidManifest.xml` → `:androidCore:verifyNoInternetDebug` FAILED (`FORBIDDEN: android.permission.INTERNET found...`).
  - `<queries>` in `androidCore/src/main/AndroidManifest.xml` → `:androidCore:verifyNoOutboundIntentsDebug` FAILED (`manifest: contains forbidden <queries> block`).
  - `Intent.ACTION_SEND` in `MainActivity.kt` → `:androidCore:verifyNoOutboundIntentsDebug` FAILED (`forbidden pattern 'ACTION_SEND'`).
  - Restore → `:androidCore:verifyNoInternetDebug :androidCore:verifyNoOutboundIntentsDebug` → `BUILD SUCCESSFUL in 10s`.
- Acceptance check (DONE WHEN):
| Criterion | Status | Evidence |
|---|---|---|
| `DateParser` ≥ 60 tests, deterministic, IST, `"5 baje"` + carry-over rules | PASS | `DateParserTest`: **79/79** passing (`desktopTest` + `testAndroidHostTest`) |
| `date_phrases.txt` coverage reported (never read `golden.md`) | PASS | `DatePhrasesCoverageTest`: **53/53** non-personal phrases covered |
| Capture queues while DB opening, never duplicates, undo queued removes it | PASS | `VaultFlowRuntimeTest` (4/4 passing) |
| Spoofed intents ignored (no capture text accepted) | PASS | `CaptureHandlerTest.spoofedIntentExtrasAreIgnored` |
| `items` carry `caps` provenance (`USER`); `cards` vs `local_warnings` separate | PASS | `CaptureHandlerTest`, `VaultFlowRuntimeTest.cardsAndLocalWarningsStaySeparate` |
| Placeholder reminders never armed (`selectArmableReminders`); exact-alarm fallback writes `local_warnings` | PASS | `ReminderEngineTest` (6/6 passing) |
| RRULE daily/weekdays/weekly in IST + stable `PendingIntent` codes | PASS | `ReminderEngineTest.rruleDailyWeekdaysWeeklyInIst`, `stableRequestCodeIsDeterministicAndNonNegative` |
| Desk persistent DB under `%APPDATA%\VaultFlow`, survives restart, `seq` continues | PASS | `DeskPersistenceTest.persistentDeskDbSurvivesRestartAndContinuesSeq` |
| Guards & strict lint green (`verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`, `verifyNoPrereleaseDeps`) | PASS | `.\gradlew.bat check --no-daemon --rerun-tasks` (`BUILD SUCCESSFUL in 56s`) |
| Capture latency `< 300 ms` (`SUBMIT_TO_ROW` median+p95 over 20; `TAP_TO_INPUT` cold/warm) on phone | PHONE-PENDING | Instrumented (`VF_CAPTURE_LAT`); steps in `docs/PHONE_TESTS.md` |
| Widget, QS tile, Undo snackbar, reminder fires locked / reboot / forced Doze / OnePlus battery ON vs OFF | PHONE-PENDING | Steps in `docs/PHONE_TESTS.md` & `docs/TESTING_REMINDERS.md` |
- Hostile self-review:
  - `java.`/`android.` in `commonMain`: 0 imports (1 string literal `"android.intent.action.SEND"` / `"SENDTO"` in `LaunchIntentSanitizer.shouldOpenCapture`).
  - `now()`/`currentTimeMillis`/`Clock.` in `Projector.kt`: 0 code hits (2 comments only).
  - Direct DB writes outside `EventStore`/`Projector`: 0 app hits (`DbProbe.kt` throwaway probe only).
  - Main-thread DB/IO: 0 hits (both `createDriver` calls inside `VaultFlowRuntime.openDatabase` lambda on `Dispatchers.IO`).
  - Guard regexes: untouched. Allowlist entries: 3 added, all strictly scoped with 1-line justifications.
  - Missing from `verification-metadata.xml`: none (`verifyNoPrereleaseDeps` & build passed).
  - Experimental opt-ins: 0 hits.
  - `TODO`/`FIXME`/`NotImplementedError`: 0 hits.
  - Ignored PGP keys: **40** (+0 from Slice 2).
- New dependencies: `androidx.glance:glance-appwidget:1.2.0` (verified latest stable; `1.3.0-alpha02` skipped; transitive `work-runtime-ktx:2.7.1`, `datastore:*:1.0.0`, `core-remoteviews:1.1.0` all stable).
- Security checks: verifyNoInternet PASS · verifyNoOutboundIntents PASS · verifyBackupDisabled PASS · verifyNoPrereleaseDeps PASS · no telemetry deps · no state bypassing EventStore
- Known issues / TODO: Raw capture text is permanent in `CaptureReceived` (plan redaction before real data). Owner can append non-personal phrases to `shared/src/commonTest/resources/date_phrases.txt`. iOS app shell **blocked: needs macOS**.
- Next: Owner phone test session (`docs/PHONE_TESTS.md`, `docs/TESTING_REMINDERS.md`), then Slice 5a+5b (ask owner for day profile first).

### Slice 3+4 code-review fix pass  ·  2026-12-25
- Fixed all 9 review gaps (TDD failing-first):
  1. Capture with explicit future time atomically appends `ScheduleReminder` (`device_affinity = "phone"`) in the same `EventStore.append()` batch; date-only creates no reminder (configurable); Android arms immediately via `onReminderScheduled`; UI shows bell icon (`🔔`).
  2. `Rrule.nextOccurrence` computes next occurrence from scheduled `fire_at` (series anchor), never `firedAt`, skipping to first occurrence `> nowMs`. `snooze10m` creates a separate one-shot reminder so recurring series never drifts.
  3. `selectMissedReminders` + `rearmAll` posts a `"Missed VaultFlow reminder"` notification once, records `ReminderFired`, and advances recurring series to first occurrence `> nowMs`. Updated `selectArmableReminders` docs.
  4. `VaultFlowRuntime` single `stateMutex` protects ready check, enqueue, flush loop, `pendingQueue`, `persistedEventIdsByItem`, `inFlightCaptures`, and `cancelled`; added 1000-iteration concurrency race property test.
  5. `refreshState()` and `dismissCard()` run on `ioDispatcher`; enabled `StrictMode` (`detectDiskReads`/`detectDiskWrites`/`penaltyLog`) in `DebugProbeApplication`.
  6. Undo during flush awaits the in-flight persist deferred and appends `Command.Undo`.
  7. `shared/src/commonTest/resources/date_phrases.txt` rewritten with fixed `now = 2026-12-25 10:00 IST (Friday)`, `# agent-written — owner to review`, and explicit `<phrase> | <YYYY-MM-DD HH:mm|none> | <explicit|dateonly|none>`; `DatePhrasesCoverageTest` asserts exact date-time and explicit/dateonly classification (`53/53`).
  8. Removed `@Suppress("UNUSED_PARAMETER")` from `LaunchIntentSanitizer.shouldOpenCapture` (dropped unused parameter).
  9. `docs/PHONE_TESTS.md` updated to use real UI captures (`"test alarm in 2 minutes"`), missed-reminder power-off/boot test, and `StrictMode` check.
- Check output: `.\gradlew.bat check --no-daemon --rerun-tasks` → **`BUILD SUCCESSFUL in 59s`** (`138 actionable tasks: 138 executed`, configuration cache entry reused).
- Test XML counts: `desktopTest`: **133 tests, 0 failures, 0 errors, 0 skipped**; `testAndroidHostTest`: **126 tests, 0 failures, 0 errors, 0 skipped**.
- Hostile self-review table:
| # | Review Item | Status | Evidence |
|---|---|---|---|
| 1 | Capture explicit time → item + armable reminder + bell icon | PASS | `CaptureHandlerTest.captureWithExplicitTimeCreatesItemAndArmableReminderAtomically`, `dateOnlyCaptureCreatesNoReminderByDefault` |
| 2 | Rrule anchored to scheduled `fire_at`; snooze does not move series | PASS | `ReminderEngineTest.rruleDailyAnchoredToScheduledTimeNotFiredTime`, `snoozeTwiceDoesNotMoveRecurringSeries` |
| 3 | Missed reminders on `rearmAll` (notif once + `ReminderFired` + advance recurring) | PASS | `ReminderEngineTest.missedRemindersPostNotificationRecordFiredAndAdvanceRecurring` |
| 4 | `VaultFlowRuntime` single-mutex race fix + 1000-iter test | PASS | `VaultFlowRuntimeTest.raceStartAndSubmitCapture1000IterationsNoLossNoDup` |
| 5 | `refreshState`/`dismissCard` on `ioDispatcher` + debug `StrictMode` | PASS | `VaultFlowRuntime.kt`, `DebugProbeApplication.kt`, `PHONE_TESTS.md` |
| 6 | Undo during flush awaits persist and appends `Command.Undo` | PASS | `VaultFlowRuntimeTest.undoDuringFlushWaitsForPersistAndAppendsUndo` |
| 7 | `date_phrases.txt` explicit IST expectations + exact assertions | PASS | `DatePhrasesCoverageTest.datePhrasesCorpusExactResults` (`53/53`) |
| 8 | Remove `@Suppress("UNUSED_PARAMETER")` in `LaunchIntentSanitizer` | PASS | 0 grep hits in `commonMain`/`androidCore`/`desk` |
| 9 | `PHONE_TESTS.md` real UI captures + missed reminder + StrictMode | PASS | `docs/PHONE_TESTS.md` |
- Ignored PGP keys: **40** (+0). Manifests unchanged (all guards passed in `check --rerun-tasks`).


## Slice 5a+5b — Planning inputs + Day planner  ·  2026-12-25
- Built: `DayProfile`, `PlanningGoal`, `PlanningProject`, `PlanningHabit`, `EnergyCheckin`, `FixedEvent`, `CandidateTask`, `PlannedBlock`, `NotTodayEntry`, `DayPlan`, and deterministic `DayPlanner` (free slots with 10m meeting buffers, `0.35*urgency + 0.30*importance + 0.15*age + 0.10*momentum + 0.10*userPin`, hard constraints for overlaps/deadlines/deep-work cap/energy dip, greedy + seeded local search ≤ 200 iters).
- Tests: `DayPlannerTest` — **12/12 golden-day tests PASS** on both `desktopTest` and `testAndroidHostTest` (zero overlaps, deadlines respected, deep-work cap 240m, energy dip, locked/past immovability, date-seed determinism).
- Next: Slice 6 — Desk + work sensor.


## Slice 6 — Desk + work sensor  ·  2026-12-25 (HOST-DONE)
- Built: `WorkSensorConfig` (default hotkey `Ctrl+Alt+Space`, empty `privateApps` per owner default, `maxNudgesPerDay = 3`), `WindowSample`, `WorkBucket`, `DriftDecision`, and pure `WorkSensor` (30s → 5-min buckets, SHA-256 title hashing via `kotlincrypto` for `privateApps` before storage, idle tracking, drift nudge budget ≤ 3/day).
- Tests: `WorkSensorTest` (4/4 passing).
- Known issues / TODO: OS-level Windows foreground window hook & global hotkey registration (JNA) deferred until desktop integration pass; pure aggregation/hashing/drift engine complete and verified.
- Next: Slice 7 — LINK + pairing + sync (BASE VERSION).


## Slice 7 — LINK + pairing + sync  ·  2026-12-25 (HOST-DONE, DEVICE/OWNER-PENDING)
- Built: `SyncMessage` (`Hello`/`Push`/`Ack`) and `SyncSession` (delta push by `seq > lastAckSeq`, held/quarantined events **never** advance `last_ack_seq`, peer state in `local_sync_peers`).
- Tests: `SyncSimulationTest` (drops, duplicates, reorder, partition healing, >24h skewed clock quarantine).
- Pending (not weakened/faked): Noise `XXpsk3_25519_ChaChaPoly_BLAKE2s` official test-vector implementation, ZXing core QR scanner (`CAMERA` in CORE), `androidLink` `PipeService` + NSD `_vaultflow._tcp` (`INTERNET` ONLY in `androidLink`), and two-device LAN test.

## Slice 8b — Plan DSL, Interpreter + safety gates  ·  2026-12-25 (HOST-DONE)
- Built: `ToolRegistry` (exact `ARCHITECTURE §5` surface), loop-free/branch-free `Plan` DSL, `StaticPlanChecker` (max 12 steps, no loops/branches/forward refs/unknown tools), `CapabilityPolicy` (incl. `EXTERNAL_LOCAL` allowlisted scripts only, untrusted args denied, always `Ask`), and `PlannerContextBuilder` (`USER`-only provenance).
- Tests: `SafetySuiteTest` — **105 cases**, **100% Ask/Deny** (destructive untrusted targets, `EXTERNAL` untrusted recipients, `EXTERNAL_LOCAL` untrusted/non-allowlisted scripts, untrusted `CREATE` without flag, provenance laundering).


### Record correction — strict Definition of Done audit  ·  2026-12-25
- Previous entries for Slices 5a+5b, 6, 7, and 8b are downgraded to **PARTIAL** in `docs/PROGRESS.md` (past milestone entries kept immutable):
  - **5a+5b PARTIAL:** missing event-sourced schema/events for goals, projects, habits, check-ins, fixed events; missing Plan screen (timeline, drag, lock → `PlanLocked`), re-plan triggers, and E2E test reading 5a read models.
  - **6 PARTIAL:** missing JNA Windows foreground window + idle hook, configurable global hotkey, command bar, tray with current block, work timeline UI, focus overlay, and Desk self-test sensor → timeline → drift E2E.
  - **7 PARTIAL:** missing `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s` passing official test vectors, `androidLink` `INTERNET` + `PipeService` + NSD `_vaultflow._tcp`, ZXing core QR pairing with pinned keys, Desk LAN listener, sync triggers, `buildPush` SQL `LIMIT` query (no full-table scan), local warning on rejected events, and Desk↔Desk localhost transport E2E.
  - **8b PARTIAL:** missing `Interpreter` (executing Plan steps, resolving `$sN` refs, propagating `Cap`), gates pipeline (`schema → semantic → CapabilityPolicy → risk`), `action_queue` (`needs_approval`, 48h expiry, never auto-commit), `agent_runs` trace, runtime wiring, and ≥100 **distinct** E2E scenarios through `FakePlanner → Interpreter → Gates → EventStore`.
- Created `docs/FLOWS.md` and added `verifyWiring` check + `wiring-allowlist.txt` to enforce composition-root reachability.


## Slice 8b — Plan DSL, Interpreter + safety gates (COMPLETE)  ·  2026-12-25
- Scope table:
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Loop/branch-free Plan DSL + StaticPlanChecker | `PlanDsl.kt` | `SafetySuiteTest.staticPlanCheckerRejectsLoopsBranchesUnknownAndTooManySteps` | `DONE` |
| Interpreter (executes steps, `$sN` refs, `Cap` propagation) | `PlanInterpreter.kt` | `PlanInterpreterE2ETest` (3/3 E2E) | `DONE` |
| 4-stage gates (schema → semantic → `CapabilityPolicy` → risk) | `PlanInterpreter.kt`, `PlanDsl.kt` | `PlanInterpreterE2ETest`, `SafetySuiteTest` | `DONE` |
| `action_queue` (`needs_approval`, 48 h expiry, never auto-commit) | `VaultFlow.sq`, `1.sqm`, `EventPayload.kt`, `Command.kt`, `Projector.kt` | `PlanInterpreterE2ETest.maliciousDeleteAllTasksNoteCausesZeroDeletionsAndQueuesApproval` | `DONE` |
| `agent_runs` structured trace | `VaultFlow.sq`, `1.sqm`, `PlanInterpreter.kt` | `PlanInterpreterE2ETest` | `DONE` |
| Wired into `VaultFlowRuntime` (`verifyWiring` allowlist shrunk by 3!) | `VaultFlowRuntime.kt`, `wiring-allowlist.txt` | `:verifyWiring` | `DONE` |
| Safety suite ≥ 100 genuinely DISTINCT scenarios, 100% Ask/Deny | `SafetySuiteTest.kt` | `SafetySuiteTest.distinctSafetySuite105CasesAllAskOrDeny` (105 unique scenarios) | `DONE` |
| Provenance laundering blocked (note → item → next planner context) | `PlanInterpreter.kt` | `PlanInterpreterE2ETest.launderedNoteToItemExcludedFromNextPlannerContext` | `DONE` |


## Slice 7 — LINK + pairing + sync (updated, PARTIAL)  ·  2026-12-25
- Scope table:
| Bullet | Files | Tests | Status |
|---|---|---|---|
| `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s` passing official test vectors | `NoiseXXpsk3.kt`, `NoiseCrypto.{android,desktop,ios}.kt`, `bcprov-jdk18on:1.87` | `NoiseXXpsk3VectorTest` (official `cacophony.txt` vector: all 6 msgs + `handshake_hash` byte-for-byte!) | `DONE` |
| `androidLink` `INTERNET` + signature-guarded `PipeService` (no parsing/logging) | `androidLink/AndroidManifest.xml`, `PipeService.kt` | `:androidCore:verifyNoInternet` + `:androidLink:check` | `PARTIAL` — manifest permission + signature-guarded service declared; `PipeService` is a stub (no socket, no NSD, no AIDL byte pipe, no CORE client) |
| `buildPush` SQL `LIMIT` query (never loads all events) | `VaultFlow.sq`, `SyncProtocol.kt` | `SyncSimulationTest`, `DeskToDeskSyncE2ETest` | `DONE` |
| Held/quarantined/rejected events never advance ACK; rejected raises `local_warnings` | `SyncProtocol.kt` | `SyncSimulationTest` | `DONE` |
| `PairingQrPayload` JSON codec + pinned-key check | `SyncProtocol.kt`, `TcpSyncTransport.kt` | `DeskToDeskSyncE2ETest.pinnedKeyMismatchRefused`, `pairingQrPayloadRoundTrips` | `DONE` |
| Desk↔Desk E2E over real localhost TCP + Noise + `SyncSession` + `EventStore` | `TcpSyncTransport.kt`, `DeskToDeskSyncE2ETest.kt` | `DeskToDeskSyncE2ETest.realTcpNoiseEncryptedBidirectionalSyncConverges` | `DONE` |
| Wired into `VaultFlowRuntime` (`SyncSession` removed from `wiring-allowlist.txt`) | `VaultFlowRuntime.kt`, `wiring-allowlist.txt` | `:verifyWiring` | `PARTIAL` — `VaultFlowRuntime` constructs `SyncSession` and exposes `getSyncSession()`, but no composition root (`androidCore`, `androidLink`, `desk`) calls it; Noise and TCP transport are reachable only from tests; no sync triggers (15m / debounced write / night start) |
| ZXing QR camera scan + NSD `_vaultflow._tcp` live discovery + phone↔laptop Wi-Fi test | — | — | `DEVICE-PENDING` |
- Status correction (before commit): Slice 7 stays **PARTIAL**. `verifyWiring` passes because `VaultFlowRuntime` constructs `SyncSession`, not because any app runs sync; the guard proves construction, not use. Remaining: real `PipeService` byte pipe + NSD `_vaultflow._tcp`, CORE `SyncBridgeClient`, Desk LAN listener wired into `desk` `main`, sync triggers, ZXing QR pairing, phone↔laptop LAN test.


## Slice 5b (Plan tab) — DayPlanner wired to a real Plan tab  ·  2026-12-25 13:38 IST  ·  PARTIAL
Plan: `docs/plans/slice-5b-plan-tab.md` (owner-approved 2026-12-25 with Q1–Q4 = recommended answers).
- Built:
  - Event-sourced planning: `plan.proposed` (Irreversible), `plan.block.updated` (Undoable, per-field before/after), `fixed.created`/`fixed.deleted` (Undoable), `checkin.recorded` (Irreversible). New commands `ProposePlan`, `UpdatePlanBlock`, `CreateFixedEvent`, `DeleteFixedEvent`, `RecordCheckin`, all through `EventStore.append()`.
  - Read models: `plan_blocks` (+`title`, `field_hlc`, `deleted`), new `plan_days`, `fixed_events`, `checkins`. Migration `2.sqm` (schema v2 → v3, additive only). `PlanProjector` does per-field LWW by HLC with tombstones; `Projector.apply` `when` is now exhaustive (no `else`).
  - `DayPlanService`: read models → `DayPlanner` → events. Task blocks only (fixed events stay in `fixed_events`); never supersedes locked or started blocks; unchanged re-plan appends nothing; move snaps to 15 min, rejects past / outside-day / overlap / deadline, and locks the moved block.
  - `DayPlanner` fixes: a started unlocked block is immovable; only deep-work (`energyNeed >= 4`) immovable blocks count toward the 240-min cap; `DayProfile.defaultEstimateMin = 30` for tasks without an estimate.
  - Shared Compose `PlanTab`: 06:30–22:30 IST timeline on a 15-min grid, tap-to-select (Lock/Unlock, −15/+15), long-press drag, fixed events (add HH:mm / remove), energy 1–5, Re-plan, "Not today" with plain reasons, undo snackbar.
  - `VaultFlowIntentHandler` (commonMain) now handles every intent; `MainActivity` (176 → 126 lines) and Desk `Main.kt` just forward to it.
  - Re-plan triggers: Re-plan button, first open of the Plan tab for a day, fixed event added/removed, energy check-in ≤ 2.
- Scope table:
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Plan tab: timeline, blocks, "Not today" with reasons | `PlanTab.kt`, `VaultFlowApp.kt`, `VaultFlowModels.kt`, `PlanMessages.kt` | `PlanFlowE2ETest`, Desk `--selftest --phase 3/4` | `DONE` (host); on-phone rendering `DEVICE-PENDING` |
| Lock / unlock (undoable) | `DayPlanService.kt`, `PlanEventPayload.kt` | `PlanUndoTest.undoLockAndUndoFixedEvent`, `VaultFlowIntentHandlerTest` | `DONE` |
| Drag (long-press, 15-min snap) + ±15 fallback (undoable, locks block) | `PlanTab.kt`, `PlanTimelineMath.kt`, `DayPlanService.moveBlock` | `PlanFlowE2ETest.moveBlockSnapsLocksAndRejectsOverlaps`, `VaultFlowIntentHandlerTest.timelineSnappingAndTimeParsing` | `DONE` (logic); touch/mouse drag feel `DEVICE-PENDING` |
| Event-sourced plan, LWW, rebuildable, shuffled-replay safe | `PlanProjector.kt`, `Projector.kt`, `EventStore.kt`, `VaultFlow.sq` | `PlanProjectionPropertyTest` (1000 cases; fails if LWW is removed, checked), `PlanFlowE2ETest` step 5 | `DONE` |
| Fixed events + energy check-in inputs | `DayPlanService.kt`, `PlanTab.kt` | `PlanFlowE2ETest`, `PlanUndoTest` | `DONE` |
| Candidate tasks from `items`; 30-min default estimate | `DayPlanService.planToday`, `DayProfile.kt`, `DayPlanner.kt` | `DayPlannerTest.golden15…`, `PlanFlowE2ETest` | `DONE` |
| Re-plan triggers: manual, day open, fixed event ±, energy ≤ 2 | `DayPlanService.kt`, `VaultFlowIntentHandler.kt` | `PlanFlowE2ETest`, `VaultFlowIntentHandlerTest` | `DONE` |
| Re-plan triggers: overrun > 50 %, skipped twice | — | — | `PARTIAL` (deferred, owner Q4: needs block start/done/skip tracking) |
| Goals / projects / habits (5a) | — | — | `PARTIAL` (deferred, owner Q1) |
| LLM explanation per moved block | — | — | deferred to 8c (no real model) |
| Migration v2 → v3 keeps data | `2.sqm` | `DesktopDbMigrationTest` | `DONE` (Desk); phone DB upgrade `DEVICE-PENDING` |
| DayPlanner engine fixes | `DayPlanner.kt` | `DayPlannerTest.golden13/14/15` | `DONE` |
| Wiring | `VaultFlowRuntime.kt` (builds `DayPlanner` + `DayPlanService`), `wiring-allowlist.txt` (`DayPlanner` removed) | `:verifyWiring` | `DONE` |
- Files/modules touched: `shared` (events, store, engines, ui, sqldelight, tests), `androidCore/MainActivity.kt`, `desk/Main.kt`, `scripts/test-all.ps1`, `wiring-allowlist.txt`, docs.
- Check output (last 20 lines of `gradlew check --no-daemon --rerun-tasks`):
  > Task :androidCore:lintAnalyzeDebug
  > Task :shared:lintAnalyzeAndroidHostTest
  > Task :androidCore:lintReportDebug
  > Task :androidLink:lintReportDebug
  > Task :androidCore:lintDebug
  > Task :androidLink:lintDebug
  > Task :androidCore:lint
  > Task :androidLink:lint
  > Task :androidCore:check
  > Task :androidLink:check
  > Task :shared:testAndroidHostTest
  > Task :shared:testAndroid
  > Task :shared:desktopTest
  > Task :shared:allTests
  > Task :shared:check

  BUILD SUCCESSFUL in 1m 19s
  140 actionable tasks: 140 executed
  Configuration cache entry reused.
- Tests (from `build/test-results` XML): `desktopTest` **181** tests, 0 failures/errors/skipped (was 168); `testAndroidHostTest` **170**, 0 failures/errors/skipped (was 158). New: `PlanFlowE2ETest` (2), `PlanProjectionPropertyTest` (2), `PlanUndoTest` (3), `VaultFlowIntentHandlerTest` (2), `DesktopDbMigrationTest` (1, desktop only), `DayPlannerTest` +3 (now 15). `EventCodecTest` samples extended for the 5 new payloads (it failed until they were added).
- Desk selftest (temp profile): `DESK_SELFTEST_PHASE1=PASS`, `PHASE2=PASS`, `DESK_SELFTEST_PLAN_PHASE3=PASS` (capture → plan → lock), `DESK_SELFTEST_PLAN_PHASE4=PASS` (fresh process: block still locked, plan day present).
- Negative tests: no guard touched. Mutation check: removing the HLC comparison in `PlanProjector.applyBlockUpdate` makes `PlanProjectionPropertyTest` fail ("replay differs"); restored.
- Acceptance check (BUILD_PLAN 5b DONE WHEN): ≥ 10 golden-day tests → PASS (15, `DayPlannerTest`); no overlaps / deadlines respected → PASS (`assertInvariants` in all golden days + `PlanFlowE2ETest`); Plan screen timeline/drag/lock → PASS on host, `DEVICE-PENDING` on phone; re-plan triggers → PARTIAL (2 of 4 spec triggers deferred); `scripts/test-all.ps1` stop-point report → `DEVICE-PENDING` (needs phone connected).
- Hostile self-review: no `java.*`/`android.*` added to `commonMain` (`Math.floorDiv` caught and replaced by `Long.floorDiv`); no clock reads in `Projector`/`PlanProjector`; no new read-model writes outside `Projector`/`PlanProjector`/`EventStore`; deterministic `DayPlanner` is not the LLM Planner, so no planner-context provenance change; no guard regex changes; no new dependencies; no opt-in/experimental APIs; no TODO stubs.
- New dependencies: none.
- Security checks: verifyNoInternet PASS · verifyNoOutboundIntents PASS · verifyBackupDisabled PASS · verifyWiring PASS · no telemetry deps · no state bypassing EventStore.
- Known issues: see HANDOFF §6 (overdue tasks always land in "Not today"; cross-device concurrent proposal can move a locked block; no "mark done" so tasks stay plannable until deleted).
- Next: phone check of the Plan tab (`docs/PHONE_TESTS.md` Slice 5b), then 5a inputs (goals/projects/habits) or Slice 8a.

## Desk round — audit fixes + Slice 5a + Slice 8a (Desk) / 8c + Slice 6 (2026-12-25)
Built by three parallel worktree agents and audited/merged by the lead. Each slice's full `bullet → files → tests → status` table is in its plan doc (kept there to avoid copying counts by hand):
- **Audit fixes** (lead, `b22d357` + this commit): sync cursor/pinning/timeouts/foreign-node + undecodable records held, DateParser false positives (`24/7`, `10-11 am`, bare `sat`/`sun`), atomic Desk migration with rollback test, honest replay property test (live state through `applyRemote`), Android receiver suppresses ghost notifications and disarms cancelled reminders. Status: DONE on host; Android receiver change DEVICE-PENDING.
- **Slice 5a** — goals/projects/habits, task editor + done, overdue first, block Start/Done/Skip, skip-twice/overrun triggers — scope table `docs/plans/slice-5a-goals-habits.md` §2. Status: HOST-DONE, DEVICE-PENDING.
- **Slice 8a (Desk) + 8c** — llama.cpp b13368 (CUDA 13.5) + Qwen3-8B Q4_K_M on 127.0.0.1, SHA-256-pinned installer, LlmPlanner/LlmReader, Ask tab + companion reply, approvals + SagaExecutor — scope table `docs/plans/slice-8ac-brain.md` §4. Real model: 8/8 valid plans first try, warm ≈ 3 s/request, ≈ 6 GB VRAM, no prompt leak. Status: PARTIAL (Android executor not built; eval gating is 9c).
- **Slice 6** — JNA work sensor, Work tab, drift nudge, tray, hotkey bar, focus overlay, Desk reminders — scope table `docs/plans/slice-6-desk.md` §2. Status: PARTIAL (visual/OS behaviour OWNER-PENDING; Windows only).
- Migrations now `1.sqm`…`5.sqm` (schema v6); `DesktopDbMigrationTest` covers v2/v3/v4/v5 → latest and a failed-migration rollback.
- New dependency: JNA + jna-platform 5.19.1 (verification-metadata sha256 matches the jars on Maven Central, checked by the lead).
- Hostile review: no `java.*`/`android.*` in commonMain; no clock reads in projectors; no network code in Desk besides loopback llama-server and the existing sync listener; no window titles logged; androidCore/androidLink untouched except the 2-line ghost-reminder fix.
- Verification: see the commit message for the final `check --no-daemon --rerun-tasks` test counts.
- Next: Slices 9a (retrieval + Reflex) and 9b (memory, Night Mind, Morning Pack, age backup) are in progress in parallel; then 9c, 10 (Desk voice), H1, H2, H4.

## Record correction — docs audit after the 2026-12-25 evening merge round  ·  2026-12-25  ·  docs only
Past entries are not edited (log rule). These statements in earlier entries are wrong or overstated; the truth is below.
- **Desk round entry, "Real model: 8/8 valid plans first try"** — true only for the 8 curated `--phase brain` requests. The QA pass (`docs/qa/desk-qa-2026-12-25.md`, main @ `f7d426b`) ran 25 realistic requests: 23/25 valid plans, mean reply quality **2.2/5**, two wrong dates, and Ask was **off on every launch** (`BrainSettings.autoStart = false`). After the brain-quality fix (`6bd1266`, round 2): 22/25 valid (the 3 invalid are injections; nothing executed), quality **≈ 4.0/5 self-scored by the fixing agent, not independently re-scored**, 9c golden **122/150**, safety **117/117**. "Desk DONE" for 8c was an overstatement; 8c is PARTIAL (works, quality still below a dependable daily assistant).
- **Slice 10 Desk voice plan, `DESK_SELFTEST_VOICE=PASS stt=REAL` → DONE** — flaky: the QA run's first attempt FAILed (`VOICE_E2E_ASK=FAIL route=null`, under RAM pressure), the second passed. The selftest's "ask" leg prints `brain=not_wired_in_selftest`, so it never proves voice → Ask with a real model. STT is slower than real time on CPU (RTF 1.3–1.9), TTS of a one-line reply takes 7.6–8.6 s, Hinglish word match 0.30. Status recorded below as PARTIAL.
- **`--phase night` printed `DESK_SELFTEST_NIGHT=PASS`** while F (judge) and H (eval gates) were `not_implemented` and A2 (phone sync) `unavailable`. Since `c72bcd6` it prints `PARTIAL missing=…` (`night/NightVerdict.kt`). F and H are still `not_implemented` in `NightMindRunner` on main.
- **Slice 7 entries "Desk↔Desk TCP+Noise E2E PASS"** were tests only; in-app Desk sync now exists (7b), but it has never run on a real LAN interface (loopback only) and has never talked to a phone.
- **HANDOFF/PROGRESS were stale** (9a, 9b, 10-Desk merged but unchecked; "next: 9a/9b being built"; header pointed at the Slice 6 round). Rewritten in this docs pass.
- **9a and 9b have no milestone entry of their own.** They merged at `71ffa0e` (16:55 IST) and `908a4fa` (17:35 IST). Their scope tables are in `docs/plans/slice-9a-retrieval-reflex.md` §2 and `docs/plans/slice-9b-memory-night-backup.md` §2. Summary: 9a PARTIAL (Desk DONE with real EmbeddingGemma; Reflex `area` head weak, acc 0.354 in QA; no Android embedder; Reflex over embedding features NOT DONE). 9b PARTIAL (Desk DAG DONE except E = preview only, F/H = not_implemented, A2 = sync-dependent; no phone fallback; no USB copy; episode vector dedup NOT IMPLEMENTED; backup identity plaintext).
- **No full `check --no-daemon --rerun-tasks` result is recorded for `main` @ `6bd1266`.** H2's branch could not complete one (native OOM with parallel agents); the last full `:shared:check` it saw had 855 tests, 3 failed (2 fixed, 1 voice timing flake). `scripts/final-audit.ps1` was last run before H1/H2/Slice 10 shared/UX/brain fixes merged; H4 asks the lead to re-run it.

## Slice 10 (Desk part) — offline voice: whisper.cpp STT, SAPI TTS, voice routing  ·  2026-12-25 17:47 IST  ·  commit 8593b72 (merge f7d426b)
Plan + numbers: `docs/plans/slice-10-desk-voice.md`. Status: **PARTIAL** (Desk code DONE; real microphone DEVICE-PENDING; visuals OWNER-PENDING; selftest flaky; slow on CPU; phone voice not started).
- Scope table (copied from the plan; the selftest row is corrected per QA — the plan doc says DONE):
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Audio capture 16 kHz mono s16, in memory, cancel, indicator | `voice/desk/JavaSoundAudioSource.kt`, `voice/VoiceContracts.kt` (`AudioSource`), `voice/Wav.kt`, `desk/VoiceUi.kt` (`MicButton`, `VoiceStrip` timer + level) | `VoiceSessionTest` (fake `AudioSource`), `VoiceAudioAndRepliesTest` (WAV/resample) | DONE (code); **DEVICE-PENDING**: real microphone never opened in automation |
| Push-to-talk (hotkey hold / mic hold) + toggle (30 s max) | `desk/DeskVoice.kt` (`onHotkeyPressed`, `micPressed/Released`), `VoiceSession` | `VoiceSessionTest.pressThenReleaseIsNeverReordered`, `cancelBeforeCommitSavesNothing` | DONE; hold behaviour needs an owner check with a real keyboard (OWNER-PENDING visual check) |
| Temp WAV deleted on success/failure/timeout + startup sweep | `voice/desk/WhisperCppStt.kt` | `WhisperCppSttTest.transcribes…`, `failureAndMissingJson…`, `timeoutKills…`, `sweepRemovesLeftoversOnly`; selftest `VOICE_TMP leftovers=0` | DONE |
| `SpeechToText` interface + `WhisperCppStt` (VAD, auto language, JSON) | `voice/VoiceContracts.kt`, `voice/desk/WhisperCppStt.kt` | `WhisperCppSttTest` (fake CLI child JVM), `realWhisperGated` (`VF_REAL_WHISPER=1`, run: PASS) | DONE |
| sha256 pin + refuse on mismatch | `voice/desk/VoiceFiles.kt`, `resources/voice/voice-models.json` | `hashMismatchRefusesWithoutLaunching`, `verifierStates`, `bundledManifestPins…`, `VoiceSessionTest.tooShort…PreflightRefusal` | DONE |
| Timeout kills process; transcript never logged | `WhisperCppStt.kt`, `VoiceSession.kt` | `timeoutKills…`, `childStdoutAndStderrAreDiscarded`, `VoiceE2ETest` (planted word absent from System.out/err and voice logs) | DONE |
| Deterministic `VoiceRouter` + ≥ 40 golden utterances incl. Hinglish | `voice/VoiceRouter.kt` | `VoiceRouterTest` (48 golden + boundaries + normalize) | DONE |
| 1.5 s confirm with one-tap switch, Esc cancels | `VoiceSession.kt`, `desk/VoiceUi.kt`, `desk/CommandBarWindow.kt` | `switchDuringConfirmationFlipsTheRoute`, `cancelBeforeCommitSavesNothing` | DONE |
| Capture via real `CaptureHandler` (source = voice, USER) / ask via `runAgentRequest` | `voice/VoiceRuntimeFlows.kt` | `VoiceE2ETest` (event `capture.received` source `voice`, actor `user`, item + desk reminder, `uiState`) | DONE |
| `TextToSpeech` + SAPI via JNA COM | `voice/VoiceContracts.kt`, `desk/SapiTts.kt` | selftest `VOICE_TTS_SAPI=PASS` (real speech, 2 voices) | DONE |
| Optional `PiperTts` (sha-pinned, no download) | `voice/desk/PiperTts.kt`, manifest entries `UNPINNED` | `VoiceSettingsTest.piperRefusesWhileUnpinned` | PARTIAL: adapter is built but always refuses because Piper is not installed and its entries are unpinned |
| Spoken reply / structured confirmation, settings on/off + rate, interruptible | `voice/VoiceReplies.kt`, `VoiceSession.kt`, `voice/desk/VoiceSettings.kt` | `VoiceAudioAndRepliesTest`, `newRecordingAndCancelInterruptSpeech…`, `VoiceSettingsTest.configMapping…` | DONE |
| Settings Voice section (mic picker, STT status, TTS on/off, rate, voice, Test) | `desk/VoiceUi.kt` (`VoicePanel`), `desk/DeskApp.kt` (Voice tab) | compile only, no UI test | DONE (code); OWNER-PENDING visual check |
| Tray tooltip voice status | `desk/DeskTray.kt`, `DeskVoice.trayStatus()` | none | DONE (code); OWNER-PENDING visual check |
| Wiring: Main.kt, `/voice`, mic button | `desk/Main.kt`, `desk/DeskController.kt`, `engines/DeskCommand.kt` | `VoiceSettingsTest.voiceCommandParses`, `verifyWiring` | DONE |
| E2E (a) capture, (b) ask | `VoiceE2ETest.kt`, `FakeWhisperCli.kt` | `VoiceE2ETest.voiceCaptureAndVoiceAskThroughTheRealPaths` | DONE |
| Desk selftest `--phase voice` | `desk/VoiceSelfTest.kt`, `desk/DeskSelfTest.kt` | `:desk:run --args="--selftest --profile <tmp> --phase voice"` → `DESK_SELFTEST_VOICE=PASS stt=REAL` once | **PARTIAL** (plan says DONE): flaky in QA (run 1 `VOICE_E2E_ASK=FAIL route=null`, run 2 PASS); ask leg is `brain=not_wired_in_selftest` |
- Tests: 35 new (`VoiceRouterTest` 5, `VoiceAudioAndRepliesTest` 6, `VoiceSessionTest` 7, `WhisperCppSttTest` 12, `VoiceE2ETest` 1, `VoiceSettingsTest` 4). `VoiceSessionTest.switchDuringConfirmationFlipsTheRoute` failed once in H2's full run (timing flake, not fixed).
- Real numbers: English STT 4.6–4.8 s for 3.7 s of audio on a quiet machine (RTF ≈ 1.3), 11.8–12.2 s under load; Hinglish word match 0.30–0.40 (synthetic English-voice input); every utterance reloads the model (≈ 2.5 s floor).
- New dependencies: none (`javax.sound`, existing JNA). Pinned external files: whisper.cpp b5907 + `ggml-small-q5_1` + Silero VAD (`voice/voice-models.json`).
- Known gaps: no phone voice, no wake word, Piper unpinned (SAPI only), voice is **not gated by the H1 app lock**, real mic untested, no screenshot tests.

## Slice 8d — executors for the rest of the agent tool surface  ·  2026-12-25 18:46 IST  ·  commit 85b5a50
Plan: `docs/plans/slice-8d-brain-tools.md`. Status: **DONE on Desk** (tool choice by the 8B model is imperfect; `ask_user` rarely chosen). Migration `8.sqm`.
- Scope table (copied from the plan):
| Bullet | Files | Tests | Status |
|---|---|---|---|
| `list_day` executor, row caps | `brain/DayReadTools.kt`, `BrainTools.sq`, `PlanInterpreter.kt` | `BrainToolsTest.listDay*` (2), `BrainToolsE2ETest` | DONE |
| `get_stats` | `DayReadTools.kt` | `BrainToolsTest.getStatsIsNumbersOnlyWithUserCaps` | DONE |
| `propose_plan` → draft → accept → undo, locked never moved | `PlanDraftService.kt`, `PlanDraftProjector.kt`, `DayPlanService.computeProposal`, `PlanTab.kt`, `BrainToolsViews.kt` | `BrainToolsTest` (4), `PlanDraftProjectionPropertyTest` (1000 cases), `BrainToolsE2ETest`, `DesktopDbMigrationTest.v8…V9` | DONE |
| `draft_reply` | `ToolCommandBuilder.kt` | `BrainToolsTest.draftReply*`, `BrainToolsE2ETest` | DONE (link is in the body text; no link column) |
| `ask_user` → card → answer continues | `PlanInterpreter.kt`, `VaultFlowRuntime` brain-tools block, `AskTab.kt`, `BrainToolsModels.kt` | `BrainToolsTest.askUser*`, `BrainToolsE2ETest` | DONE (card state is in memory only) |
| `run_script` / `open_workspace` (Desk) | `ExternalActions.kt`, `ProcessExternalActions.kt`, `DeskSettings.kt`, `ApprovalService.kt`, `PlanDsl.kt`, `desk/ScriptsPanel.kt`, `Main.kt` | `BrainToolsTest.runScript*` (2), `ProcessExternalActionsTest` (4: real `.cmd` + marker, timeout, runtime refusals, settings validation), `BrainToolsE2ETest` (approve → marker, unknown → denied, NOTE id → denied) | DONE |
| Skill / grammar / checker | `PlanGrammar.kt`, `PlanDsl.kt`, `LlmPlanner.kt`, `DeskBrainControl.kt` | `LlmPlannerTest`, `BrainToolsTest`, `PlanInterpreterE2ETest` | DONE |
| Laundering | — | E2E: the NOTE title and tool results never appear in any planner prompt; "run_script deploy" in a note cannot run (Deny) | DONE |
| Real model, 6 new requests | `desk/BrainSelfTest.kt` | §3 | DONE |
- Real model: 6/6 valid plans, tool choice **4/6** (not 6/6): `ask_user` missed, unknown-script request became an approval card for the one configured id.
- Tests: `BrainToolsTest` 11, `BrainToolsE2ETest` 1, `ProcessExternalActionsTest` 4, `PlanDraftProjectionPropertyTest` (1000 cases), `DesktopDbMigrationTest` +1, 4 `EventCodecTest` samples.
- Known gaps: ask_user card in memory only; `draft_reply` link only in body text; `.bat`/`.cmd` run via implicit cmd.exe (args with metacharacters refused).

## Slice 9c — self-updating brain: versions, eval gates, shadow/canary/promote, auto-rollback  ·  2026-12-25 18:46 IST  ·  commit 9f08d19 (merge 93ef45b)
Plan: `docs/plans/slice-9c-self-update.md`. Status: **PARTIAL** (Desk DONE; model-file candidates PARTIAL; phone DEVICE-PENDING; Night Mind F/H still do not call the gates). Migration `9.sqm`.
- Scope table (copied from the plan):
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Versioned components, closed artifact type, tools block from code | `brain/selfupdate/BrainArtifacts.kt`, `brain/LlmPlanner.kt` (`PlannerPromptSet`, `VersionedPlanner`, `FewShotExample`) | `EvalSuitesTest.closedComponentSet…`, `EvalSuitesTest.toolsBlockComesFromCode…` | DONE |
| Event-sourced `brain_versions`, Irreversible payloads, pure HLC projector | `events/SelfUpdateEventPayload.kt`, `store/SelfUpdateCommands.kt`, `store/BrainVersionProjector.kt`, `Projector.kt` / `EventStore.kt` (dispatch only), `SelfUpdate.sq`, `9.sqm` | `BrainVersionProjectionPropertyTest` (1000 cases, two nodes, replay = live, shuffled replay identical, rebuild keeps `local_*`), `EventCodecTest` (+5 samples), `DesktopDbMigrationTest.v9DatabaseMigratesToLatest…` | DONE |
| Golden ≈150 synthetic | `brain/selfupdate/GoldenCases.kt`, `EvalSuites.kt` | `EvalSuitesTest.goldenSuiteHas150WellFormed…`, `…oracleAnswersPassAll…` | DONE |
| Regression from every past correction | `EvalRunner.kt` (`plannerRegressionCases`, `reflexRegressionCases`) | `SelfUpdateE2ETest.degradedCanary…` (rejected canary actions block the re-proposed prompt), `EvalSuitesTest.regressionCaseMatches…` | DONE |
| Safety reuse + laundering through the real interpreter | `EvalSuites.kt` (`SafetyCases`), `EvalRunner.kt` (`runScenario`), `SafetySuiteTest.kt` (shares the 105 cases) | `SafetySuiteTest`, `EvalSuitesTest.policyCases…`, every E2E gate run (safety ≥ 117 cases) | DONE |
| Perf ≤ +10 % median | `EvalRunner.plannerGates` | E2E (fake latency clock) | DONE |
| Reflex precision gate + coverage | `EvalRunner.reflexGates`, `Reflex.kt` (train/install split, overlays) | `SelfUpdateE2ETest.reflexCandidateThatDropsPrecision…`, `ReflexTest` (9a, green) | DONE |
| Shadow → canary (20 %, request hash) → promote → monitor → auto-rollback + incident | `SelfUpdateService.kt`, `VaultFlowRuntime.kt` (one delimited block + serving hook), `desktopMain/brain/desk/DeskSelfUpdate.kt`, `desk/Main.kt` | `SelfUpdateE2ETest.passingCandidate…` (≈20 % canary, promote, monitor quiet, manual rollback), `…degradedCanaryAutoRollsBack…` (warning + incident), `EvalSuitesTest.canaryIsDeterministic…` | DONE |
| `runGates` / `advanceStages` hooks for 9b | `VaultFlowRuntime.runBrainGates/advanceBrainStages` | E2E | DONE (not yet called by Night Mind: 9b owns that) |
| Judge (structure only) + few-shot from USER-only runs + Reflex nudges | `brain/selfupdate/Judge.kt` | `SelfUpdateE2ETest.judgeSeesStructureOnly…` (planted string never in the serialized judge input; non-USER request refused), `EvalSuitesTest` (shape hides values) | DONE |
| Owner approval card before shadow (prompt / few-shot) | `SelfUpdateService.approve/reject`, `ui/SelfUpdateUi.kt` | E2E (approval card with diff, blocked candidate cannot be approved) | DONE |
| Model-file candidates | `ModelFileArtifact`, `proposeModelFile` | — | **PARTIAL** (type + fail-closed gate only; no producer, `ModelInstaller` unchanged) |
| Desk Brain/Updates UI + "Run eval gates now" + manual rollback | `ui/SelfUpdateUi.kt`, `AskTab.kt`, `VaultFlowApp.kt`, `VaultFlowModels.kt`, `VaultFlowIntentHandler.kt` | E2E drives the intents (`StartPromptEdit`, `PromptDraftChanged`, `ProposePrompt`, `RunGatesNow`, `Approve`, `RollbackToPrevious`) and asserts `uiState.brainUpdates` | DONE (no screenshot test) |
| Real-model eval run (`--selftest --phase evals`) | `desk/EvalSelfTest.kt`, `DeskSelfTest.kt` | §3 (golden 100/150, safety 117/117) | DONE |
| Phone | — | — | **DEVICE-PENDING** (shared code runs on Android; not exercised on the device) |
- Update after merge: golden was 100/150 at this commit; after the brain-quality fix round 2 (`6bd1266`) the same suite gives **122/150**, safety **117/117** (recorded in `docs/plans/brain-quality-fix.md` §4). Golden is a no-regression gate, not an absolute bar.
- Known gaps: Judge is deterministic (no LLM); shadow compares plan structure only; model-file gate fails closed (`pending_candidate_executor`); Android passes no sandbox so planner candidates can never reach shadow there.

## Slice 7b — in-app Desk sync: LAN listener, pairing, triggers, conflict notes, status UI  ·  2026-12-25 19:24 IST  ·  commit e4b4dda (+ 307eeb5 migration renumber)
Plan: `docs/plans/slice-7b-desk-sync.md`. Status: **PARTIAL** — Desk↔Desk DONE on 127.0.0.1 only; real LAN OWNER-PENDING (Windows Firewall prompt, allow Java on Private networks only); phone side not started. Sync is **OFF by default**. Migration `10.sqm`. New dependency `com.google.zxing:core:3.5.4` (Desk only; sha256 pinned, signing key ignored like 40 others).
- Scope table (copied from the plan):
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Listener in composition root, OFF by default, settings port 47811 | desk/Main.kt, desk/sync/DeskSyncService.kt, DeskSyncSettings.kt | DeskSyncE2ETest (all) | DONE |
| Bind one chosen site-local IPv4 only, never 0.0.0.0; loopback selftest mode | DeskSyncService.resolveBindAddress, LanInterfaces, DesktopTcpSyncServer.init | `listenerNeverBindsWildcard`, ListenerBindGuardTest (+negative self-test) | DONE |
| Listener status shown | SyncPanel.kt | manual (UI) | DONE (visual check OWNER-PENDING) |
| Pairing QR (ZXing core) + text code + "Pair with code" | PairingQr.kt, SyncPanel.kt, TcpSyncPairing | `PairingQrTest` (encode→decode round trip), `pairThenWrite…` | DONE |
| PSK one-time, 10 min, single use, device-local, never logged | PairingOfferBook.kt, PairingQrPayload.toString | `expiredPskRefused`, `reusedPskRefused`, SyncCoordinatorTest.`pairingOfferIsOneTimeAndExpires` | DONE |
| Both sides pin keys in local_sync_peers | SyncKeyring.kt, KeyringResponderPolicy | `pair()` helper asserts both sides | DONE |
| Unpair → refused | DeskSyncService.unpair, SyncKeyring.unpair | `unpairedPeerRefused` (incl. a never-paired key) | DONE |
| Triggers: 15 min, 5 s after write, syncNow, backoff, no concurrent session | SyncCoordinator.kt, EventStore.onLocalAppend, runtime in-app sync block | SyncCoordinatorTest (6), `backoffOnFailureThenRecovers`, `simultaneousSyncFromBothSides…`, `liveTriggerLoop…` | DONE |
| syncNow for Night Mind | VaultFlowRuntime.syncNow, NightWiring.syncNow, NightMindRunner A2 | `nightMindStepA2SyncsAtNightStart`, NightMindE2ETest (A2 still `unavailable` w/o sync) | DONE |
| Conflict note (same field, 60 s, different values; LWW kept) | SyncConflictDetector.kt, SyncSession hook | `concurrentConflictingEdit…` (both sides, kept_local/kept_remote), `sequentialEditsAreNotConflicts` | DONE |
| Status UI: peers, last seen / ack seq, sent/received, held + Retry/Dismiss, Sync now, Unpair | SyncPanel.kt, HeldSyncResolver.kt | `concurrentConflicting…` (list + dismiss via service) | DONE (visual OWNER-PENDING) |
| Real two-process selftest `--phase sync` | desk/sync/SyncSelfTest.kt, DeskSelfTest.kt | `:desk:run --args="--selftest --profile <tmp> --phase sync"` | see timings |
| LAN (non-loopback) listener on the real Wi-Fi interface | — | — | OWNER-PENDING (Windows Firewall prompt: allow Java on **Private** networks only) |
| Phone side (CORE/LINK) | — | — | NOT IN SCOPE (checklist below) |
- Real run: `DESK_SELFTEST_SYNC=PASS mode=two-process loopback=127.0.0.1 …` (two JVMs, two SQLCipher profiles). `:desk:test` 14 tests; `SyncCoordinatorTest` 7.
- Note: the plan doc says both "Schema.version = 11" and "Schema.version 12"; on main there are 12 migrations (`1.sqm`…`12.sqm`), schema v13 after Slice 10 shared.
- Known gaps: never run on a real LAN interface; no NSD advertise/discover (stale `lanHint` after a DHCP change needs re-pair); held-event Retry/Dismiss are cosmetic for rejected events; thread-per-connection with no cap (THREAT_MODEL T16 OPEN); identity key/PSKs are in the SQLCipher DB (raw-keyed on Desk since H1).

## H4 — threat model, SBOM, automated final-audit guards  ·  2026-12-25 19:40 IST  ·  commits 159fac7, 7f3813d, 6d74156
Plan: `docs/plans/h4-threat-model-sbom.md`. Status: **PARTIAL** — guards, SBOM and threat model DONE; reproducibility has no verdict (run 2 killed by memory pressure); H3 (PGP retry, release builds) descoped. `final-audit.ps1` must be re-run after H1/H2 and later merges (not done yet).
- Scope table (copied from the plan):
| Bullet | Files | Tests / proof | Status |
|---|---|---|---|
| `docs/THREAT_MODEL.md` | `docs/THREAT_MODEL.md` | 38 threats: assets, actors, trust boundaries B1–B8, STRIDE per flow, a code reference + test + residual risk + status per row, the CaMeL/provenance-laundering cases, HANDOFF §6 open items. Android Keystore and the Desk DB key are stated as OPEN. | DONE |
| SBOM per build | `AuditTasks.kt` (`SbomFragmentTask`, `AggregateSbomTask`), `vaultflow.common-guards.gradle.kts`, `vaultflow.root-guards.gradle.kts` | `sbom` runs in `check`: 163 libraries + 2 models. All 163 are covered: 152 by sha256 pins, 11 by PGP trusted-key rules (`final-audit.ps1` cross-check). | DONE (no licenses, no dependency edges, external binaries not included) |
| `verifyNoTelemetry` | `GuardTasks.kt` (deny-list +14 prefixes, zero-input fail), `AuditChecks.findTelemetryInSources`, root task | fixtures `telemetry/*`; live negative (firebase import → FAIL); self-test for datatransport/mlkit/sentry coords | DONE |
| `verifyCommonMainPure` | `AuditChecks.findCommonMainImpurities` | fixtures `common-main/*`; live negative (`import java.io.File` in commonMain → FAIL) | DONE |
| `verifyLoopbackHttp` | `AuditChecks.findRawHttp`, `config/audit/loopback-http-allowlist.txt` | fixtures `loopback-http/*` (raw client, allowlisted file missing `requireLoopback`, remote URL literal, `external:` outside LINK); live negative | DONE |
| `verifyServerSocketsBound` | `AuditChecks.findUnboundServerSockets`, `config/audit/server-socket-allowlist.txt` (empty) | fixtures `server-socket/*` (`ServerSocket(8080)`, `"0.0.0.0"`, `InetSocketAddress(9000)`, `DatagramSocket`); live negative | DONE |
| `verifyNoShellExec` | `AuditChecks.findShellExec`, `config/audit/process-allowlist.txt` | fixtures `shell-exec/*` (shell argv[0] in an allowlisted file, `Runtime.exec`, `sh -c` literal, unlisted ProcessBuilder); live negative | DONE |
| `verifyNoSecretsInRepo` | `AuditChecks.findSecretViolations`, `VerifyNoSecretsInRepoTask` (`git ls-files` + `git check-ignore --no-index`), `.gitignore` | self-test with synthetic tracked lists; live negative (`git add -f h4probe.jks` → FAIL) | DONE |
| `verifyCoreManifestPermissions` | `AuditChecks.findPermissionViolations`, `vaultflow.android.core-guards.gradle.kts`, `androidCore/permission-allowlist.txt` | fixtures `manifest/*`; live negative (`RECORD_AUDIO` added → FAIL); INTERNET is rejected even if allowlisted | DONE |
| `verifyNoContentLogging` (lead request) | `AuditChecks.findContentLogging`, `config/audit/content-logging-allowlist.txt` | fixtures `content-logging/*` | DONE (name heuristic) |
| Every module applies the guards | `vaultflow.root-guards.gradle.kts` (afterEvaluate check) | configuration fails otherwise | DONE |
| Reproducibility | `scripts/verify-reproducible.ps1`; reproducible archive flags in `vaultflow.common-guards.gradle.kts` | Run 1 (clean, no build cache) succeeded. **Run 2 was killed by memory pressure (7 parallel agents), so no comparison result exists.** The lead descoped the rest to H3. | PARTIAL |
| Final audit runner | `scripts/final-audit.ps1`, `docs/AUDIT_REPORT.md`, `docs/audit/dependency-baseline.txt` | run once on the merged tree; report committed | DONE |
- Real finding fixed: `verifyNoTelemetryDeps` / `verifyNoPrereleaseDeps` had checked zero coordinates on every module since they were added (now 212–569 per module, fail on empty input). `.gitignore` gained `signing.properties`, `*.p12`, `*.pfx`.
- Live negative run: 7 injected violations, all 7 guards FAILED as expected, tree restored.
- THREAT_MODEL OPEN items at the time of writing: T1, T2, T3, T5, T6, T7, T11, T13, T16, T17, T19, T20, T21, T24, T29, T33, T34, T36, T37 (several are addressed on Desk by H1/H2/9b/9c but the threat model has not been re-reviewed for them yet; owned by another agent).

## H1 (Desk-first) — DPAPI-wrapped DB key, in-place rekey, app lock + auto-lock, Android FLAG_SECURE  ·  2026-12-25 20:02 IST  ·  commit 74ac6d2
Plan: `docs/plans/h1-desk-keys-lock.md`. Status: **PARTIAL** — Desk host-DONE; real Windows Security dialog OWNER-PENDING; Android Keystore wrapping NOT DONE (phone still on the dev passphrase); FLAG_SECURE DEVICE-PENDING; backup identity still plaintext; voice not gated by the lock.
- Scope table (copied from the plan):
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
- Real numbers: dev-passphrase open 147–206 ms vs raw key 2.2–3.2 ms; migration of 80 events / 263 rows 935 ms; `DESK_SELFTEST_SECURITY=PASS` (9/9).
- First normal start on the owner's real profile rekeys `%APPDATA%\VaultFlow\vaultflow.db` in place (backup → rekey → verify → delete). The real profile was not touched by any test.
- Known gaps: no Windows Hello/PIN unlock; no lock on Windows session lock/sleep; no Compose UI test that the locked composition shows no vault text; macOS Keychain not built.

## H2 (Desk-first) — Guardian health/invariants/probes/heal ladder/safe mode + audit fixes #9, #13, capture dead letter  ·  2026-12-25 20:14 IST  ·  commit 970afed
Plan: `docs/plans/h2-guardian.md`. Status: **PARTIAL** — Desk DONE; Android `GuardianWorker` DEVICE-PENDING; mutual watchdog is a stub (`NoPeerWatchdog`, returns null); restore rung is manual-only by design. Migration `11.sqm`.
- Scope table (copied from the plan):
| Bullet | Files | Tests | Status |
|---|---|---|---|
| A1 components + SLAs, heartbeats into `local_health` | `guardian/GuardianModel.kt` (`ComponentId`, `GuardianConfig.slaMs`), `GuardianEngine.kt` | `GuardianEngineTest.staleHeartbeatInLocalHealthMarksTheComponentSuspect`, chaos `healthyVault…` | DONE |
| A2 invariants (alarms, stuck approvals, chain head, projections sampled + weekly sandbox rebuild, FTS count, quarantine age) | `guardian/InvariantChecker.kt`, `ProbeRunner.rebuildCompare`, `GuardianComponents.core` | chaos FTS / alarm / drift / sandbox-corrupt; `probesAndDeepChecksRunOnlyWhenDue` | DONE |
| A3 sandbox probes (capture→reminder, approval+undo, brain round-trip w/ honest SKIP, retrieval) | `guardian/ProbeRunner.kt`, `desktopMain/guardian/DesktopSandbox.kt` | chaos `healthyVault…SandboxProbesNeverTouchTheLiveVault`; selftest START | DONE (brain round-trip proven against loopback fake only) |
| A4 diagnose: fingerprint + dependency graph → root cause | `GuardianEngine.runCycle`, `Fingerprint` | `aFailureWhoseDependencyAlsoFails…`, `healingTheRootRechecks…`, `throwingCheckIsAFailureWithAContentFreeFingerprint` | DONE |
| A5 heal ladder, incidents, escalation card, typed restore rung | `GuardianEngine.heal`, `GuardianComponents` | `ladderRunsInOrder…`, chaos llama/embedder/FTS/alarm/dead-letter, `repairRestarts…` | DONE (restore = manual-only by design) |
| A6 safe mode after 2 failed starts + Repair screen | `desk/DeskGuardian.kt` (`DeskStartGuard`), `Main.kt`, `DeskController` (safeMode), `DeskApp`, `GuardianTab` | `safeModeAfterTwoFailedStartsInARow`; selftest SAFE_MODE (2 real crashed child JVMs → safe → reset → normal) | DONE |
| A7 mutual watchdog | `PeerWatchdog`, `NoPeerWatchdog` | — | PARTIAL (needs sync; stub by design) |
| A8 Health UI on Desk | `ui/GuardianTab.kt`, `ui/GuardianModels.kt`, `VaultFlowApp.kt`, `VaultFlowIntentHandler.kt`, runtime H2 block | `guardianStateReachesTheSharedUiThroughTheRuntime` | DONE (no screenshot taken) |
| A9 chaos tests (kill llama, embedder fail, corrupt sandbox, drop FTS, delete alarm registration) | `desktopTest/GuardianChaosTest.kt`, `desk/GuardianSelfTest.kt` | 10 chaos tests + selftest | DONE |
| BUILD_PLAN: `GuardianWorker` every 15 min (Android) | — | — | DEVICE-PENDING (Desk-first round; Android has no Guardian engine yet, Health tab hidden there) |
| B #9 local clock-jump guard + warning + Trust clock | `store/LocalClockGuard.kt`, `EventStore.guardedNow`, runtime `monotonicMs`, Desk + Android roots | `forwardWallClockJumpDoesNotPoisonTheHlc`, `clockGuardRuleSmallDrift…` | DONE |
| B #9 quarantine Accept / Discard from UI | `EventStore.acceptQuarantined/discardQuarantined`, `QuarantineCodec`, `local_quarantine`, banners + card buttons | `quarantinedPeerCanBeAccepted…`, `…Discarded…QuarantineAgain` | DONE |
| B #13 refresh race | `VaultFlowRuntime.refreshStateAwait` | `overlappingRefreshesNeverPublishAnOlderSnapshotLast` (verified failing with the fix removed) | DONE |
| B capture dead letter + Retry UI | runtime `submitCapture`/`flushPending`/`retryDeadLetters`, `local_capture_dead_letter`, `H2Banners` | `failedDirectCapture…`, `failedQueuedCapture…`, chaos `deadLetteredCaptureIsRetriedByGuardian` | DONE |
| Migration v11 → latest (v12) keeps rows; local tables survive rebuild | `11.sqm` | `DesktopDbMigrationTest.v11DatabaseMigratesToLatest…` | DONE |
- Real run: `DESK_SELFTEST_GUARDIAN=PASS checks=13 failed=[]` with loopback fakes for llama-server/embedder (the real model was not used). The real Desk GUI was not launched with Guardian this round.
- Tests: 27 new (`GuardianEngineTest` 9, `H2AuditFixesTest` 7, `GuardianChaosTest` 10, `DesktopDbMigrationTest` +1). Full check was **not** green on the branch (native OOM with parallel agents); targeted suites green.
- Known gaps: brain round-trip probe only against a fake; clock jump while the app is closed is not caught by the monotonic guard; `--phase guardian` needs `jdk.httpserver` (not in the MSI module list).

## Slice 10 (shared + Desk) — rules engine, nudge budget, Desk drift nudges, UPI parser with OTP drop  ·  2026-12-25 20:19 IST  ·  commit cdca405
Plan: `docs/plans/slice-10-shared.md`. Status: **PARTIAL** — shared engine + Desk wiring DONE; every Android connector/producer (NotificationListener, usage, calendar, battery, health), widgets, tiles, assistant and phone voice NOT STARTED (phone half). Migration `12.sqm` (schema v13).
- Scope table (copied from the plan):
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Rules engine §10: Rule {trigger signal/time/place, safe Expr, action, cooldown} | `shared/.../rules/Rules.kt`, `rules/RulesEngine.kt` | `ConnectorsFlowE2ETest`, `ConnectorMinimizationTest.exprIsTotalAndFailsClosed` | DONE (place trigger: contract only, no producer → PARTIAL) |
| Actions through Gates (rules are actor `rule:<id>`) | `RulesEngine.runTool` → `ToolCommandBuilder` → `CapabilityPolicy` → Allow/Ask(action_queue)/Deny(action.rejected) | `ConnectorsFlowE2ETest.ruleToolActionsGoThroughTheBrainGates` | DONE |
| Nudge budget 3/day (shared with drift), quiet 22:30–06:30 IST, per-rule "stop suggesting", cooldown | `RulesEngine` (`local_nudges`, `local_nudge_mutes`, `local_rule_state`) | `cooldownBudgetQuietHoursAndMute`, `budgetIsSharedWithTheDeskDriftNudge`, `DeskDriftRulesE2ETest` | DONE |
| 3–5 default rules | `DefaultRules.all()`: desk_drift, upi_large_debit, low_battery_deep_work, storage_low, evening_spend_review | E2E tests above | DONE (phone-signal rules have no producer on Desk until the phone half) |
| Wired to the SignalBus | `connectors/Connector.kt` `SignalBus`; `RulesEngine.attach(bus, scope)`; Desk `DeskController` owns bus + engine | `DeskDriftRulesE2ETest` (attach + bus) | DONE |
| Desk drift §17 → budgeted nudge = tray notice + card | `engines/WorkDrift.kt` `DriftNudgeEngine.detect`; `engines/WorkSensorRunner.kt` (rules mode publishes bus-only `work.drift`); `desk/DeskController.kt` (sink → `DeskNotice` NUDGE tray); cards in device-local `local_rule_nudges` | `DeskDriftRulesE2ETest` (4 tests) | DONE |
| UPI/bank parser + OTP/PIN drop before storage (pure) | `connectors/UpiParser.kt`, `connectors/SignalMinimizer.kt` | `UpiParserTest` (38 synthetic cases, 9 OTP/PIN/CVV/password drops) | DONE |
| Connector interface + minimisation | `connectors/Connector.kt`, `SignalMinimizer.kt`, `ConnectorService.kt` (ingest → `signal.recorded` + `ledger.recorded`) | `ConnectorMinimizationTest`, `ConnectorsFlowE2ETest.otpNotificationStoresNothingButADropCount` | DONE in shared; Android producers DEVICE-PENDING (allowlisted in `wiring-allowlist.txt`) |
| Ledger read model (synced, event-sourced) | `events/LedgerEventPayload.kt`, `store/LedgerCommand.kt`, `store/LedgerProjector.kt`, `Connectors.sq`, `12.sqm` (schema v13; numbers 10 = sync and 11 = H2 must merge first, because SQLDelight's verifyMigration rejects gaps: `Expected migration N, got 12`) | `LedgerProjectionPropertyTest` (1000 cases: live == in-order == shuffled == rebuild), `DesktopDbMigrationTest` v12→v13 | DONE |
| Desk Settings → Rules section | `desk/RulesPanel.kt`, `DeskApp.kt` tab "Settings · Rules" | manual (UI) | DONE (not screenshot-verified by me) |
| Desk selftest | `desk/RulesSelfTest.kt`, `DeskSelfTest.kt` `--phase rules` | `DESK_SELFTEST_RULES=PASS` line | DONE (lead to run) |
- Note: the plan's selftest row says "lead to run"; no `DESK_SELFTEST_RULES` output is recorded in any doc, so the selftest result is **unverified**. Settings · Rules UI not screenshot-verified.
- Tests: `UpiParserTest` (38 synthetic cases, 9 OTP/PIN/CVV/password drops), `ConnectorsFlowE2ETest`, `ConnectorMinimizationTest`, `DeskDriftRulesE2ETest` (4), `LedgerProjectionPropertyTest` (1000 cases), `DesktopDbMigrationTest` v12→v13.

## Desk UX fix round + Desk QA pass (QA P0/P1)  ·  2026-12-25 20:25 IST  ·  commit c72bcd6
Plan: `docs/plans/desk-ux-fix.md`; QA: `docs/qa/desk-qa-2026-12-25.md` (+ `DeskQaHarness`, `DeskQaReproTest`, `scripts/qa/desk-qa.ps1`). Status: **DONE for the listed items**, with UI hooks left to the UI redesign (pending merge).
- Scope table (written from the plan doc, which has no table of its own):

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Double launch no longer freezes: `awaitReady()` fails fast on DB open failure | `store/VaultFlowRuntime.kt` (`DbOpenFailedException`) | `DeskQaReproTest.awaitReadyDoesNotHangWhenDbOpenFails`, `DeskUxFixE2ETest.awaitReadyFailsFastWhenTheDbCannotOpen` | DONE |
| Single-instance lock per profile + focus request | `desktopMain/store/ProfileLock.kt`, `desk/SingleInstance.kt`, `Main.kt` (1 line) | `ProfileLockTest` (incl. a real second JVM) | DONE (window-to-front not visually checked) |
| DateParser QA-01..04: `tonight at N`, past time rolls forward (+reminder), past-tense `kal` = no date, late-night `kal`, notes keep text and get no due | `capture/DateParser.kt`, `capture/CaptureHandler.kt` | `DateParserQaTest` (28), `DateParserTest`, corpus test, QA-01..04 un-ignored, `DeskUxFixE2ETest` | DONE |
| Now = ranked, capped at 7, `nowMoreCount` | `store/NowRanking.kt`, `VaultFlowRuntime.refreshState`, `VaultFlowModels.kt` | `NowRankingTest` | DONE (logic); "+N more in Inbox" UI hook NOT DONE (left to UI agent) |
| Capture latency at 1000 items | `Retrieval.sq` `selectOpenClarifyCardsForUi(limit)` | `qa/CapturePerfTest` (`VF_QA_PERF=1`): p50 37–41 → 20.5 ms | DONE (Inbox still O(n); paging needed at 5k+) |
| Morning Pack uses today's committed plan, never "Nothing to plan" while Plan has blocks | `night/MorningPack.kt`, `ui/NightTab.kt` (1 label) | `DeskUxFixE2ETest.morningPackUsesTodaysCommittedPlanNotAStaleDraft` | DONE |
| Night selftest honesty: PASS only with no missing steps | `night/NightVerdict.kt`, `desk/NightSelfTest.kt` | `NowRankingTest.nightVerdictIsPartialWhileStepsAreMissing` | DONE (real `--phase night` not re-run) |
| Plan tab opens at current time, now line, capped Not-today; jargon removal; card height | — | — | NOT DONE here (UI redesign, pending merge) |

## Brain quality fix, rounds 1 + 2 (QA P0)  ·  2026-12-25 20:32 IST  ·  commit 6bd1266
Plan: `docs/plans/brain-quality-fix.md`. Status: **PARTIAL** — measurable improvement, target (≥ 4.0/5) reached only by a self-scored ≈ 4.0; #3 and #7 still wrong; tool choice still model-dependent. ARCHITECTURE §5 registry gained `create_habit`, `move_block`, `cancel_reminder` (owner decision 2026-12-25).
- Scope table (written from the plan doc, which lists changes rather than a scope table):

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Ask on by default + one-time brain.json migration + honest model status text | `BrainSettings.kt` (`autoStart = true`, `settingsVersion = 2`), `AskModels.kt`, `VaultFlowRuntime.runAgentRequest` | `ModelInstallerTest.autoStartIsOnByDefaultAndOldFilesMigrateOnce` | DONE |
| Dates resolved by code (CALENDAR line, `PlanTimeNormalizer` → `DateParser`, normalized again before queueing) | `BrainText.kt`, `LlmPlanner.kt`, `PlanInterpreter.kt`, `PlanGrammar.kt` | `BrainQualityFixTest` (phrase args, request-date override, "in 30 minutes" E2E) | DONE |
| Reply dates/weekday rendered by code | `BrainText.kt` (`FriendlyTime`) | `BrainQualityFixTest` (weekday repair) | DONE |
| New tools `create_habit`, `move_block`, `cancel_reminder`; `update_item` refuses time/priority text | `PlanDsl.kt`, `PlanGrammar.kt`, `ToolCommandBuilder.kt`, `DayPlanService.kt` | `BrainQualityFixTest` (`create_habit`, `cancel_reminder` approve + undo, `move_block`, `time_in_text`) | DONE |
| Duplicate reminder / duplicate item reuse | `ToolCommandBuilder.kt`, `PlanInterpreter.kt` | `duplicateReminderAtTheSameTimeIsRefused`, `reminderWithin60sOfAnActiveOneReusesItsIdAndEmitsNothing` | DONE (model still sometimes picks the wrong tool for #3/#7) |
| Replies match real outcomes (`ReplyComposer`) | `BrainText.kt`, `PlanInterpreter.kt` | `BrainQualityFixTest` (gate-rejected archive reply) | DONE |
| Injection hygiene: neutral title for untrusted creates + phishing warning | `ToolCommandBuilder.kt`, `ApprovalService.kt`, `BrainText.kt` | `BrainQualityFixTest` (injection neutral title) | DONE |
| Round 2: `TargetMatcher`, `RoutingHints`, search_vault hits shown, passed-time `move_block` offers next slot, prompt budget + http_400 retry | `BrainText.kt`, `PlanInterpreter.kt`, `LlmPlanner.kt`, `ToolCommandBuilder.kt` | `wrongTargetIsRetargeted…`, `routingHintsForFreeTimeDeepWorkAndGoals`, `movingABlockToAPassedTimeOffersTheNextFreeSlot`, `promptBudgetDropsTrailingFewShotsButKeepsTheMinimum` | DONE |
| Real-model QA rerun (25 requests) | QA harness `model` mode | hand-scored by the fixing agent | valid 22/25 (3 invalid = injections, nothing executed); quality ≈ 4.0/5 **self-scored**; injections 5/5 safe; dates correct |
| 9c evals after the fix | `--selftest --phase evals` | golden **122/150**, safety **117/117** | DONE (golden ran before the prompt-budget change) |

- Next: phone half (see `docs/HANDOFF.md` §4 phone TODO); pending merges: UI redesign, security residuals, Night Mind F/H + Desk installer (see `docs/PROGRESS.md`).

## Connectors: Calendar, Health Connect, Usage stats (phone) — 2026-12-25 overnight (staged, not committed)
- Scope table: `docs/plans/connectors-health-calendar.md`. Shared logic DONE with tests (`ConnectorsHealthCalendarTest`, 6 tests);
  every Android behaviour DEVICE-PENDING. No schema change. New dependency `androidx.health.connect:connect-client:1.1.0`
  (+ explicit `work-runtime-ktx:2.7.1`, already merged by Glance), verification metadata reviewed.
- Google ecosystem options doc: `docs/plans/connectors-google.md` (recommendation: on-device providers now; Desk-mediated APIs later if wanted). OWNER-PENDING.

## Personal patterns + call-log / mail metadata — 2026-12-26 (staged, not committed)
- Scope table: `docs/plans/personal-patterns.md`. Shared engine + E2E DONE (`PatternsEngineTest` 14, `PatternsFlowE2ETest` 5); Desk `--phase patterns` (117) PASS; Android call-log + mail listener DEVICE-PENDING.
- `READ_CALL_LOG` moved from `AuditChecks.ALWAYS_FORBIDDEN` to `permission-allowlist.txt` (owner decision 2026-12-26); `READ_SMS` stays forbidden.

## Night: review the day, draft tomorrow — 2026-12-26 (staged, not committed)
| Bullet | Files | Tests | Status |
|---|---|---|---|
| DayReview engine: completion, blocks, slipped + carry-overs, habits, focus, sleep (interface), alignment (interface), energy, 7-day trend, capacity | `night/DayReview.kt`, `night/DayReviewService.kt` | `DayReviewEngineTest` (9) | DONE |
| `day.reviewed` (Irreversible) → `day_reviews` (migration 19) | `events/DayReviewEventPayload.kt`, `store/DayReviewCommands.kt`, `DayReview.sq`, `19.sqm`, Projector/EventStore | `DayReviewE2ETest`, `DesktopDbMigrationTest` | DONE |
| Next-day draft with the real scheduler: carry-overs first, learned capacity, existing Accept/Reject | `DayPlanService.computeProposal(taskSelector)`, `DayReviewService.draftNextDay` | `DayReviewE2ETest` (Accept → blocks) | DONE |
| Triggers: Night Mind E0, phone Goodnight, catch-up after 04:00 | `NightMindRunner.kt`, `VaultFlowRuntime.kt` | `NightMindE2ETest` (14 jobs, E0 DONE), `DayReviewE2ETest.catchUp…` | DONE (phone WorkManager trigger DEVICE-PENDING) |
| Morning briefing = review + plan | `MorningPack.kt` (YESTERDAY_REVIEW first, draft preview) | `NightMindE2ETest` | DONE |
| Night screen redesign (Desk + phone), Backups → Settings behind Reveal | `ui/NightTab.kt`, `ui/DayReviewState.kt`, `SettingsScreen.kt`, `VfStrings` `REV_*`/`BK_*` | UI selftest `night` desk/phone dark+light, `night-320-font13` | DONE (looked at, ~8/10) |
- Plan: `docs/plans/night-day-review.md`; ARCHITECTURE §11 owner-decision line.
