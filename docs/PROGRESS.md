# VaultFlow — Progress

Last updated: 2026-12-25 (evening) · reflects `main` @ `6bd1266` · docs-only audit pass.
Status words: `DONE` · `HOST-DONE` (tests/selftests on the laptop, not on the phone) · `PARTIAL` · `DEVICE-PENDING` (needs the phone) · `OWNER-PENDING` (needs the owner) · `NOT STARTED` · `BLOCKED`.

**Where we are:** Desk (Windows) is mostly built and runs end to end on a real local model. The phone side is **paused**:
nothing phone-specific has been built since Slice 5a, and every phone check below is `DEVICE-PENDING`.
No full `check --no-daemon --rerun-tasks` result is recorded for `6bd1266` (parallel agents kept OOM-killing Gradle); the lead must run one before the next tag.

**2026-12-26 night day review:** Night reviews the day (deterministic, `day.reviewed` → `day_reviews`) and drafts tomorrow with the real planner (carry-overs first, learned capacity); redesigned Night screen on Desk + phone; Backups moved to Settings: HOST-DONE (`docs/plans/night-day-review.md`).

**2026-12-26 personal patterns:** Dashboard Patterns (≤ 3 on-device insights, accept → habit/slot, hide), call-log + mail-notification metadata connectors: HOST-DONE (`docs/plans/personal-patterns.md`); phone reading DEVICE-PENDING.

**2026-12-26 owner rules + Activity log:** Rules builder (WHEN time/signal → remind / task / suggest habit / quiet nudge, Test dry run, On/Off, undo) and the day-grouped Activity log with system health, phone + Desk: HOST-DONE (`docs/plans/rules-and-activity.md`, `RulesAndActivityTest`); firing on the phone DEVICE-PENDING.

## Per-slice status

| Slice | Desk / host | Phone | Overall | Evidence |
|---|---|---|---|---|
| 1 Project skeleton | DONE | DONE | DONE | MILESTONES Slice 1 |
| 1.1 Hardening | DONE | DONE | DONE | MILESTONES Slice 1.1 |
| 2 Event core | DONE | DONE (`VF_DB_PROBE` PASS on OnePlus 13) | DONE | MILESTONES Slice 2 |
| 3+4 Capture → Now + Reminders | HOST-DONE | DEVICE-PENDING (re-run `scripts/test-all.ps1`) | HOST-DONE | `docs/plans/slice-3-4.md` |
| 5a+5b Goals/habits + Day planner | HOST-DONE (Desk selftest 3–6) | DEVICE-PENDING | HOST-DONE | `slice-5a-goals-habits.md`, `slice-5b-plan-tab.md` |
| 6 Desk + work sensor | PARTIAL (tray/hotkey/overlay visuals OWNER-PENDING; Windows only; default hotkey `Ctrl+Alt+Space` taken on the owner's laptop) | n/a | PARTIAL | `slice-6-desk.md` |
| 7 Sync protocol + Noise | DONE (protocol, Noise vectors, Desk↔Desk TCP) | NOT STARTED (`PipeService` stub, no CORE `SyncBridgeClient`, no NSD, no QR scan) | PARTIAL | `slice-7.md` |
| 7b In-app Desk sync | DONE on 127.0.0.1 only; real LAN OWNER-PENDING (Windows Firewall prompt); OFF by default | NOT STARTED | PARTIAL | `slice-7b-desk-sync.md` |
| 8a Model installer + LlmExecutor | DONE (llama.cpp b13368 + Qwen3-8B, SHA-256 pinned model) | NOT STARTED (`LiteRtLmExecutor`) | PARTIAL | `slice-8ac-brain.md` |
| 8b Plan DSL, Interpreter, gates | DONE (105 policy cases; 9c adds 12 interpreter scenarios = 117) | shared code, not run on device | HOST-DONE | MILESTONES 8b |
| 8c Brain wiring + Ask console | PARTIAL: works, Ask on by default since `6bd1266`, quality ≈ 4.0/5 **self-scored** | NOT STARTED | PARTIAL | `slice-8ac-brain.md`, `brain-quality-fix.md` |
| 8d Remaining tool executors | DONE (real model tool choice 4/6 at the time) | `run_script`/`open_workspace` are Desk-only by design | DONE (Desk) | `slice-8d-brain-tools.md` |
| 9a Retrieval + Reflex | DONE (real EmbeddingGemma); Reflex `area` head weak (QA acc 0.354) | NOT STARTED (no Android embedder; FTS-only) | PARTIAL | `slice-9a-retrieval-reflex.md` |
| 9b Memory + Night Mind + backup | PARTIAL: DAG runs; E preview only; **F, H `not_implemented`**; A2 needs sync; no USB copy; backup identity plaintext | NOT STARTED (no phone fallback / WorkManager) | PARTIAL | `slice-9b-memory-night-backup.md` |
| 9c Self-update | DONE (golden 122/150 after brain fix, safety 117/117); model-file candidates PARTIAL; Night Mind does not call the gates | DEVICE-PENDING (no sandbox on Android → planner candidates can't reach shadow) | PARTIAL | `slice-9c-self-update.md` |
| 10 Voice + connectors | Desk voice PARTIAL (slow on CPU, flaky selftest); rules engine + nudge budget + Desk drift + UPI parser DONE in shared | NOT STARTED (connectors, widgets, tiles, assistant, phone voice) | PARTIAL | `slice-10-desk-voice.md`, `slice-10-shared.md` |
| H1 Key wrapping + app lock + FLAG_SECURE | Desk DONE (DPAPI raw key, rekey migration, lock); real Windows Security dialog OWNER-PENDING | Keystore wrapping NOT DONE; FLAG_SECURE code only (DEVICE-PENDING) | PARTIAL | `h1-desk-keys-lock.md` |
| H2 Guardian | Desk DONE (`--phase guardian` with fakes); mutual watchdog stub | `GuardianWorker` NOT STARTED | PARTIAL | `h2-guardian.md` |
| H3 Release builds, signing, PGP retry | NOT STARTED (descoped by the lead this round) | — | NOT STARTED | BUILD_PLAN H3 |
| H4 Threat model, SBOM, final audit | DONE except reproducibility (no verdict) | — | PARTIAL | `h4-threat-model-sbom.md`, `THREAT_MODEL.md`, `AUDIT_REPORT.md` |
| Desk QA + UX fix round | DONE for the fixed items (single instance, DateParser, ranked Now, Morning Pack, honest night verdict) | — | DONE (UI hooks pending) | `docs/qa/desk-qa-2026-12-25.md`, `desk-ux-fix.md` |
| Brain quality fix (rounds 1+2) | PARTIAL (see gaps) | — | PARTIAL | `brain-quality-fix.md` |
| iOS app shell | — | — | BLOCKED (needs macOS) | HANDOFF §6 |
| Local MCP (Desk, stdio) + skill map (2026-12-26) | HOST-DONE (unit tests + `--phase mcp`); real MCP client (e.g. Claude Desktop) OWNER-PENDING | Skills screen via More (compile only, DEVICE-PENDING) | PARTIAL | `docs/mcp.md` |

## Known gaps (real, as of `6bd1266`)
- **Brain quality:** ≈ 4.0/5 on the QA 25-request set, **self-scored** by the agent that made the fix (no independent re-score) on Qwen3-8B Q4_K_M. 9c golden **122/150**, safety **117/117**. Still wrong: QA #3 (reminder on an existing item) and #7 (task that already exists); 3 injection plans end `planner_failed` (safe, but no helpful reply). `ask_user` is rarely chosen.
- **Voice is slow on CPU:** whisper.cpp b5907 CPU build, RTF ≈ 1.3 on a quiet machine (3–6× under load), ≈ 2.5 s model-reload floor per utterance, SAPI reply 7.6–8.6 s for one line, Hinglish word match 0.30–0.40. The voice selftest was flaky in QA (1 of 2 runs FAIL) and its ask leg has no real brain. Voice is **not gated by the H1 app lock**.
- **Sync is not tested on a real LAN.** Every run used 127.0.0.1. Turning it on needs the owner to accept the Windows Firewall prompt (allow Java on **Private** networks only). No NSD; no phone side.
- **Mutual watchdog is a stub** (`NoPeerWatchdog.lastPeerHeartbeatMs() = null`); the Health screen says "not wired (needs sync)".
- **No reproducibility verdict:** `scripts/verify-reproducible.ps1` run 2 was killed by memory pressure; descoped to H3.
- **Threat model items still OPEN** in `docs/THREAT_MODEL.md` (as written, not yet re-reviewed after H1/H2/9b/9c merged): T1, T2, T3, T5, T6, T7, T11, T13, T16, T17, T19, T20, T21, T24, T29, T33, T34, T36, T37. Some are addressed on Desk in code since then (T1/T3 by H1 DPAPI raw key + key out of the URL; T34 and T37 by H2 clock guard, refresh fix, dead letter; T29 by 9c gates) but stay OPEN until the threat model owner re-reviews them. Unaddressed in code: T2 (phone key), T5 (raw capture text forever), T11/T17 (LINK not built), T16 (sync thread-per-connection, no cap), T19/T20 (llama-server attach + no API key), T21/T33 (llama-server binary not hash-pinned), T36 (request-code collisions).
- **Night Mind:** F (judge) and H (eval gates) are `not_implemented`; `--phase night` now prints `PARTIAL missing=…` (exit 0).
- **No backup identity protection:** `<profile>/backup-identity.txt` is plaintext age format (no DPAPI, no paper QR).
- **`scripts/final-audit.ps1` not re-run** after H1, H2, Slice 10 shared, the UX fix and the brain fix.
- **UI** (see QA report): Plan tab still opens at 07:00, debug strings (`caps:USER`, raw traces, `τ`) still visible, no "+N more" hook for the ranked Now. These belong to the UI redesign below.
- **Selftest `--phase ui` does not exist on main.** `DeskSelfTest` maps unknown phase names to phase 1 (`toIntOrNull() ?: 1`), so `--phase ui` silently runs phase 1 and can print `DESK_SELFTEST_PHASE1=PASS`.

## Pending merge (lead will update)
Not on `main` yet. Do not mark anything here DONE until it merges and the lead records the evidence.
- **Phone completion** (`docs/plans/phone-completion.md`): shared §9 initiator + phone sync over LINK (host contract
  test vs the real Desk responder PASS), LINK PipeService, QR pairing, UPI NotificationListener → rules, phone Guardian
  + safe mode, Keystore-wrapped DB key with in-place rekey, harness section. Everything on the device is DEVICE-PENDING.
- **Phone follow-up** (same plan doc, "Follow-up" table): §3.1 phone model installer (SAF → SHA-256/size vs bundled
  placeholder `phone-models.json` → app-private copy → `local_models`, previous kept; host-tested), Ask "AI model not installed —
  Install / Use Desk", nudge "Stop suggesting this" → `RulesEngine.mute`, LINK host tests (17 PASS), `phone-test.ps1 -Smoke`.
- **UI redesign** (QA top-10 items 7–9: Plan opens at now + now line + capped Not-today, jargon removed, "+N more in Inbox", card height; possibly a `--phase ui` selftest).
- **Security residuals:** llama-server binary hash pin + per-launch API key / no attach to foreign servers (T19/T20/T21); sync connection cap (T16); backup identity DPAPI wrapping; voice refuses to record/speak while locked.
- **Night Mind F/H** (judge + eval gates wired into the DAG) **+ Desk installer** (MSI/packaging).
