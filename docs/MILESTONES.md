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
