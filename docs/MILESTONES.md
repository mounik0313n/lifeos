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
