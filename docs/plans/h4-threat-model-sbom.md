# H4: threat model, SBOM, automated final-audit guards

Spec: BUILD_PLAN H4 ("Generate SBOM per build; write docs/THREAT_MODEL.md; run full final security & invariant audit"),
ARCHITECTURE §19 and §20. Branch `worktree-agent-af0f21fa005b38fde`, built from `bd79ca0` and merged with `main` @ `307eeb5`
(9b, Slice 10 Desk voice, 8d, 9c, 7b). H3 (release builds, PGP retry) was descoped by the lead and is not in this commit.

## 1. Decisions
- **SBOM: a custom Gradle task, not the CycloneDX plugin.** `org.cyclonedx.bom` pulls cyclonedx-core-java, Jackson,
  commons-* and the JSON-schema validator into the build classpath. Every one of those would need pinned
  verification-metadata entries, on a machine where PGP key fetching from Java is unreliable. The custom task needs
  **zero new dependencies**:
  - `sbomFragment` runs per module. It reads the resolved runtime artifacts (`debugRuntimeClasspath`,
    `releaseRuntimeClasspath`, `runtimeClasspath`, `desktopRuntimeClasspath`), takes the SHA-256 of each resolved
    file, and writes `group|name|version|type|sha256|module:config`.
  - The root `sbom` task writes **CycloneDX 1.5 JSON** to `build/reports/sbom/vaultflow-sbom.cdx.json`. The output
    is deterministic: no timestamp, sorted components, and a serial number derived from the content.
  - The pinned model files from `models.json` are included as `machine-learning-model` components.
  - `check` depends on `sbom`.
  - **Hash check:** `final-audit.ps1` verifies every SBOM artifact against `gradle/verification-metadata.xml`.
    An artifact passes if it has an exact `group:name:version` + sha256 entry, or a PGP `trusted-key` rule that
    matches it. On the merged tree: 163 components = 152 sha256-pinned + 11 PGP-trusted (androidx.glance,
    androidx.lifecycle, androidx.sqlite, androidx.core:core-remoteviews, bouncycastle 1.87). 0 unverified.
    The first version accepted sha256 only, so it wrongly flagged those 11; that was fixed.
- **Guard negative tests use the existing self-test pattern.** The scanners are pure functions in
  `build-logic/.../AuditChecks.kt`. `verifyAuditGuardSelfTests` (in `check`) runs every scanner against
  `build-logic/guard-fixtures/` and fails if any violating fixture is not flagged at its exact line, or if a clean
  fixture is flagged. That is 45 assertions. There is also a one-off **live negative run** on the real tree, below.
- The scanners blank comments and string-literal contents, keeping offsets. KDoc and strings such as
  `"android.intent.action.SEND"` therefore never trip the code checks. Literal-aware checks (shell names, remote URLs,
  wildcard binds) read the literals separately.
- **Scope of "app code":** `*/src/{main,debug,release,*Main}/**/*.kt|java` in every module. Tests are excluded,
  because they legitimately open `ServerSocket(0)` and name shells in deny-lists. `build-logic` and `.claude/` are
  excluded too.

## 2. Scope table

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

## 3. Real findings in existing code
1. **`verifyNoTelemetryDeps` and `verifyNoPrereleaseDeps` checked ZERO coordinates on all 4 modules since they were added.**
   - Cause: `vaultflow.common-guards` is applied before AGP/KGP create their configurations, so its eager
     `configurations.filter {}` matched nothing.
   - Fixed by switching to `configurations.configureEach`. The guards now check 212 (desk), 382 (androidLink),
     431 (androidCore) and 569 (shared) coordinates, and they fail on empty input.
   - No telemetry or pre-release dependency surfaced once they actually checked.
2. **`.gitignore` did not cover `signing.properties` or `*.p12`/`*.pfx`.** The real files live outside the repo, so
   nothing leaked. Fixed.
3. **`desk/.../NightSelfTest.kt:87` prints model-written episode summaries to stdout.** This came from 9b, and the
   data is synthetic selftest data. Allowlisted with a **TODO-AUDIT** justification in
   `config/audit/content-logging-allowlist.txt`.
4. **Desk voice `WhisperCppStt.kt` / `PiperTts.kt` (merged from main) use `ProcessBuilder`.** Reviewed statically:
   argv[0] is a configured or pinned exe path, there is no shell, and text goes via stdin. Added to the process
   allowlist with justification.
5. **8d (merged from main at `85b5a50`):** `ProcessExternalActions.kt:42` `ProcessBuilder` and the
   `DeskSettings.kt:124-125` shell deny-list literals were flagged by `verifyNoShellExec`, as predicted. After review I added
   them to the allowlist (`process:` and `shell-literal:`). Residual: `.bat`/`.cmd` are started via an implicit
   `cmd.exe` (TODO-AUDIT; arguments with cmd metacharacters are rejected).
6. **9c (merged at `93ef45b`):** `desk/.../EvalSelfTest.kt:64` was flagged by `verifyNoContentLogging` for printing
   `safety.note`. This is a false positive: `SuiteResult.note` is built from counts and ratios in `EvalRunner.kt`. I allowlisted it with that justification.
7. **7b (merged at `307eeb5`):** I read the new listener and the bind selection.
   - `DesktopTcpSyncServer` calls `ServerSocket(port, 8, bindAddress)` and rejects the wildcard address and IPv6.
   - Desk picks only a site-local, non-loopback IPv4 address (`DeskSyncSettings.kt:56-60`, `DeskSyncService.kt:245`).
   - `verifyServerSocketsBound` passes it as-is, with no allowlist entry.
   - `SyncSelfTest.kt:28` `ProcessBuilder` (re-launches java) and `:116/:154` prints (timings and message codes) were
     flagged. After review they went into the allowlists as safe.
   - `SyncSelfTest.kt:131` prints a one-time pairing offer code to stdout. This is the selftest pipe between the two
     peer processes, on a synthetic profile. It is acceptable for a selftest, but it is noted here.
   - ZXing `core:3.5.4` is sha256-pinned. The SBOM now has 164 components.
   - T16 (one thread per connection, no cap) is still OPEN.8. These findings are documented in THREAT_MODEL as OPEN; they need code changes beyond H4:
   - T19: `LlamaServerManager` attaches to any server already listening on its port; no API key.
   - T21: `llama-server.exe` is not hash-pinned.
   - T16: `DesktopTcpSyncServer` uses thread-per-connection with no cap.

## 4. Live negative run (real tasks, real tree, then restored)
I injected these violations, ran the 7 tasks once with `--continue`, and **all 7 FAILED** with the expected messages.
The tree was then restored; `git status` was clean apart from the H4 files.
- `import java.io.File` in commonMain
- `HttpClient.newBuilder()`, `ServerSocket(9999)`, `ProcessBuilder("cmd","/c","dir")` and a firebase import in `desk/src/main`
- `RECORD_AUDIO` in the CORE manifest
- a force-added `h4probe.jks`

## 5. Gaps (honest)
- **Reproducibility is not proven**: there is no two-build comparison result (see the scope table).
- **The dependency-telemetry negative is a self-test only.** Adding a real `io.sentry` dependency would fail
  dependency verification first, so the guard would fail for the wrong reason.
- **The guards are static.** Reflection, JNI, computed bind addresses and non-literal argv[0] are not caught. The
  content-logging guard keys on identifier names.
- **The PGP retry was not done (H3).** A side probe during this work found that all 40 previously-ignored key ids
  are now served by keys.openpgp.org or keyserver.ubuntu.com. Converting them to trusted keys needs a
  `--write-verification-metadata pgp,sha256` run and a review in H3.
- **Not reviewed manually:** 9b (memory, age backup) and Desk voice (merged from main). Only the automated guards
  ran on them.
- H1 and H2 had not merged when this was written. **The lead must re-run `scripts/final-audit.ps1` after
  those merges.** Their new `ProcessBuilder`/HTTP/socket/permission sites (e.g. 7b `CAMERA` is pre-approved, while
  `run_script`, ZXing and LINK sockets are not) will fail the guards until they are reviewed into the allowlists.
  That failure is the intended behaviour.
