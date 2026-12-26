# Desk feature audit, 2026-12-26

Scope: every user-visible feature of the Desk (Windows) app on `main` @ `d14a319`, plus the fixes in this change.
Method: trace UI → intent → service → EventStore → projector → read model → UI in code, then run it. Every Desk
selftest phase ran on a fresh temp profile (never `%APPDATA%\VaultFlow`) through `:desk:run --selftest`, one at a time.
Colours, styling and spacing were out of scope (another agent owns them).

## Selftest runs (temp profiles, this machine)
| Phase | Result | Key line |
|---|---|---|
| 1 / 2 capture + reopen | PASS / PASS | items=1 events=2 |
| 3 / 4 plan + lock + reopen | PASS / PASS | block locked=1 after reopen |
| 5 / 6 goals | PASS / PASS | goal, project, link, habit → 2 blocks |
| 7 JNA probe + hotkey | PASS | default `Ctrl+Alt+Space` UNAVAILABLE here (win32 1409, another app owns it); fallback combo registered |
| 8 reminders + work sensor | PASS | fired, notice, **tray_fired, snooze, done** (new), signals=4, no private plaintext |
| 9 fresh process | PASS | fired state persisted, missed reminder reported once |
| ui | PASS | every screen rendered light + dark, EN/TE/HI chrome |
| life | PASS | meds armed, done=taken, food, evening/morning cards |
| mcp | PASS | off by default, user-only search, effects pending approval |
| guide | PASS | next action, provenance, Ask routing, overload draft |
| export | PASS | 25 files, no local_*, sensitive data out by default |
| money | PASS | ₹ totals, category fix + undo, consent gate |
| onboarding | PASS | one profile event, no block before wake, re-run, undo |
| patterns | PASS | 21 days → 3 insights, accept → habit, hide |
| rules | PASS | nudge, cooldown, budget, quiet hours, OTP dropped |
| security | PASS | DPAPI rekey, lock state machine (real CredUI dialog OWNER-PENDING) |
| guardian | PASS | 13 checks, probes, chaos + heal, safe mode after 2 crashes |
| sync | PASS | two-process Noise/TCP loopback, conflict LWW, unpair refused |
| voice | PASS | real whisper STT 3.5 s; SAPI TTS 8.4 s (slow, known) |
| brain | BLOCKED | `port_in_use_by_foreign_server`: two `llama-server` processes started by something else (pids 3988, 37016) already hold 18089/18090. Not a code fault; VaultFlow correctly refuses a server it did not start. Not killed (not ours). |
| night, vault, evals | NOT RUN | GPU-heavy (real llama-server / EmbeddingGemma); thermal rule allows one brain phase. `NightMindE2ETest` + `BackupPortabilityTest` (fake LLM, real backup + restore) PASS in `:shared:desktopTest`. |

Tests: `:desk:test` 43/43 (incl. new `DeskRestartPersistenceTest`), targeted `:shared:desktopTest` 45/45 in 9 suites
(NightMindE2E, BackupPortability, TakeoutImport, ExportService, DeskToDeskSyncE2E, OnboardingFlow, FinalAuditIntegration,
ReminderEngine, DeskCommandHandler).

## Inventory
`feature | status | evidence | effort if missing`

### Sidebar: core
| Feature | Status | Evidence | Effort if missing |
|---|---|---|---|
| Now: capture box + Enter → task (Flow A), date parsing, undo | WORKS | phases 1/2; `VaultFlowIntentHandler.SubmitCapture` → `runtime.submitCapture` → EventStore; ui render | |
| Now: next action + why, Done / Start, cards dismiss | WORKS | guide phase (nba=true, provenance=true); `DismissCard` → `runtime.dismissCard` | |
| Now: quick logs from capture ("gym 45 min", "bp 130/85", "lunch 2 roti") | WORKS | life phase (logs=3, food 380 kcal); `lifeRoute` / `healthQuickLog` wired in `DeskApp` | |
| Plan: plan today, re-plan, lock/unlock, move/nudge block, fixed events, energy, undo | WORKS | phases 3/4; every intent maps to a `runtime.*` call that appends events | |
| Inbox: list, edit task, done, clarify cards | WORKS | phase 1/2, ui render; `GoalsIntent` / `VaultIntent` handlers | |
| Ask: companion reply, plan → gates → approvals, approve / edit / reject, undo saga | WORKS (code + probes) | guardian probe approval_undo=PASS, guide ask=true, voice ASK route; **real model round trip BLOCKED this run** (see brain) | |
| Ask: brain start / stop / refresh, model status | WORKS (code) | `BrainToolsIntent` → `runtime.brainStart/Stop/Refresh`; refused a foreign server correctly | |
| Vault: keyword search, item open, correct labels | WORKS | guardian retrieval probe PASS; `VaultIntent` handler | |
| Vault: semantic (vector) search | NOT RUN | needs EmbeddingGemma on GPU (vault phase) | |

### Life hub
| Feature | Status | Evidence | Effort if missing |
|---|---|---|---|
| Dashboard (7-day, health/money/work-life tiles) | WORKS | ui render; feeds passed in `DeskApp` (`CompanionDashboardFeeds.all`) | |
| Patterns (inside Dashboard) | WORKS | patterns phase | |
| Life areas + coach, medications Done/Skip | WORKS | life phase | |
| My health (profile, BMI, vitals, conditions) | WORKS | ui render; quick log path in life phase | |
| Money (UPI spend, categories, payee rule, undo) | WORKS | money phase | |
| Goals & habits | WORKS | phases 5/6 | |
| Skills (skill map, gaps, weekly practice draft) | WORKS | mcp phase skills line: gaps=8 blocks=6 undone=7 | |
| Work (laptop timeline, drift, mute/unmute, Reload settings) | WORKS | phase 7 (real JNA probe), phase 8 (runner → signals, private titles hashed) | |

### More hub
| Feature | Status | Evidence | Effort if missing |
|---|---|---|---|
| More for today / Morning briefing | WORKS | ui render | |
| System (Guardian: run checks, deep checks, repair, quarantine, safe mode) | WORKS | guardian phase | |
| Night: Goodnight, Morning Pack, backup now, restore drill, recovery key | WORKS (tests) / NOT RUN live | `NightMindE2ETest`, `BackupPortabilityTest` PASS; night phase is GPU-heavy | |
| Connectors: Google Takeout import, watch folder, undo import | WORKS | `TakeoutImportTest` PASS; panel buttons call `TakeoutDeskModel`; watch folder persists in `takeout.properties` | |
| Live Gmail / Calendar / Drive | MISSING | Desk has no network connector; plan in `docs/plans/connectors-google.md` (owner said "do which is best") | 2–3 days (OAuth loopback on Desk only, read-only scopes, NOTIF-style untrusted provenance, sync to phone over the existing pipe) |
| Sync: LAN listener, pairing code, pair, sync now, unpair, held events retry/dismiss | WORKS | sync phase (two processes), `DeskSyncE2ETest` | |
| Sync over Tailscale when apart | WORKS (test) / DEVICE-PENDING (real tailnet) | `DeskTailnetSyncE2ETest` in `:desk:test`; real phone↔laptop tailnet never run | |
| Rules: list, stop suggesting / allow, dismiss card, budget bar | FIXED | rules phase PASS; **bug:** the rules engine always used the default budget and quiet hours, ignoring `desk-settings.json`, and the panel text was hard-coded `22:30–06:30`. Now `NudgePolicy` comes from settings (`DeskController.nudgePolicy()`) and the panel shows the real hours | |
| Nudge settings editor (budget, quiet hours, drift minutes) | MISSING (UI) | values persist but only by editing `desk-settings.json` + Work → "Reload settings" | ~1 h (form in Work/Rules writing `DeskSettingsStore`, then `reloadSettings()`; rules engine re-created on change) |
| Scripts (EXTERNAL-local allowlist, validate + save) | WORKS | `saveScripts` validates and writes settings; `BrainTools` gates tests | |
| Local MCP (on/off, log) | WORKS | mcp phase; `McpSettings` persisted | |
| Voice (mic, push-to-talk, re-check files, TTS rate, test voice) | WORKS | voice phase (real whisper); `VoiceSettingsStore` persists rate | |
| Export my data | WORKS | export phase | |
| Security (app lock opt-in, lock now, sensitive re-auth, DB key) | WORKS | security phase; real Windows CredUI dialog OWNER-PENDING | |
| Settings: language EN/TE/HI | WORKS | one Undoable `profile.set`; survives restart (`DeskRestartPersistenceTest`) | |
| Settings: theme System/Light/Dark | WORKS | `controller.saveTheme` → `desk-settings.json`; survives restart (test) | |
| Settings: Run setup again | WORKS | onboarding phase (rerun_edits_one_field=true) | |
| Settings: "Ctrl 1–9 switch screens" | FIXED | **was BROKEN**: only Ctrl K was handled. `VaultFlowApp` now maps Ctrl/Cmd 1–9 to the sidebar entries in order (desktop only) | |
| Settings: Developer (Reflex retrain, semantic status) | WORKS (code) | `VaultIntent.RetrainReflex` → `runtime.trainReflex` | |

### Shell
| Feature | Status | Evidence | Effort if missing |
|---|---|---|---|
| Command bar (Ctrl K, top-bar search): capture, /plan, /focus, /done, /ask, /voice | WORKS | `DeskCommandHandlerTest` PASS; ui render | |
| Global hotkey (tap = bar, hold = talk) | WORKS (mechanism) | phase 7: default combo is taken on this laptop, fallback registered; a warning notice tells the owner | |
| Change hotkey in the app | MISSING (UI) | only by editing `hotkey` in `desk-settings.json` (+ Reload settings re-registers it) | ~45 min (text field + validate with `HotkeyParser`, live re-register) |
| Onboarding device facts | FIXED | hotkey showed as fine even when another app owned it; sync said "Wi-Fi only" with Tailscale on. Both now true to state | |
| Tray: Open, Quick capture, Start focus, Stop suggesting <app>, Quit | WORKS | `DeskTray.kt` handlers all call controller methods | |
| Focus overlay | WORKS | `/focus` → `beginFocus` → `runtime.startBlock` (event) | |
| Reminders ring on Desk (affinity desk), missed-while-closed reported once | WORKS | phases 8/9; restart test | |
| Reminder Done / Snooze 10 min / Reschedule on Desk | FIXED | **was MISSING** on Desk (§7): a tray toast had no actions, so a Desk reminder could only be ignored. `DeskReminders` now keeps the last rung reminder; the tray menu offers Done, Snooze 10 min and Reschedule (In 1 hour / Tonight / Tomorrow morning) through `ReminderEngine.markDone / snooze10m / rescheduleWithItem` (events, undoable). Verified by phase 8 and `DeskRestartPersistenceTest` | |
| Action buttons inside the Windows toast itself | MISSING | Compose `Tray.sendNotification` has no actions; the tray menu is the workaround | ~3–4 h (WinRT toast via JNA + AUMID / Start-menu shortcut registration) |

### Persistence and restart safety (`desk/src/test/.../DeskRestartPersistenceTest.kt`)
Launch A on a real SQLCipher temp profile: two captures (one "in 30 mins" → Desk reminder), language Telugu, theme light,
1 nudge/day, quiet 23:00–07:00, sync on + Tailscale off + port 47999, mute "youtube" and rule "drift"; quit (driver closed).
Launch B (fresh runtime + `DeskReminders`, fake clock): items, language, theme, nudges, quiet hours, sync settings and both
mutes are all back; the reminder is re-armed on start and rings at its time; Reschedule moves the task's due with it and
cancels the old reminder; the moved reminder rings; Snooze 10 min arms a one-shot that rings; Done marks the task done and
cancels the reminder. PASS.

### Not covered here (honest)
- Real model Ask round trip (brain phase blocked by a foreign `llama-server`), GPU phases night/vault/evals.
- Visual polish, colours and spacing (other agent).
- Phone side: everything remains DEVICE-PENDING as in `docs/HANDOFF.md`.
