# Desk UX fix round (QA 2026-12-25, P0/P1)

Source: `docs/qa/desk-qa-2026-12-25.md` (QA ran on main @ f7d426b, before 8d/9c). The QA harness
(`shared/src/desktopTest/.../qa/DeskQaHarness.kt`) compiled unchanged against 8d/9c; no API fixes were needed.

## 1. Double launch freezes (P0, QA-05)

- `VaultFlowRuntime.start()`: on a DB open failure it still sets `DbState.Failed` + `uiState.dbError`, and now also
  completes `readyDeferred` exceptionally with `DbOpenFailedException`. `awaitReady()` (plan, goals, Ask, brain)
  throws instead of hanging forever.
- `shared/src/desktopMain/.../store/ProfileLock.kt`: OS file lock (`FileChannel.tryLock`) on `<profile>/.lock`, held
  for the life of the process. The OS drops it on exit or kill -9, so a leftover `.lock` file never blocks a launch.
- `desk/.../SingleInstance.kt` + 1 line in `Main.kt` (right after `DeskProfile.resolve`, before node id, DB, hotkey,
  reminders and llama-server). A second launch on the same profile writes `<profile>/.focus-request`, prints and shows
  "VaultFlow is already running", and exits 0. The first instance polls that file every 500 ms and calls `toFront()`
  on its visible AWT frames. A window hidden to the tray stays hidden: the Compose `mainVisible` state lives in
  DeskApp and was not touched. No socket is used, because Desk opens no listener.
- Tests: `ProfileLockTest` (fresh profile, existing profile with data plus a stale `.lock` file, a real second JVM
  process, focus-request delivery), `DeskQaReproTest.awaitReadyDoesNotHangWhenDbOpenFails`, and
  `DeskUxFixE2ETest.awaitReadyFailsFastWhenTheDbCannotOpen`.
- `--selftest` does not take the lock (`main` returns before `acquireOrExit`). Selftests always use temp profiles.

## 2. DateParser (P1, QA-01..04): decided behaviour

| Input (now) | Before | After |
|---|---|---|
| `tonight at 8` (18:00) | 21:00, "at 8" left in title | 20:00, stripped |
| `tonight 8 baje` | 21:00 | 20:00 |
| `tomorrow evening at 7` / `kal subah at 7` | evening 18:00 / 09:00 | 19:00 / 07:00 |
| bare `at 8` with no day or part-of-day | no date | still no date (too ambiguous) |
| `call the bank today 5pm` (18:00) | today 17:00 (past), no reminder | **tomorrow 17:00 + reminder**, `rolledForward=true` |
| `tonight` (22:00) | 21:00 (past) | today 23:59, date-only |
| `kal kya kiya`, `kal gaya tha`, `kal meeting thi`, any `yesterday` | due tomorrow | **no date** |
| `kal 5 baje` (00:30 on the 26th) | 27th 17:00 | **26th 17:00** |
| `parso` (00:30 on the 26th) | 28th | 27th |
| `tomorrow 5pm` (00:30 on the 26th) | 27th | 27th (English stays calendar-literal) |
| `note: … fixed by Jan 5 …` | date stripped, note gets a due date | text verbatim, no due date, no reminder |

- **Past time rule:** an explicit time that has already passed on the named day rolls to the next occurrence (+1 day).
  `ParsedDateResult.rolledForward` and `CaptureResult.dueRolledForward` carry the flag so the UI can say
  "moved to tomorrow". We picked rolling over asking because capture must never block on a question, and a
  missed-by-an-hour item with a working reminder is better than an overdue item with none.
- **Late-night kal:** before `DateParserConfig.kalLateNightCutoffHour` (default 04:00 IST), Hinglish `kal`/`parso`
  count from the day that is about to start. English `tomorrow` is not shifted, because the existing corpus and QA's
  tz check treat it as literal.
- **Past tense:** a regex of Hindi/Hinglish past markers (`kiya`, `tha`, `thi`, `gaya`, `hua`, `liya`, `diya`,
  `mila`, …) combined with `kal` means no date at all. Future forms (`karna`, `hai`, `jaana`) still parse.
- **Notes:** `DateParser.parseAndStrip` returns `note:`/`idea:` text untouched. `CaptureHandler` now decides the kind
  first (rule prefix or Reflex AUTO) and skips date parsing for `kind == note`.
- Unchanged owner rule: the same weekday means next week (`on friday` said on a Friday → next Friday).
- Tests: `DateParserQaTest` (28 new cases), the existing `DateParserTest` (89) and the corpus test stay green,
  QA-01..04 are un-ignored, and `kalAfterMidnight…` now asserts the 26th. E2E in `DeskUxFixE2ETest`: the note keeps its
  text and gets no due or reminder; a past time rolls forward and a reminder is armed; past-tense kal gets no due.

## 3. Now means now (P1)

- `store/NowRanking.kt` (pure). Candidates are open, non-note, and not due on a later day. Tiers: overdue → due
  today → linked to the current/next plan block → priority ≥ 2 → recent undated. Ties break by id. Cap 7.
- `VaultFlowUiState.nowItems` is the ranked list. **New `nowMoreCount`** counts actionable items beyond the cap.
  `inboxItems` is unchanged (the full list).
- **UI hook needed (UI agent; NowScreen/VaultFlowApp were not edited):**
  - Render `state.nowMoreCount > 0` as "+N more in Inbox" (tap → `SelectTab(INBOX)`).
  - The tab label "Now (${nowItems.size})" now shows at most 7.
  - Show `CaptureResult.dueRolledForward` as "moved to tomorrow" if wanted.
  - Add a "Today's plan" heading for `PackEntryKind.PLAN_TODAY`. One line was added to `NightTab.sectionTitle`;
    the Now-screen pack card should map it too.
- Perf: see §3a.

### 3a. Capture latency at 1000 items

- **Measured:** `qa/CapturePerfTest` (`VF_QA_PERF=1`). It runs the same loop as `DeskQaHarness perf`: 1000
  synthetic captures on a real encrypted file DB, on the owner laptop with other agents building.
  - **Before** (this branch, ranking on, no perf fix): p50 of the last 100 captures was 16.2 / 25.7 / 37.2 ms at
    100 / 500 / 1000 items. A second run gave 19.3 / 27.5 / 40.7. QA's own run gave 17.7 / 42.0 / 62.9.
  - **After:** 14.5 / 16.3 / **20.5 ms** (p95 28.4). `refreshState` at 1000 items went from 28.7 ms to 10.6 ms.
- **Cause, found with a temporary probe that has since been removed:** `refreshVaultState()` mapped EVERY open
  ClarifyCard, one `selectItemById` per card. A cold Reflex asks on most captures, so the cost grew with the vault:
  19.9 ms of the 28 ms refresh at 1000 items.
- **Fix:** a new SELECT `selectOpenClarifyCardsForUi(limit)` in `Retrieval.sq` joins the title and is capped at 20.
  It adds no schema change and no migration. The Vault tab now shows the oldest 20 open questions.
- **Still O(n):** the full item list for Inbox is about 3.5 ms at 1000 items. The capture append itself (Reflex +
  EventStore + projector) is about 14 ms and grows slowly. At 5k+ items Inbox needs paging (UI agent), and the
  capture path needs profiling (not done).
- The capture path still awaits one full `refreshStateAwait()`. We did not split it into "items now, rest later",
  so the state semantics callers rely on stay the same.

## 4. Morning Pack (P1)

- `MorningPackBuilder.build`: when today has committed `plan_blocks`, the plan section is those blocks
  (`PLAN_TODAY`, only blocks still running or ahead), not a fresh draft. A draft preview drops blocks that are
  already over. "Nothing to plan yet" appears only when there is no committed plan AND the draft is empty.
- `MorningPackBuilder.load(day, nowMs)`: the stored pack is a cache built at 06:15, so the plan lines are replaced
  live with today's committed blocks whenever any exist. The runtime passes `nowMs`. As a result the pack can never
  say "Nothing to plan" while Plan has blocks.
- Test: `DeskUxFixE2ETest.morningPackUsesTodaysCommittedPlanNotAStaleDraft`. It covers a 06:20 lite pack, then a
  plan committed at 15:00, then `load` + a rebuild + `uiState.morningPack`.

## 5. Night selftest honesty (P2)

- `night/NightVerdict.kt`: `PASS` only when the checks are ok AND no step is `not_implemented`/`unavailable`.
  Otherwise it is `PARTIAL missing=<kind:status,…>`, and `FAIL` when a check fails.
- `--phase night` prints `DESK_SELFTEST_NIGHT=PARTIAL …` today. The exit code is still 0 for PARTIAL, so scripts that
  only check exit codes keep working.
- Test: `NowRankingTest.nightVerdictIsPartialWhileStepsAreMissing`. The real `--phase night` was not re-run here,
  because it needs llama.cpp and the GPU.

## 6. Ask duplicates the reminder for "kal 5 baje" (P2): brain-side, not fixed here

- Cause: capture already created item + reminder (17:00). The Ask plan `search_vault → create_reminder(item=$s1.id,
  at=…)` then goes through `ToolCommandBuilder.createReminder`, which always emits a new `ScheduleReminder` with no
  check for an active reminder on the same item and time.
- Capture and the reminder engine behave correctly. A second reminder is a legal user intent, so no store-level
  dedupe was added.
- Suggested fix for the brain owner: in `ToolCommandBuilder.createReminder`, if `selectActiveReminders` has a row for
  the same `item_id` with `|fire_at − at| < 60 s`, return the existing reminder id (a no-op step) instead of a new
  command. Add a golden case for it.

## Files

- `shared/src/commonMain/.../capture/DateParser.kt`
- `shared/src/commonMain/.../capture/CaptureHandler.kt`
- `shared/src/commonMain/.../store/NowRanking.kt` (new)
- `shared/src/commonMain/.../store/VaultFlowRuntime.kt` (small: ready failure, ranked Now, pack `nowMs`, capped clarify query)
- `shared/src/commonMain/.../ui/VaultFlowModels.kt` (`nowMoreCount`)
- `shared/src/commonMain/.../night/MorningPack.kt`
- `shared/src/commonMain/.../night/NightVerdict.kt` (new)
- `shared/src/commonMain/.../ui/NightTab.kt` (1 label)
- `shared/src/commonMain/sqldelight/.../Retrieval.sq` (new capped SELECT, no schema change)
- `shared/src/desktopMain/.../store/ProfileLock.kt` (new)
- `desk/.../SingleInstance.kt` (new)
- `desk/.../Main.kt` (1 line)
- `desk/.../NightSelfTest.kt`

Tests:
- `DateParserQaTest`, `NowRankingTest`, `DeskUxFixE2ETest` (commonTest)
- `ProfileLockTest`, `qa/CapturePerfTest` (desktopTest, `VF_QA_PERF=1`)
- `qa/DeskQaReproTest` (un-ignored)
