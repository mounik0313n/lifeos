# VaultFlow — End-to-End Flow Matrix

Every ARCHITECTURE flow must show zero broken links before its owning slice can be marked `DONE`.
Status values: `DONE` | `HOST-DONE, DEVICE-PENDING` | `PARTIAL` | `NOT STARTED` | `OWNER-PENDING`.

| Flow | Trigger | Components (files) | Integration test | Device harness check | Status |
|---|---|---|---|---|---|
| **A. Capture** | UI input / Glance widget / QS tile | `VaultFlowApp` → `VaultFlowRuntime` → `CaptureHandler` → `DateParser` → `EventStore` → `Projector` → `items` + `reminders` | `CaptureHandlerTest`, `VaultFlowRuntimeTest`, `DeskPersistenceTest` | `scripts/phone-test.ps1` (20 captures, latency, QS tile, widget) | `HOST-DONE, DEVICE-PENDING` |
| **B. Request → Agent → Action** | User request | `VaultFlowRuntime.runAgentRequest` → `PlannerContextBuilder` → `FakePlanner` → `StaticPlanChecker` → `PlanInterpreter` → `Gates` → `CapabilityPolicy` → `action_queue` / `EventStore` → `agent_runs` | `PlanInterpreterE2ETest`, `SafetySuiteTest` (105 distinct cases) | *(Slice 8c real model)* | `HOST-DONE` |
| **C. Approval / Saga / Undo** | Snackbar Undo / Approval card | `Command.Undo` → `EventStore.append` → `Projector`; `action_queue` + `SagaExecutor` | `UndoConflictPropertyTest`, `CaptureHandlerTest.undoCaptureDeletesItemViaEventStoreAppend` | Undo snackbar (manual/scripted) | `PARTIAL` (Undo DONE; Approvals/Saga in 8b/8c) |
| **D. Reminders** | Explicit-time capture / Boot / Time / TZ | `CaptureHandler` → `ScheduleReminder` → `ReminderEngine` → `AndroidAlarmScheduler` + `DirectBootAlarmStore` → `DirectBootReceiver` / `ReminderReceiver` / `SystemEventsReceiver` | `ReminderEngineTest`, `DirectBootReconcilerTest` | `scripts/phone-test.ps1` (E2E 4/4, 3 battery modes, locked boot fire, missed notif) | `HOST-DONE, DEVICE-PENDING` |
| **E. Day Planning** | Open Plan / Re-plan trigger | `goals`/`projects`/`habits`/`checkins`/`fixed_events` → `DayPlanner` → `plan_blocks` → `PlanTab` | `DayPlannerTest` *(unit only; E2E pending)* | *(Slice 5b)* | `PARTIAL` |
| **F. Sync** | 15m timer / debounced write / night start | `VaultFlowRuntime.getSyncSession` → `SyncSession` (SQL `LIMIT`) + `NoiseXXpsk3Handshake` (`bcprov-jdk18on:1.87`) + `DesktopTcpSyncServer`/`Client` + `PipeService` (`androidLink`, signature perm) + `EventStore.applyRemote` + `local_sync_peers` | `NoiseXXpsk3VectorTest` (official `cacophony.txt` vector), `DeskToDeskSyncE2ETest` (real TCP + Noise), `SyncSimulationTest` | `scripts/test-all.ps1` (LAN phone test pending) | `PARTIAL` (Noise + TCP reachable from tests only; no app calls `getSyncSession`; `PipeService` is a stub; no sync triggers) |
| **G. Connectors / Signals / Rules** | Notification / Usage / Health / Calendar | Connectors → `SignalBus` → Rules engine → Gates | *(Slice 10)* | *(Slice 10)* | `NOT STARTED` |
| **H. Night Mind** | Charging+Wi-Fi window / Goodnight | `local_jobs` DAG runner | *(Slice 9b)* | *(Slice 9b)* | `NOT STARTED` |
| **I. Memory** | Night Mind consolidation / Search | `items_fts` + vectors + `episodes` + `facts` (`caps`) | *(Slice 9a/9b)* | *(Slice 9a/9b)* | `NOT STARTED` |
| **J. Reflex** | Capture / Request routing | Reflex heads + calibration + decision log | *(Slice 9a)* | *(Slice 9a)* | `NOT STARTED` |
| **K. Guardian** | 5m loop / app start / after night | `local_health`, `local_incidents`, probes, safe mode | *(H2)* | *(H2)* | `NOT STARTED` |
| **L. Self-Update** | Eval gate / shadow / canary / rollback | Structural Judge + owner approval card | *(Slice 9c)* | *(Slice 9c)* | `NOT STARTED` |
| **M. Voice** | Assistant / QS / widget hold | VAD → STT → Flow A/B → TTS | *(Slice 10)* | *(Slice 10)* | `NOT STARTED` |
| **Desk Work Sensor** | 30s poll / `Ctrl+Alt+Space` hotkey | `WindowSource` (JNA) → `WorkSensor` → timeline + tray + drift nudge + focus overlay | `WorkSensorTest` *(unit only; JNA + Desk selftest pending)* | Desk `--selftest` | `PARTIAL` |
