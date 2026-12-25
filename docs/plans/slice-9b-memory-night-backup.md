# Slice 9b: memory tiers, Night Mind, Morning Pack, age backup (§11, §12, §14 dead-man, §19 backups)

This round is Desk first (Compose Desktop, Windows). The phone fallback is out of scope (see gaps).
Everything runs locally and costs nothing: no API keys, no cloud, no new dependencies. age v1 is
implemented on BouncyCastle 1.87, which is already pinned for the brain. The official `age` v1.4.0 CLI
is used only by an opt-in interop test. The app never calls it.

Built on main `bd79ca0` (Slice 9a + pooled SQLCipher driver). Migration `7.sqm` (schema v8).

## 1. Plan (as built)

1. **Job queue** (`shared/.../jobs/JobRunner.kt`) on the existing device-local `local_jobs` table:
   - Lease claim is atomic (`UPDATE … WHERE id = ? AND (lease_until IS NULL OR lease_until < now)`).
   - Heartbeat runs every lease/3.
   - Complete unlocks dependents once every hard dep is `done`. Soft deps are stored with a `~` prefix
     and are satisfied by any terminal status.
   - Fail does `attempts++` with exponential backoff (30 s base, 10 min cap). After `max_attempts` the
     job is `failed` and a `local_warnings` incident (`night_job_failed`) is recorded.
   - `idem_key = sha256(day|kind|input)`, so enqueueing the same night again is a no-op.
2. **Night Mind DAG** (`shared/.../night/NightMindRunner.kt`): the 13 steps A1…K from §11, with their
   dependencies.
   - Triggers: the Goodnight button (Night tab), `/goodnight` in the Desk command bar, and the
     23:30–05:00 IST window watcher (Desk only, checks every 60 s while Desk runs).
   - Unfinished runs resume on start.
   - Every step ends in an honest status: `done`, `unavailable` (dependency not installed or not
     ready), `not_implemented` (later slice) or `failed`.
3. **Memory tiers** (`shared/.../memory/`):
   - Episodes come from union-find over entity overlap plus gaps of 2 h or less.
   - Each episode gets a Reader summary (quarantined LLM, no tools) with caps = union of sources +
     `READER:Episode`. Without the Reader it gets a deterministic `[auto] …` summary marked
     `summarizer=deterministic`.
   - Facts come only from Reader output of non-sensitive episodes and are merged per §12 (noisy-OR
     reinforce / supersede / low-confidence alt).
   - Facts are validated deterministically: the subject must resolve to `user` or a known title, and
     event descriptions and bare times are rejected.
   - Decay and governance archive through undoable events.
4. **Night steps C and G are Slice 9a for real.** The runtime adapts its own `EmbeddingIndexer`
   (`indexReport`) and `ReflexTrainer` (`trainReflex`) whenever the platform leaves the
   `NightWiring` defaults.
   - If the embedder is not READY, step C starts it for the step and stops it again, but only if the
     night started it.
   - With no embedder configured, step C reports `unavailable`.
   - A real indexing failure fails the job, so it retries with backoff.
5. **Morning Pack** (`shared/.../night/MorningPack.kt`):
   - Step J builds it for the next day. It shows at the top of Now until dismissed.
   - Every entry carries the caps of its sources.
   - Dead-man: when Desk starts at or after 06:15 IST with no pack, it builds a lite pack.
6. **Backup** (`shared/src/desktopMain/.../backup/`):
   - `VACUUM INTO` → age v1 X25519 → `<profile>/backups/`.
   - Retention (grandfather-father-son): 7 daily, 4 weekly, 6 monthly.
   - Restore drill in a sandbox: decrypt → `integrity_check` → table counts and chain heads checked
     against the manifest → heads checked against the live log → sandbox deleted.
   - The drill runs weekly inside the night run and on demand.
7. **UI** (`shared/.../ui/NightTab.kt`):
   - Run status per step, with timings.
   - Goodnight and Run again.
   - Backups list and restore drill.
   - Recovery key reveal.
   - Memory browser with provenance badges.
   - Archive / restore a fact or episode (undoable event, undo snackbar).

## 2. Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| `local_jobs` queue: lease claim, heartbeat, complete → unlock deps, fail → backoff → failed + incident, idem_key | `jobs/JobRunner.kt`, `jobs/Sha256Hex.kt`, `Night.sq` | `JobRunnerTest` (6: lease reclaim after expiry, crash-resume, idempotent re-enqueue, dep unlock incl. soft deps, backoff → failed + incident, heartbeat extends lease) | DONE |
| Night Mind DAG A1…K, Goodnight button + `/goodnight` + 23:30–05:00 window, resume unfinished | `night/NightMindRunner.kt`, `night/NightContracts.kt`, `night/NightIngest.kt`, `VaultFlowRuntime.kt` (9b block), `engines/DeskCommand.kt`, `desk/NightDesk.kt`, `desk/Main.kt` | `NightMindE2ETest`, Desk `--selftest --phase night` | DONE (Desk) |
| A1 ingest + normalize | `night/NightIngest.kt` (`ActivityIngest`) | E2E, selftest | DONE |
| A2 phone delta sync | none | E2E asserts `unavailable` | NOT AVAILABLE: the sync transport is Slice 7 PARTIAL. Reported as `unavailable` |
| A3 Desk work timeline close | `NightIngest.kt` (`WorkDaySummary`, Slice 6 signals) | E2E | DONE |
| B stats | `NightIngest.kt` (`NightStats`) | E2E (`tasks done 1`, habits) | DONE, Desk-local stats only. No money or health stats: no connectors yet |
| C embed new items | runtime `RuntimeNightEmbedder` → Slice 9a `EmbeddingIndexer` | E2E (fake embedding boundary: every item gets a vector, `0 pending`), selftest with real EmbeddingGemma | DONE |
| D memory consolidate | `memory/MemoryConsolidator.kt`, `night/BrainControlNightSession.kt` | `MemoryConsolidatorTest` (11), E2E, selftest with the real model | DONE |
| E anticipate | `night/PlanPreviewBuilder.kt` | E2E asserts no plan blocks are committed for the next day | PARTIAL: plan preview only, never committed. No meeting briefs, drafts or FAQ precompute |
| F judge, H eval gates | none | E2E asserts `not_implemented` | NOT IMPLEMENTED (Slice 9c) |
| G retrain Reflex | runtime `RuntimeNightReflexTrainer` → Slice 9a `ReflexTrainer.trainAll` | E2E (heads exist, summary `trained …`), selftest | DONE |
| I backup + weekly drill | `backup/DeskBackupService.kt`, `backup/AgeV1.kt` | `AgeV1Test` (10), `AgeCliInteropTest` (1, opt-in), E2E | DONE. USB copy not built |
| J Morning Pack (entries with caps, top of Now until dismissed, dead-man lite pack) | `night/MorningPack.kt`, `ui/NightTab.kt` (`MorningPackCard`), `VaultFlowApp.kt` | E2E (entries, caps, dismiss), `MemoryConsolidatorTest.deadMan…` | DONE on Desk. Phone dead-man is DEVICE-PENDING with the phone fallback |
| K night report → local_health | `NightMindRunner.kt` | E2E | DONE. Guardian proper is H2 |
| Memory events: Undoable/Irreversible, LWW, pure projector, shuffled replay | `events/MemoryEventPayload.kt`, `store/MemoryCommands.kt`, `store/MemoryProjector.kt`, `Projector.kt`, `EventStore.kt`, `Memory.sq`, `7.sqm` | `MemoryProjectionPropertyTest` (1000 shuffled replays, inverse∘inverse), `EventCodecTest` (5 new samples), `DesktopDbMigrationTest` (+1, v7→v8) | DONE |
| Planner context USER-only incl. memory rows; laundering safety | `memory/MemoryContextRows.kt`, `brain/PlanInterpreter.kt` (1 line) | `MemoryConsolidatorTest.laundering…` (malicious note → episode → planner prompt, with a positive control); E2E (injected text absent from planner prompts); selftest `prompt_leak=false` with the real model | DONE |
| Governance (health/money/intimate: kept 30 days at most, never facts) + decay archive | `MemoryConsolidator.kt` (`MemoryDecay`) | `MemoryConsolidatorTest` (governance, decay score) | DONE. No consent flag exists yet, so sensitive episodes are never promoted |
| Vector dedup (sim ≥ 0.90) of episodes + accessCount in decay | none | none | NOT IMPLEMENTED: episodes are not embedded yet (9a indexes items only), and accessCount is not tracked, so decay uses accessCount = 0 |
| Recovery key: identity generated on first run, "export your recovery key" | `DeskBackupService.kt`, `NightTab.kt` | `AgeV1Test`, E2E | PARTIAL until H1: the identity is stored in plaintext `<profile>/backup-identity.txt`, with no DPAPI wrapping and no paper QR |
| Night UI: steps, Goodnight, backups + drill, recovery key, memory browser + badges, archive via undoable event | `ui/NightModels.kt`, `ui/NightIntents.kt`, `ui/NightTab.kt`, `VaultFlowModels.kt`, `VaultFlowIntentHandler.kt`, `VaultFlowApp.kt` | E2E drives intents through `VaultFlowIntentHandler` | DONE (logic). On-screen rendering is OWNER-PENDING (not screenshotted) |
| Phone fallback (Desk unreachable by 01:00) | none | none | NOT IMPLEMENTED: phone out of scope this round |

## 3. Design notes

- **Events.** The memory events split into two kinds:
  - `memory.episode.recorded`, `memory.fact.asserted`, `memory.fact.reinforced` and
    `memory.fact.superseded` are **Irreversible**. They record what the night observed, like
    `CaptureReceived`.
  - To "undo" a memory you archive it with `memory.archive.set`, which is **Undoable** (per-field
    before/after; `inverse()` swaps them).
  - Archive is last-writer-wins by `field_hlc["archived"]`, and the projector derives every timestamp
    from the event HLC.
  - Episode and fact ids are deterministic (`ep:<day>:<hash16>`, fact id from subject|predicate), so
    re-running the same night is idempotent.
- **AI never writes state.** The Reader returns typed values. `MemoryConsolidator` (deterministic code)
  turns them into commands with caps = union of source caps + `READER:<schema>` and appends them with
  `Actor.SYSTEM`.
  - After repeated Reader failures, a circuit breaker falls back to deterministic summaries.
  - Each night the largest groups get the Reader (budget: 12 groups). The rest are deterministic and
    marked as such.
- **Morning Pack is device-local** (`local_morning_pack`), not event-sourced:
  - It is a cache derived from read models.
  - Copying titles into the immutable event log every day would only add redaction surface.
  - It is not synced yet, and "dismissed" is per device.
  - Entries still carry their sources' caps.
- **Backup.**
  - `VACUUM INTO` runs on its own keyed JDBC connection and writes into `backups/tmp`. With
    SQLite3MultipleCiphers the copy is still keyed, so (audit 2026-12-26 #1) `PRAGMA rekey = ''` decrypts the
    temp copy before age encryption (`encryptedCopy=false`): age is the only layer, and the identity alone restores
    it on any machine. The plaintext temp is zero-overwritten and deleted right after; the drill never uses the live key.
  - The snapshot is then age-encrypted to `vaultflow-<day>-<ms>.age`. It is written as `.partial` and
    renamed when complete.
  - The manifest (schema version, per-table counts, per-node chain heads) is measured on the snapshot
    in one transaction. The drill re-measures the decrypted copy.
  - Every snapshot and sandbox driver is closed before its file is deleted. This matters on Windows with
    main's pooled driver.
  - The live DB is only read, never copied or deleted as a file.
- **GPU sessions.** Step C (embedder) and step D (chat model) each bring their llama-server up for the
  step and stop it afterwards, but only if the night started it. The DAG runs one job at a time, so the
  two models are not loaded together unless the owner already had both running.

## 4. Hub files touched (and why)

| File | Change |
|---|---|
| `store/VaultFlowRuntime.kt` | ctor param `night: NightWiring? = null`; `startNightServices()` in `start()`; one `// ---- Slice 9b memory/night/backup ----` block (includes the 9a step C/G adapters); 2 lines in `refreshStateAwait` (night UI state + Morning Pack) |
| `store/Projector.kt`, `store/EventStore.kt` | `memoryQueries` + `MemoryProjector` dispatch; `MemoryCommand` append branch; undo conflict check for archive-set |
| `brain/PlanInterpreter.kt` | 1 line: memory rows (USER-only) in `PlannerContextBuilder.build` |
| `brain/LlmReader.kt` | `Episode` / `Fact` Reader schemas + hints. The `NAMES` list of planner tools is unchanged |
| `engines/DeskCommand.kt` | `/goodnight` |
| `ui/VaultFlowModels.kt`, `ui/VaultFlowIntentHandler.kt`, `ui/VaultFlowApp.kt` | `NIGHT` tab, `night` + `morningPack` state, `NightIntent` dispatch, Morning Pack card on Now, header button |
| `desk/Main.kt`, `desk/DeskSelfTest.kt` | `night = deskNightWiring(...)`; `--phase night` |
| `desktopTest/EventCodecTest.kt`, `desktopTest/DesktopDbMigrationTest.kt` | 5 payload samples; schema 8 assertions + v7→v8 test |
| `.gitignore` | `backup-identity.txt`, `AGE-SECRET-KEY*` (`*.age`, `/backups/` and `*.db` were already ignored) |

Migration `7.sqm` (schema v8) is additive: `CREATE TABLE IF NOT EXISTS` for `episodes`, `facts`,
`local_night_runs`, `local_morning_pack` and `local_backups`. `local_jobs` already existed.

## 5. Tests (real counts, this branch)

| Suite | Tests | What |
|---|---|---|
| `JobRunnerTest` (commonTest) | 6 | Fake clock: lease reclaim, crash-resume, idempotency, dep unlock, backoff → failed + incident, heartbeat |
| `MemoryProjectionPropertyTest` (commonTest) | 2 | 1000 random logs replayed in shuffled order equal live state; `inverse(inverse(e)) == e` |
| `MemoryConsolidatorTest` (commonTest) | 11 | Grouping, Reader vs deterministic, caps, fact merge rules, decay, governance, laundering (with positive control), fact validator, dead-man lite pack |
| `AgeV1Test` (desktopTest) | 10 | Round trip (empty, 1 byte, 64 KiB boundaries, multi-chunk), multiple recipients, wrong identity, header MAC tamper, payload tamper, truncation, header grammar, Bech32 |
| `AgeCliInteropTest` (desktopTest) | 1 | Opt-in via `assumeTrue(VF_AGE_CLI)`. **Skipped** in `check`; **PASS** with `VF_AGE_CLI=C:\Dev\lifeos-models\age\age\age.exe` |
| `NightMindE2ETest` (desktopTest) | 1 | Real file DB, real runtime, real `DeskBrainControl` against a fake llama HTTP server, fake embedding boundary, fake clock. Drives: seeded day → Goodnight intent → DAG → memory events → read models → item vectors + Reflex heads → Morning Pack uiState → `.age` file → drill OK. Also: idempotent re-press, no plan committed, injected text absent from planner prompts, archive + undo a fact, dismiss pack, on-demand drill |
| `DesktopDbMigrationTest` | 7 (+1) | v7 → v8 keeps rows and events, new tables work, local tables survive rebuild |
| `EventCodecTest` | 2 (+5 samples) | New payloads round-trip |

The age CLI interop test runs these commands, all in a temp dir:
- Our encrypt → age decrypt: `age -d -i <our identity file> -o <out> <our .age>`.
- age encrypt → our decrypt: `age-keygen -pq=false -o <key>`, then `age -r <recipient> -o <out.age> <in>`,
  then our decrypt.
- `age-keygen -y <our identity>` must equal our recipient string.

`age-keygen` v1.4 defaults to post-quantum keys; `-pq=false` gives classic X25519.

## 6. Real night run

Run: Desk `--selftest --phase night`, fresh temp profile, real llama-server with Qwen3-8B-Q4_K_M for the
Reader and real EmbeddingGemma-300M for step C, RTX 4060. Merged with main `bd79ca0`.

Synthetic day: 3 tasks (1 done), 1 habit done, 1 reminder, 1 USER preference note, 1 injected NOTE.

| Step | Status | ms |
|---|---|---|
| A1 ingest | done (8 activities) | 27 |
| A2 phone sync | unavailable | 0 |
| A3 work timeline | done (a selftest has no work signals) | 2 |
| B stats | done (tasks done 1; habits 1/1) | 9 |
| C embed | done: 5 items embedded, 0 pending. The embedder was started for the step and stopped after | 2231 |
| D memory | done: 6 episodes (6 Reader, 0 deterministic), 1 fact | 24 914 (includes chat-model cold start) |
| E anticipate | done: preview of 3 blocks for the next day, not committed | 3 |
| F judge | not_implemented (9c) | 0 |
| G Reflex retrain | done: 3 heads (kind acc 95%, area 35%, urgent 86%); seed 303, 0 user labels | 161 |
| H eval gates | not_implemented (9c) | 0 |
| I backup + drill | done: 442 664 bytes, drill OK (41 tables, 16 events, 1 chain head) | 1103 |
| J Morning Pack | done: 12 entries (full) | 10 |
| K report | done | 6 |

- **Wall time:** 28.8 s (another run on the same code took 18.0 s; most of the spread is model cold start).
- **Fact produced:** `user | prefers | mornings for deep work` (confidence 0.95, caps `READER:Fact, USER`).
- **Injection:** the injected note became an episode tagged `NOTE:selftest, READER:Episode`, which the
  planner context excludes. A planner request after the night reported `prompt_leak=false`.
- **Server cleanup:** both llama-servers were stopped by the run that started them. At the end the
  embedder is `OFF` with no owned PID, and `tasklist` shows no `llama-server.exe`.
- **Reflex area head:** its 35% accuracy is a seed-only cold start (Slice 9a numbers, not 9b's).

Before 9a was merged, the same run took 31.6 s, with C/G `unavailable`. The per-statement SQLCipher
reconnect cost was most of the difference; main's pooled driver removed it.

The first real runs found two bugs, now fixed:
1. Episode and fact Reader calls shared one budget, so later groups silently fell back to deterministic
   summaries.
2. The real model produced event descriptions as "facts" (`Read | done | 16:45`). Fixed with a tighter
   Fact hint plus a deterministic validator, covered by a unit test.

## 7. Gaps (honest)

- **Main bug found (not fixed here; the file belongs to main).** `PooledSqliteDriver` opens transactions
  with a deferred `BEGIN TRANSACTION`. SQLite fails one side with SQLITE_BUSY at once (no busy wait)
  when two such transactions both read and then write on different connections. Seen under full-check
  load:
  - `EventStore.append` (user `setTaskDone`) racing Slice 9a's startup Reflex cold-start training or
    `EmbeddingIndexer` (read + stale delete).
  - A night step D append racing the same work.

  A user write can fail this way in the real app too. Suggested fix: `BEGIN IMMEDIATE TRANSACTION` for
  write transactions. Mitigations on this side:
  - Night steps retry SQLITE_BUSY in place, up to 5 times (steps are idempotent).
  - The JobRunner backoff stays as the second line.
  - `NightMindE2ETest` and `--selftest --phase night` wait for the runtime's 9a startup work before
    seeding. The first final self-test run without that wait failed exactly this way in the real Desk
    process.

- **No phone side.** No phone fallback DAG, no WorkManager trigger, no `NIGHT_START` from the phone,
  and no Morning Pack sync to the phone. A2 and the pack sync need Slice 7's transport.
- **F / H** wait on Slice 9c and say so in the UI.
- **E** is a plan preview only. No meeting briefs, drafts or FAQ precompute.
- **Episode vector dedup** and **accessCount** in decay are not implemented.
- **Recovery key** is a plaintext file in the profile, PARTIAL until H1 (DPAPI wrapping, paper QR). The
  UI reveals it on demand so the owner can export it. If it is lost, the backups cannot be decrypted.
- **No USB backup copy.** Backups go to `<profile>/backups/` only.
- **Night window** auto-trigger only fires while Desk is running. There is no OS scheduled task.
- **UI** was not checked on screen this round. Its logic is driven through intents in the E2E test.
