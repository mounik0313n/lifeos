# Night Mind steps F + H wiring, and the Desk installer (app image)

Date: 2026-12-25 · Scope: wire Night Mind DAG steps F (judge) and H (eval gates → shadow/canary/promote/rollback)
to the real Slice 9c entry points, and produce a runnable Windows Desk build that needs no Gradle.

## Design

### F + H (ARCHITECTURE §11, §15)
- New contract `NightSelfUpdate` in `shared/night/NightContracts.kt` (`judge`, `pendingGates`, `evalGates`),
  plus `NightJudgeResult` / `NightGatesResult` / `NightPendingGates`. Results hold counts, version ids and codes only, never content.
- `NightWiring.selfUpdate` (default null). `VaultFlowRuntime.effectiveNightWiring()` fills it with
  `RuntimeNightSelfUpdate`, which calls the real 9c entry points: `judgeRecentRuns`, `runBrainGates`, `advanceBrainStages`.
  Desk (`NightDesk.kt`) needs no change: the runtime is the composition root for the brain.
- Step F calls `judgeRecentRuns(sinceMs = IST start of the night's day)`. The Judge is structural (no LLM), so it
  runs even when the brain is down. It returns `done` with the counts and the new candidate ids.
- Step H:
  1. counts pending candidates (this node, `candidate` stage, no gate report) and splits them by "needs the LLM":
     prompt and few-shot candidates need it, Reflex heads and model files do not;
  2. acquires the brain session (`BrainControlNightSession`: llama-server) **only** if an LLM candidate is pending;
  3. gates every candidate it can. If the LLM is down, planner candidates are **held**: they stay candidates with no
     report and are never rejected for an outage;
  4. always runs `advanceBrainStages(now)`;
  5. reports `unavailable` ("brain unavailable: N planner candidate(s) held …") if anything was held, otherwise `done`.
  It never reports PASS or `done` for gates that did not run.
- Self-update service cannot be built (no planner interpreter) → F/H `unavailable`. Errors inside the 9c code
  propagate: the job fails (max 1 attempt) and is never `done`.

### Installer
- `:desk:createDistributable` builds a jpackage **app image** (`VaultFlow.exe` plus a bundled runtime). It needs no WiX.
  `packageMsi` needs the WiX toolset, which the Compose Gradle plugin downloads from the internet. **Not run:
  the owner must OK the WiX download first.**
- jpackage module list, from `:desk:suggestRuntimeModules` (jdeps): `java.desktop`, `java.instrument`, `java.naming`, `java.net.http`,
  `java.sql`, `jdk.unsupported`. **Finding:** before this change the list was only `java.net.http` and `java.desktop`.
  `java.sql` was missing, so the packaged app could not have opened its SQLCipher DB through the JDBC driver.
- **Finding:** on Windows, Compose 1.13 makes `createDistributable` depend on the root `:downloadWix` / `:unzipWix` tasks too,
  even though a jpackage `app-image` does not use WiX. The build therefore runs with those tasks excluded and offline:
  `.\gradlew.bat :desk:createDistributable -x :downloadWix -x :unzipWix --offline`. Nothing was downloaded.
  The jpackage task also validates that `build/wix311` exists, so an **empty** placeholder directory is created first.
  An app image never invokes WiX.
- `checkRuntime` resolves the Compose plugin's own `gradle-plugin-internal-jdk-version-probe:1.13.0`. Its jar and module
  sha256 (from the local Gradle cache, same pinned Compose 1.13.0) were added to `gradle/verification-metadata.xml`.
  This is a build-tool artifact of an already-pinned plugin, not an app dependency. The lead should still review it.

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| F calls the real 9c Judge (`judgeRecentRuns`) | `shared/.../night/NightContracts.kt`, `NightMindRunner.kt`, `store/VaultFlowRuntime.kt` | `NightSelfUpdateE2ETest.judgeProposesCandidateAndEvalGatesGateThenAdvanceIt` | DONE |
| H calls `runBrainGates` + `advanceBrainStages` | same | same test (night 1 gates the few-shot: 150/150 golden, awaiting owner; night 2 moves shadow → canary) | DONE |
| `not_implemented` removed for F/H | `NightMindRunner.kt` | `NightMindE2ETest` now asserts F/H `done` | DONE |
| Brain unavailable → `unavailable` with a reason, never PASS; planner candidates held, not rejected | `NightMindRunner.kt`, `VaultFlowRuntime.kt` | `NightSelfUpdateE2ETest.brainDownHoldsPlannerCandidatesAndReportsUnavailableNeverPass` | DONE |
| Night selftest prints F/H states | `desk/.../NightSelfTest.kt` (`NIGHT_9C judge=… gates=…`) | compile only (real-GPU `night` phase not re-run here) | PARTIAL |
| Desk runnable build without Gradle | `desk/build.gradle.kts` (modules), `gradle/verification-metadata.xml` (probe checksum) | `createDistributable` + exe smoke test (below) | DONE (app image, unsigned) |
| MSI | — | — | OWNER-PENDING (WiX download needs the owner's OK) |
| Docs: Install / run | `docs/HANDOFF.md` §5 | — | DONE |

## Results
- Tests (targeted, `--max-workers=2`): `:shared:desktopTest --tests NightSelfUpdateE2ETest --tests NightMindE2ETest --tests SelfUpdateE2ETest`
  gave 8/8 PASS (2 + 1 + 5). The full `check` was not run (the lead runs it).
- Night 1 (test): `F-judge done: judged 1 run(s) …; few-shot proposed; 1 candidate(s)` and
  `H-eval-gates done: gated 1 candidate(s): 1 passed, 0 blocked` (150/150 golden; the candidate waits for the owner).
  After owner approval and shadow samples, night 2 gave `F … few-shot refused:few_shot_in_flight` and `H … 1 stage change(s)`,
  moving the candidate shadow → canary.
- Brain down (test): `H-eval-gates unavailable: brain unavailable: 1 planner candidate(s) held for gates (not rejected)`.
  The candidate stays `candidate` with no report.
- **9c fix found by the night loop:** the Judge re-proposed the same few-shot pattern every night, and that superseded
  (REJECTED) the candidate already in shadow, so a few-shot could never reach canary. `SelfUpdateService.judgeAndPropose`
  now refuses with `few_shot_in_flight` while a few-shot of this node is a candidate, in shadow or in canary.
- App image: `desk\build\compose\binaries\main\app\VaultFlow\VaultFlow.exe` (exe 540,672 bytes; image 153.4 MB, 240 files).
  Runtime modules: java.base, java.datatransfer, java.xml, java.prefs, java.desktop, java.instrument, java.logging,
  java.security.sasl, java.naming, java.net.http, java.transaction.xa, java.sql, jdk.crypto.ec, jdk.unsupported.
- Smoke test (temp profile `%TEMP%\vf-smoke-b5a0243e`, never `%APPDATA%\VaultFlow`):
  `--selftest --phase 1` exited 0 with `DESK_SELFTEST_PHASE1=PASS db=…\vf-smoke-b5a0243e\vaultflow.db`.
  `--phase 2` (fresh process) exited 0 with `DESK_SELFTEST_PHASE2=PASS items=1 events=2`. The temp profile holds
  `vaultflow.db` (442,368 bytes) and `node_id.txt`.

## Honest gaps
- **Degraded brain:** if llama-server is READY but fails partway through the planner suites, 9c's own gate logic
  records failing suites and rejects the candidate. Step H only detects "LLM down at acquire time", not mid-run crashes.
- Step F's lookback starts at 00:00 IST of the night's day and has no upper bound. A run made between 00:00 and the night
  start (for example a 01:00 night) is judged by that night and again by the next one. The 9c Judge then proposes again
  only if that tool pattern is still not covered by the *active* few-shots, so a duplicate few-shot candidate is possible in that edge case.
- The `night` Desk selftest phase (real GPU) was not re-run in this task. Only the new output line was added.
- The app image is unsigned (H3), and `packageVersion` stays 0.1.0. The GUI (non-selftest) launch of the packaged exe was not exercised.
  Only selftest phases 1 and 2 ran (SQLCipher DB create + reopen).
- The few-shot `in_flight` guard means a candidate awaiting the owner blocks new Judge few-shots until the owner approves or rejects it (conservative).
