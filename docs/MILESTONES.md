# VaultFlow Milestones Log
Append one entry per completed slice. Never edit past entries.

Template:
## Slice N — <title>  ·  <YYYY-MM-DD HH:mm IST>  ·  commit <short-hash>
- Built: <bullet list of what now works>
- Files/modules touched: <list>
- Tests: <counts, all passing? key test names>
- Acceptance check: <each DONE WHEN item → PASS/FAIL + evidence>
- New dependencies: <name:version — why>  (or "none")
- Security checks: verifyNoInternet PASS · no telemetry deps · no state bypassing EventStore
- Known issues / TODO: <list>
- Next: <next slice>

## Slice 1 — Project skeleton  ·  2026-12-24 23:36 IST  ·  commit (see git log: feat(slice 1): project skeleton)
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
