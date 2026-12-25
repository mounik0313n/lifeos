# Connectors: Calendar, Health Connect, Usage stats (phone) — plan + scope table

Date: 2026-12-25 (overnight) · Branch: worktree agent (staged, not committed) · Spec: ARCHITECTURE §8, §10, §12, §19.
Google ecosystem options (doc only): [connectors-google.md](connectors-google.md).

## What it does (user view)
- **Calendar → planner.** Meetings from the phone calendar (Google Calendar is synced onto the phone by Android,
  so no internet) become planner `fixed_events` for today + 14 days. The day plan works around them (10-min
  buffer) and **re-plans automatically when a meeting is added or moved** (ContentObserver, 5 s debounce; hourly
  WorkManager backup). All-day, "free" and declined events never block time.
- **Health Connect → energy + Morning Pack.** Daily totals only (steps, sleep minutes, resting HR, exercise minutes),
  last 7 days, every 6 h. After a short night (< 6 h) the whole day's energy curve drops by 1, so deep work moves
  into the 09–12 peak. Morning Pack shows "Sleep last night 5h 40m" and "Yesterday 8 200 steps · 30 active min · resting HR 61".
- **Usage stats → digital wellbeing.** Hourly per-app foreground minutes (package + minutes, no content), aggregated
  per IST day into social / video / work / other. Morning Pack shows "Screen time yesterday 3h 10m · social 1h 20m …";
  `get_stats` reports the 7-day average. This is the input the coach agent compares against the plan.
- **Settings → Connectors:** one row per connector: name, purpose, last pull, counters, Allow / Turn on / Turn off, Sync now.
  Hidden on Desk (Desk receives the data through sync).

## Design decisions
- **No new tables, no migration.** Health and usage daily views are query-side read models over the existing,
  event-sourced, synced `signals` hot tier (`HealthDailyReader`, `UsageDailyReader`). Calendar reuses 5b
  `fixed.created` / `fixed.deleted` events (idempotent: ids = hash of provider key + time + title; re-pull = no events).
  `13.sqm` was not needed.
- **Health ids are value-keyed** (`day|steps|sleep|hr|active`): same numbers → deduped; a revised day (more steps
  later, late sleep sync) records a new signal; the reader takes the latest per day. Bounded: ≤ 4 pulls/day × 7 days.
- **Provenance.** Calendar titles: `SENSOR:android.calendar` (another person can write a meeting title) → never in
  planner context (only USER rows), `list_day` shows external titles masked. Health: `SENSOR:android.health`,
  sensitivity `health`; usage: `SENSOR:android.usage`. `get_stats` adds those caps to its value when it includes
  health / screen-time numbers, so a stats value can never satisfy a USER-only gate.
- **Energy offset is a bounded integer** (−1 / 0, clamped −2..+1) computed from a number, so it cannot carry injected
  text; plan events keep their existing caps (task/habit caps only). Decision recorded here for review.
- **§12 governance:** health signals TTL = 30 days (hot tier; readers ignore expired rows), never consolidated into
  episodes/facts (memory consolidation does not read `health.daily`). Honest gap: the event log keeps the numbers
  forever (immutable log; same redaction gap as `CaptureReceived`, see HANDOFF §6).
- **Health day semantics:** steps / HR / exercise on IST day D; sleep = sleep sessions in [D−1 12:00, D 12:00) IST,
  i.e. "last night" for D.
- **Dependency:** `androidx.health.connect:connect-client:1.1.0` (latest stable; 1.2.0 is alpha), plus explicit
  `androidx.work:work-runtime-ktx:2.7.1` (the version Glance already merges; no new artifacts). Verification metadata:
  only the new graph was added (connect-client ×3, guava 31.1-android + failureaccess + parent, errorprone 2.11.0,
  j2objc 1.3, checker-qual, coroutines-guava/bom, lifecycle-livedata/service 2.1.0/2.6.1, annotation 1.8.1,
  arch core-runtime 2.0.1, startup-runtime 1.0.0 aar); `androidx.health.connect` trusted under the existing androidx
  release key 0F06FF86…; two un-downloadable keys ignored like the existing ones (checksums still pinned).

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Calendar connector: CalendarContract instances, 14 days, title/time/attendee count, skip all-day/free/declined | `androidCore/.../CalendarConnector.kt`, `CalendarSync.DAYS_AHEAD = 14` | `ConnectorsHealthCalendarTest.calendarWindowIsFourteenDays…` | DONE (shared) · DEVICE-PENDING (real provider) |
| Calendar titles UNTRUSTED caps; planner context exclusion | `ConnectorService.syncCalendar` (SENSOR caps), `PlanInterpreter.plannerContext` (USER-only) | `…TitlesNeverReachThePlannerContext` (injection title absent from context + prompt) | DONE |
| fixed_events idempotent upserts via events | `ConnectorService.syncCalendar` | `calendarMeetingIsAvoided…` (re-pull = 0 events, rebuild equal), `ConnectorMinimizationTest.calendarBecomesPlanner…` | DONE |
| Plan avoids meetings; re-plan when a meeting is added | `ConnectorHub` (`onFixedEventsChanged → replanToday(fixed_event_added)`), `DayPlanService` | `calendarMeetingIsAvoidedByThePlanAndAddingOneReplans` (real `VaultFlowRuntime` path) | DONE · DEVICE-PENDING |
| Pull on change (ContentObserver) + hourly | `ConnectorHub.calendarObserver`, `ConnectorWorker` (hourly calendar+usage, 6 h health) | phone harness CONNECTORS | DEVICE-PENDING |
| Desk Plan/Now show phone fixed events after sync | existing `fixed_events` path (no Desk code needed) | `phoneCalendarEventsReachDeskPlanViaSync` (phone store → `applyRemote` → Desk `DayPlanService` view + plan avoids it) | DONE (Desk re-plans on next plan trigger, not on sync receipt — gap) |
| Health Connect connector: daily aggregates, permission contract, 6 h + night | `HealthConnectConnector.kt`, `ConnectorPermissions.kt` (`PermissionController` contract), `HealthRationaleActivity` + alias, `ConnectorWorker` | — (Android API) | DEVICE-PENDING |
| Health signals (`sensitivity=health`), read model, TTL 30 d, latest-per-day, not facts | `HealthDaily.kt`, `SignalMinimizer` (+`active_min`), `DeviceSignals.healthDaily` | `healthAggregatesAreMinimisedLatestPerDaySensorTaggedAndShapeEnergy` | DONE |
| Energy curve input | `DayPlanner.plan(energyOffset)`, `DayPlanService` (`HealthDailyReader.energyOffset`) | `shortSleepPushesDeepWorkOutOfTheEarlyMorning` | DONE |
| Usage stats connector (hourly, per-app minutes, PACKAGE_USAGE_STATS) | `UsageConnector.kt` (UsageEvents resumed/paused) | phone harness (appops grant) | DEVICE-PENDING |
| Daily screen time per category + read model | `UsageDaily.kt` (`UsageCategory`, `UsageDailyReader`) | `usageIsAggregatedPerDayAndCategory` | DONE |
| Morning Pack: meetings today, last night's sleep, yesterday's steps, screen time | `MorningPack.kt` (`connectorEntries`), `NightTab.sectionTitle`, `MorningPackCard.sectionIcon` | assertions in the 3 tests above | DONE |
| get_stats health + screen-time trends | `DayReadTools.getStats` | `healthAggregates…` (summary + SENSOR cap) | DONE |
| Settings → Connectors (status, last pull, permission, toggle) | `ui/ConnectorsUi.kt`, `SettingsScreen` (1 line), `VaultFlowUiState.connectors`, `VaultFlowIntentHandler.onConnectorsIntent`, `ConnectorHub.refreshUi` | compile only | DONE (not screenshot-verified) · DEVICE-PENDING |
| Permission allowlist + no INTERNET | `permission-allowlist.txt` (6 lines), `AndroidManifest.xml`, `outbound-intent-allowlist.txt` | `verifyNoInternet`, `verifyCoreManifestPermissions` | see "Checks run" |
| Phone harness CONNECTORS section | `scripts/phone-test.ps1`, debug `DebugConnectorsReceiver` (DUMP-protected, counts only) | — | DEVICE-PENDING |
| Google ecosystem design | `docs/plans/connectors-google.md` | — | DONE (OWNER-PENDING decision) |

## Checks run (thermal mode: one Gradle command at a time, `--max-workers=2`, no `--rerun-tasks`)
- `:androidCore:compileDebugKotlin` PASS.
- `:shared:desktopTest` targeted: ConnectorsHealthCalendarTest 6/6, ConnectorMinimizationTest 6/6, ConnectorsFlowE2ETest 7/7,
  PlanFlowE2ETest 2/2, DayPlannerTest 21/21, NightMindE2ETest 1/1, BrainToolsE2ETest 1/1 — 0 failures.
- `:androidCore:verifyNoInternet`, `:androidCore:verifyCoreManifestPermissions`, `:androidCore:lintDebug`, `verifyAuditGuards` PASS.
  Merged debug manifest: no `INTERNET`; new permissions are exactly the 6 allowlisted ones (connect-client adds none).
- NOT run: full `check`, Desk selftests, phone harness (no phone; thermal rules).

## Owner / device steps (tomorrow)
1. `.\gradlew.bat :androidCore:installDebug`, open VaultFlow → Settings → Connectors:
   - Calendar → **Allow**.
   - Health Connect → **Allow** → tick Steps, Sleep, Resting heart rate, Exercise.
   - Screen time → **Allow** opens Usage access → enable VaultFlow CORE.
2. `powershell -ExecutionPolicy Bypass -File scripts/test-all.ps1` (or `scripts/phone-test.ps1`): the CONNECTORS
   section grants calendar + usage via adb, inserts a synthetic event into a LOCAL test calendar, checks
   `PLAN_FIXED … overlaps=0`, then deletes the test calendar. Health stays MANUAL.
3. Real check: accept a meeting invite in Google Calendar → within ~10 s the Plan tab shows it and blocks move.

## Gaps (honest)
- Nothing ran on a device. All Android behaviour (provider queries, HC aggregates, usage events, observer,
  WorkManager, permission dialogs, Settings rows) is DEVICE-PENDING.
- Desk does not re-plan the moment a synced meeting arrives; it re-plans on its next trigger (open Plan, Night, edit).
- Morning Pack is built by Night / dead-man; a meeting added after the pack was built shows only in the Plan tab.
- `list_day` does not yet list meetings by name (external titles are masked); free-time math already counts them.
- Health numbers stay in the immutable event log beyond 30 days (read side hides them; redaction is a future item).
- No `<queries>` entry for the Health Connect APK: fine on Android 14+ (framework module, the owner's OnePlus 13),
  but on Android 12/13 the connector would report "Health Connect not installed".
- Usage categories are a fixed package-prefix list (unknown apps → other); no per-owner editing yet.
