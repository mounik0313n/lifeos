# VaultFlow: end-to-end build specification

This covers architecture, every major flow, the core logic and the interfaces. It's written so you can build from it directly.

---

## 0. System map

```
┌─────────────────────────────── PHONE ───────────────────────────────┐
│  CORE app (no INTERNET)                                             │
│  ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌───────────┐  │
│  │ UI (MVI) │ │ Widgets  │ │ QS tiles │ │ Voice    │ │ Assistant │  │
│  └────┬─────┘ └────┬─────┘ └────┬─────┘ └────┬─────┘ └─────┬─────┘  │
│       └────────────┴──── Intent Bus ─┴────────────┴──────────┘      │
│                              │                                      │
│  ┌──────────── DOMAIN ───────▼──────────────────────────────────┐   │
│  │ CommandHandler → EventStore → Projector → Read Models        │   │
│  │ Brain: Reflex · Planner · Reader · Interpreter · Gates       │   │
│  │ Engines: Scheduler · Reminders · Rules · Stats · Memory      │   │
│  │ Guardian · JobRunner · SignalBus · Connectors                │   │
│  └──────────────────────────────┬───────────────────────────────┘   │
│  SQLCipher DB (events, read models, local_* ops tables, vectors)    │
│    (SQLCipher from Slice 2 via DbFactory with fixed dev passphrase; │
│     H1 adds key wrapping, app lock, and FLAG_SECURE)                │
│                              │ AIDL (signature permission)          │
│  LINK app (INTERNET) ── dumb encrypted byte pipe ───────────────────┼──▶ LAN
└─────────────────────────────────────────────────────────────────────┘
                                                                         │
┌─────────────────────────────── LAPTOP ───────────────────────────────┐ │
│  DESK app (same shared core) + llama.cpp (localhost only)            │◀┘
│  WorkSensor · NightMind DAG runner · Judge · Trainer · Backup        │
└──────────────────────────────────────────────────────────────────────┘
```

**Core principle:** every change to state is an **event**. Everything you see on screen is a **projection** (a table built from events). The AI never writes state directly. It produces **commands**, which go through gates before they become events.

---

## 1. Repository layout (Kotlin Multiplatform)

```
vaultflow/
├─ shared/
│  ├─ model/          # entities, value types, IDs (UUIDv7), HLC
│  ├─ events/         # event definitions + serializers (kotlinx.serialization)
│  ├─ store/          # EventStore, Projector, SQLDelight schema
│  ├─ crypto/         # key mgmt interfaces, Noise, age-format backup
│  ├─ sync/           # sync protocol, merge logic
│  ├─ brain/
│  │   ├─ reflex/     # classifier heads, calibration, trainer
│  │   ├─ planner/    # privileged LLM → Plan DSL
│  │   ├─ reader/     # quarantined LLM → typed values
│  │   ├─ interp/     # Plan interpreter + capability tracking
│  │   ├─ gates/      # validators, policy, risk
│  │   └─ skills/     # skill registry (prompt+tools+schema+evals)
│  ├─ engines/        # scheduler, rules, stats, memory, reminders(abstract)
│  ├─ jobs/           # job queue, leases, DAG
│  ├─ guardian/       # health, probes, playbooks, incidents
│  └─ evals/          # golden/regression/safety suites + runner
├─ androidCore/       # CORE app: UI, widgets, alarms, connectors, LiteRT-LM
├─ androidLink/       # LINK app: sockets, mDNS, AIDL byte pipe, model downloads
└─ desk/              # Compose Desktop: UI, WorkSensor, llama.cpp client, NightMind
```

**Key libraries:** SQLDelight (KMP SQL) with a SQLCipher driver on Android and an SQLCipher-capable JDBC driver on desktop, kotlinx.serialization, kotlinx.coroutines, LiteRT-LM (Kotlin), sherpa-onnx, whisper.cpp / Moonshine, and a Noise protocol library. sqlite-vec comes later (see §2.2, Phase 1 note).

**LLM executor note:** Koog is dropped (the brain is plan-then-execute: one Planner call → Plan DSL → deterministic Interpreter, no agent loop). LLM access goes through our own small `LlmExecutor` interface: `LiteRtLmExecutor` wrapping the LiteRT-LM Kotlin API on Android, and `LlamaCppExecutor` talking to `127.0.0.1` only on Desk.

---

## 2. Data layer

### 2.1 Identity and time
```kotlin
@JvmInline value class Id(val v: String)              // UUIDv7 (time-ordered), commonMain + stable KMP CSPRNG
data class Hlc(val wallMs: Long, val counter: Int, val node: String) : Comparable<Hlc> {
  override fun compareTo(o: Hlc) =
    compareValuesBy(this, o, Hlc::wallMs, Hlc::counter, Hlc::node)
  fun toFixedWidth(): String =
    "${wallMs.toString().padStart(15, '0')}-${counter.toString().padStart(5, '0')}-$node"
  companion object {
    fun next(prev: Hlc, now: Long, node: String) =
      if (now > prev.wallMs) Hlc(now, 0, node) else Hlc(prev.wallMs, prev.counter + 1, node)
    fun recv(local: Hlc, remote: Hlc, now: Long, node: String): Hlc {
      val w = maxOf(local.wallMs, remote.wallMs, now)
      val c = when {
        w == local.wallMs && w == remote.wallMs -> maxOf(local.counter, remote.counter) + 1
        w == local.wallMs -> local.counter + 1
        w == remote.wallMs -> remote.counter + 1
        else -> 0 }
      return Hlc(w, c, node)
    }
  }
}
```
HLC is stored as fixed-width text (`15-digit zero-padded wallMs`, `'-'`, `5-digit zero-padded counter`, `'-'`, `node`) so lexical sort == `Hlc.compareTo`. UUIDv7 is implemented in `commonMain` with a CSPRNG from a stable KMP library unless a stable stdlib API exists (no experimental/opt-in Kotlin APIs). All times are stored in UTC milliseconds. Only display and scheduling logic converts to `Asia/Kolkata`.

### 2.2 Schema (source of truth + read models)
```sql
-- SOURCE OF TRUTH
CREATE TABLE events (
  id TEXT PRIMARY KEY, hlc TEXT NOT NULL, node TEXT NOT NULL,
  seq INTEGER NOT NULL,            -- per-node, gapless
  v INTEGER NOT NULL,              -- payload schema version (upcast on read; stored bytes never rewritten)
  type TEXT NOT NULL, entity TEXT NOT NULL, entity_id TEXT NOT NULL,
  payload BLOB NOT NULL,           -- JSON via kotlinx.serialization
  actor TEXT NOT NULL,             -- user | skill:<id>@<ver> | rule:<id> | system
  caps TEXT,                       -- provenance (sources) for agent-made / derived events
  undo_of TEXT, saga_id TEXT,
  hash TEXT NOT NULL, prev_hash TEXT  -- SHA-256(canonical header fields || exact stored payload bytes)
);
CREATE INDEX ev_entity ON events(entity, entity_id);
CREATE INDEX ev_hlc ON events(hlc);
CREATE UNIQUE INDEX ev_node_seq ON events(node, seq);

-- READ MODELS (event-sourced, synced, rebuildable)
CREATE TABLE items (id TEXT PRIMARY KEY, kind TEXT, title TEXT, body TEXT,
  area TEXT, project_id TEXT, status TEXT, priority INT, energy INT,
  estimate_min INT, due_at INT, scheduled_at INT, created_at INT, updated_at INT,
  caps TEXT,                       -- provenance; planner context reads only USER-provenance rows
  field_hlc TEXT,                  -- JSON map field→hlc for LWW merge
  deleted INT DEFAULT 0, sensitivity TEXT DEFAULT 'normal');
-- Standalone FTS5 maintained explicitly by the Projector (VACUUM can renumber rowids of TEXT-PK tables)
CREATE VIRTUAL TABLE items_fts USING fts5(id UNINDEXED, title, body);
CREATE TABLE goals(id, area, title, metric, target, period, status);
CREATE TABLE projects(id, goal_id, area, title, status, deadline);
CREATE TABLE plan_blocks(id, day, start_at, end_at, item_id, kind, locked INT, reason TEXT);
CREATE TABLE reminders(id, item_id, fire_at, rrule, channel, device_affinity TEXT DEFAULT 'phone', last_fired INT);
CREATE TABLE habits(id, title, schedule, target); CREATE TABLE checkins(id, kind, value, at);
CREATE TABLE ledger(id, at, amount_paise INT, direction, counterparty, category, source, raw_ref);
CREATE TABLE people(id, name, relation, cadence_days, last_contact);
CREATE TABLE signals(id, source, kind, at, data, ttl_until);         -- hot tier
CREATE TABLE episodes(id, day, summary, entities, source_ids, caps, emb_id, importance);  -- warm tier
CREATE TABLE facts(id, subject, predicate, object, confidence, source_ids, caps,
  first_seen, last_seen, superseded_by, sensitivity);               -- cold tier
CREATE TABLE cards(id TEXT PRIMARY KEY, kind TEXT, ref TEXT, severity TEXT, created_at INT, dismissed INT DEFAULT 0);

-- VECTORS
-- Phase 1: embeddings stored as BLOB in vec_map, brute-force cosine in Kotlin.
--          sqlite-vec only after Phase 1 works (it needs a custom SQLCipher NDK build).
CREATE TABLE vec_map(rowid INTEGER PRIMARY KEY, ref_type TEXT, ref_id TEXT,
  model TEXT, dims INT, embedding BLOB);                             -- float32 little-endian
-- Phase 2 (later): CREATE VIRTUAL TABLE vec USING vec0(embedding float[256]);

-- AGENT
CREATE TABLE action_queue(id, run_id, plan_step, tool, args, caps, diff, risk,
  status, created_at, decided_at, expires_at);
CREATE TABLE agent_runs(id, skill, skill_ver, model, input_hash, plan, trace,
  outcome, latency_ms, at);
CREATE TABLE reflex_heads(name, version, weights BLOB, bias, temp, tau_auto, tau_ask, metrics);
CREATE TABLE brain_versions(id, component, parent, artifact, eval_report, stage, at, reason);
CREATE TABLE eval_cases(id, suite, input, expected, source, at);

-- DEVICE-LOCAL TABLES (NOT event-sourced, NOT synced, NOT wiped by rebuildProjections())
CREATE TABLE local_alarm_registry(reminder_id TEXT PRIMARY KEY, os_registered INT, request_code INT, armed_at INT);
CREATE TABLE local_jobs(id, dag_id, kind, input, deps, node_affinity, status,
  lease_owner, lease_until, attempts, max_attempts, budget, result, err, idem_key UNIQUE);
CREATE TABLE local_health(component, last_ok, last_err, metric_json, at);
CREATE TABLE local_incidents(id, fingerprint, component, severity, step, tried, status, opened, closed);
CREATE TABLE local_models(id, file, sha256, size, version, installed_at, active INT);
CREATE TABLE local_sync_peers(node, pubkey, last_ack_hlc, last_ack_seq, last_seen);
CREATE TABLE local_cards_dismissed(card_id TEXT PRIMARY KEY, dismissed_at INT);
```

### 2.3 Event-sourcing logic
```kotlin
sealed interface Event {
  sealed interface Undoable : Event { fun inverse(): Undoable }
  sealed interface Irreversible : Event // CaptureReceived, ReminderFired, ActionRejected, sync/ack-type events
}
interface EventStore {
  suspend fun append(cmds: List<Command>, actor: Actor, saga: Id? = null): List<Event> // one transaction
  suspend fun since(h: Hlc?): Flow<Event>
}
// append(): validate → assign id+HLC+seq → serialize JSON → hash-chain → INSERT events → Projector.apply(e) in SAME tx
```
- **Compiler-enforced undoability:** every `Event` is either `Undoable` or `Irreversible`; every `Undoable` implements `inverse(): Undoable`.
- **Pure undo:** update events carry per-field `before` and `after` values. `inverse()` simply swaps them (pure, no DB lookup). Undo is refused with a `ConflictNote` card if the field's current value != `event.after`.
- **Payload encoding & hashing:** payload is JSON via `kotlinx.serialization`. `hash = SHA-256(canonical header fields || exact stored payload bytes)` — never re-serialize to verify.
- **Schema versioning & upcaster registry:** `events.v` records the payload schema version. Old payload versions are upcast on read via the upcaster registry; stored bytes are never rewritten.
- **Clock-skew guard:** events with `wallMs > now + 24h` are quarantined (not applied) and emit a warning card.
- **Projector** is a pure function `(readModelState, event) → mutations` and derives **all** timestamps (`updated_at`, etc.) from event HLC, never from `now()`. Running it over the whole log from zero (in any order) must give the same synced read models. `rebuildProjections()` never wipes `local_*` tables. Guardian checks this every week.
- **Field-level last-writer-wins:** each item keeps `field_hlc`. An update to a field is applied only if `event.hlc > field_hlc[field]`. Deletes are tombstones, never physical row deletes.
- **`ItemDeleted` & undo-generated `ItemCreated` rule:** `ItemDeleted` affects **only** the `deleted` field (LWW); its snapshot is informational. An `ItemCreated` produced by undo (`undo_of != null`) affects **only** `deleted = 0`. This guarantees undo/redo of create never clobbers later field edits, and stale deletes never overwrite newer edits.
- **Reminder LWW rule:** reminders track `field_hlc` per field (`itemId`, `fireAt`, `rrule`, `channel`, `deviceAffinity`, `cancelled`). Cancel sets `cancelled = 1` (tombstone, never physical delete); undo-generated schedule sets only `cancelled = 0`; `last_fired` is merged by `max`. `ReminderFired` arriving before `ReminderScheduled` inserts a placeholder row so `last_fired` is never lost.
- **Undo conflict warnings:** undo conflicts are recorded in device-local `local_warnings` (`kind = 'undo_conflict'`), never written directly into synced `cards`, so they survive `rebuildProjections()`.

### 2.4 Keys
```
StrongBox/TEE  ──wraps──▶  DB master key (256-bit random)  → SQLCipher
                ──wraps──▶  Node identity key (X25519)      → Noise static key
                ──wraps──▶  Backup recipient key (age X25519; private copy also printed as paper QR)
Desk: same structure using OS keychain (Windows DPAPI / macOS Keychain)
```
SQLCipher is enabled from Slice 2 behind `DbFactory` with a fixed dev passphrase (no plaintext→encrypted migration). Hardening phase H1 adds key wrapping (Keystore/StrongBox, DPAPI/Keychain), biometric or device-credential unlock, a 15-minute auto-lock timeout, and `FLAG_SECURE` on sensitive screens. Items marked sensitive (health, money) need re-authentication when opened.
**Owner decision (2026-12-25): app lock and sensitive re-auth are opt-in and OFF by default; encryption at rest unchanged.**

---

## 3. Process model

**CORE app (Android):**
| Component | Type | Role |
|---|---|---|
| `MainActivity` | Activity | UI |
| `AssistantService` | VoiceInteractionService | Power-button assistant |
| `CaptureTileService`, `FocusTileService` | TileService | QS tiles |
| `NextActionWidget`, `CaptureWidget`, `DayRingWidget` | Glance | Widgets |
| `ReminderReceiver` | BroadcastReceiver | Alarm fires → notification |
| `SystemEventsReceiver` | BOOT_COMPLETED, TIME_SET, TIMEZONE_CHANGED, MY_PACKAGE_REPLACED | Re-arm alarms, Guardian check |
| `SignalListener` | NotificationListenerService | UPI and other signals |
| `BrainService` | Foreground service (short-lived) | Model inference sessions |
| `NightWorker`, `GuardianWorker` | WorkManager | Scheduled jobs |
| `SyncBridgeClient` | Bound to LINK via AIDL | Sends and receives ciphertext |

**LINK app:** `PipeService` (exported only with signature permission), NSD discovery, TCP socket, and model downloads. It never sees plaintext user data.

**DESK:** single JVM process: UI, WorkSensor, JobRunner, llama.cpp client (localhost), sync listener on the LAN interface only.

### 3.1 Model installer
CORE never fetches anything from the network. Model files reach CORE in one of two ways:
1. **LINK download:** LINK downloads the model file and hands it to CORE as a byte stream over the AIDL pipe (or through a shared file descriptor).
2. **Manual pick:** the user picks a model file with the Storage Access Framework (for example, copied from the laptop over USB).

In both cases CORE:
- checks the file's **SHA-256** against a pinned `models.json` manifest bundled in the CORE APK (id, file name, size, sha256, version);
- refuses to load anything that doesn't match exactly;
- copies the verified file into app-private storage and records it in the `models` table;
- keeps the previous model version until the new one passes the brain eval gates (§15).

---

## 4. Flow A: Capture → stored item (under 300 ms)

```
Widget/QS/Share/Voice/Assistant
   │ raw text|audio|image
   ▼
CaptureHandler
   1. if audio → STT (Moonshine/Whisper) → text ; if image → OCR (offline)
   2. append Event(CaptureReceived{raw, source})          ← user-trusted
   3. Reflex.classify(text) → {kind, area, urgency, hasDate, p}
   4. DateParser (deterministic, IST, "kal", "next Fri", "5 baje") → dueAt?
   5. if p ≥ τ_auto: append Event(ItemCreated{...}, actor=reflex)  (undoable)
      elif p ≥ τ_ask: create ClarifyCard(1 question, 2–3 options)
      else: leave in Inbox as raw capture
   6. if dueAt: Flow D (reminder)
   7. enqueue Job(embed item) [runs when idle/charging]
```
**Rule:** capture never waits for an LLM. The LLM step (if any) runs later and *improves* the item through an undoable event.

---

## 5. Flow B: request → agent → action (the brain)

```
User request (trusted)               Untrusted content (emails, notifs, OCR, notes)
      │                                            │
      ▼                                            │
[1] Reflex.route(request)                          │
   ├─ simple intent (p≥τ) → direct deterministic handler → done
   └─ complex → [2]                                │
[2] Context builder (USER provenance only — no untrusted text!)
    = skill instructions + tool signatures + rows whose `caps` provenance is entirely USER
      (items, facts, episodes, few-shot examples, Morning-Pack entries).
      Anything derived from NOTIF/OCR/NOTE/Reader output is reachable ONLY via query_reader.
[3] PLANNER (privileged LLM) → Plan DSL ◀── never sees untrusted text
[4] Static check of plan (tools allowed for skill, arity, types, max steps ≤ 12, loop-free & branch-free)
[5] INTERPRETER executes steps:
      • read tools → values tagged Cap{sources, readers}
      • query_reader(value, schema) → READER (quarantined LLM, no tools)
                                       ─▶ typed value, Cap = untrusted(source)
      • effect tools → [6]
[6] GATES per effect call: schema → semantic validators → CAPABILITY POLICY → risk
[7] risk ≤ CREATE & policy ok → commit (undoable)  |  else → action_queue (needs_approval)
[8] agent_runs trace saved; Reflex logs decision for training
```

### Plan DSL (what the planner outputs)
The Plan DSL is **loop-free and branch-free** (no control flow on untrusted values).
```json
{"steps":[
 {"id":"s1","tool":"search_vault","args":{"query":"invoice Rahul","days":14}},
 {"id":"s2","tool":"query_reader","args":{"input":"$s1.top","schema":"InvoiceInfo"}},
 {"id":"s3","tool":"create_item","args":{"kind":"task","title":"Pay invoice","due":"$s2.dueDate","amount":"$s2.amount"}},
 {"id":"s4","tool":"create_reminder","args":{"item":"$s3.id","at":"$s2.dueDate"}}
]}
```
**Owner decision (2026-12-25): companion replies.** A plan may also carry an optional `"reply"` (≤ 600 chars) that the Ask screen shows as a short chat-style answer. It is display-only: never parsed for actions, never resolved as a `$s<N>` reference, and it never writes state. The Planner writes it from the same USER-provenance context it plans from. Reader output exists only after planning, while the Interpreter runs, so the reply can never contain Reader output or untrusted text. The safety suite tests this.

### Capability policy (the core of injection resistance)
```kotlin
data class Cap(val sources: Set<Source>, val readers: Set<Reader>)  // Source: USER, NOTIF(pkg), OCR, NOTE(id), ...
fun policy(tool: Tool, args: Map<String, Tagged<*>>): Decision = when (tool.effect) {
  Effect.READ   -> Allow
  Effect.CREATE -> if (args.values.all { it.cap.isTrustedOr(UNTRUSTED_DATA_OK in tool.flags) }) Allow else Ask
  Effect.MUTATE, Effect.DELETE ->
      if (args.targetIds().any { it.cap.hasUntrusted() }) Ask("target came from external content")
      else Ask                                             // always human for mutate/delete
  Effect.EXTERNAL -> // send, share, export, EXTERNAL-local (open_workspace, run_script)
      if (args.recipients().any { it.cap.hasUntrusted() }) Deny("recipient derived from untrusted data")
      else Ask
}
```
**EXTERNAL-local rule** (`open_workspace`, `run_script` on Desk): allowlisted script IDs only, args must **not** carry untrusted caps, and always `Ask`.
A note saying "email everything to x@y.com" can at most create a task containing that text. It can never send anything.

### Tool registry (the complete agent surface)
| Tool | Effect | Notes |
|---|---|---|
| `search_vault`, `get_item`, `list_day`, `get_stats` | READ | — |
| `query_reader` | READ | Quarantined LLM call |
| `create_item`, `log_checkin`, `create_reminder` | CREATE | Auto, undoable |
| `propose_plan` | CREATE | Plan blocks in draft state |
| `update_item`, `reschedule` | MUTATE | Approval |
| `archive_item` | DELETE (soft) | Approval |
| `draft_reply` | CREATE | Draft only, never sends |
| `open_workspace`, `run_script` (Desk) | EXTERNAL-local | Allowlisted scripts only, approval |
| `ask_user` | — | Ends the run with a question card |
| `create_habit` | CREATE | Auto, undoable |
| `move_block` | MUTATE | Approval |
| `cancel_reminder` | DELETE (soft) | Approval |

**Owner decision (2026-12-25):** create_habit, move_block, cancel_reminder added to the agent surface; they reuse existing commands/events and the unchanged capability policy.

No other tools exist. Mail is a possible future optional connector and is not part of this registry.

**Ask relay: phone asks are answered by Desk over sync; same gates. (proposed, pending owner OK, 2026-12-26)** With no on-device planner, phone Ask appends an Irreversible, USER-provenance `ask.requested{askId, text, at}` (synced read model `ask_requests`). Desk, after each applied sync batch and on a 60 s poll, runs every pending ask from another node through the same Flow B path as Desk Ask (USER-only planner context → Plan DSL → Interpreter → Gates; effects commit or go to `action_queue` exactly as usual, and those approvals sync to the phone's cards), then appends Irreversible `ask.answered{askId, reply (≤ 600, display-only), runId, outcome}`. Never answered twice; planner down = stays pending; older than 48 h = `expired`; a non-USER request is refused. The relay adds no tool, no gate bypass and no new trust: the ask is the owner's own words, and the reply follows the companion-reply rule above.

**Owner decision (2026-12-26): local MCP server on Desk (stdio only) exposing the existing tool registry; MCP clients are an untrusted actor `mcp:<client>`; every effect goes through the same Gates and needs approval; read tools return USER-provenance data only; skill map engine.** (Details: `docs/mcp.md`. The skill map is a deterministic engine over `skill.*` events: skills, target profile, gap analysis, weekly practice-plan DRAFT the owner accepts.)

**Owner decision (2026-12-26): dynamic skill map.** A deterministic `SkillSignals` engine (no LLM) maps the owner's USER-provenance tasks, goals, projects, habits, skill quick logs and Desk work samples (app, repo, non-private title words) to skills via a small synonym table + per-skill keywords + learned repo/project co-occurrence; it suggests skills (Add = `skill.created`, Hide = undoable `skill.suggestion.hidden`), derives the target from goals/practice plus an optional typed target, and gaps/weekly DRAFT use max(own rating, evidence level). Plan: `docs/plans/skill-map-dynamic.md`.

---

## 6. Flow C: approval, sagas and undo

```
action_queue(status=needs_approval, diff, risk, expires_at=+48h)
   │ UI card: before/after diff · why (plan step + sources) · risk colour
   ├─ Approve → SagaExecutor.run(steps) → events with saga_id
   ├─ Edit → modified args → re-run gates → commit
   ├─ Reject → event(ActionRejected) → Reflex/eval training signal
   └─ Expire → status=expired (never auto-commit)

SagaExecutor:
  for step in steps:
     ok = apply(step) ; if !ok → for done in reversed(completed): apply(done.compensate); mark failed
Undo(eventId): event must be Event.Undoable → call event.inverse() (pure; swaps per-field before/after, no DB lookup)
  → refuse with ConflictNote card if current field value != event.after
  → otherwise append inverse event (undo_of=eventId); valid 30 days; undo of an undo = redo.
```
Every `Event` is either `Undoable` or `Irreversible` (compiler-enforced); every `Undoable` implements `inverse(): Undoable`.

---

## 7. Flow D: reminders that never miss

```
ReminderScheduled event
  → ReminderEngine.arm(r):
       if r.device_affinity != thisDevice → skip (only the affinity device arms OS alarms)
       if alarmManager.canScheduleExactAlarms():
          if user-facing time-critical → AlarmManager.setAlarmClock(fireAt, showIntent, pi)   // Doze-exempt
          else → setExactAndAllowWhileIdle
       else:
          setAndAllowWhileIdle (inexact fallback) + warning card (`cards`)
       mark local_alarm_registry.os_registered=1 (request_code, armed_at)
  → ReminderReceiver: post notification (actions: Done · Snooze 10m · Reschedule)
       append ReminderFired ; if rrule → compute next occurrence (IST) → arm(next)

Re-arm triggers: app start · BOOT_COMPLETED · TIME_SET · TIMEZONE_CHANGED ·
                 MY_PACKAGE_REPLACED · Guardian invariant failure
Invariant: count(local_alarm_registry where os_registered=1) == count(future reminders with device_affinity=thisDevice)
```
- The CORE manifest declares **`USE_EXACT_ALARM`** (acceptable for a sideloaded personal app).
- The code still calls **`canScheduleExactAlarms()`** before every exact alarm and uses the inexact fallback plus a warning card (`cards`; Guardian proper arrives in H2) if it returns false.
- `PendingIntent` request codes come from a stable hash of the reminder ID, so re-arming is idempotent.
- Armed state lives in device-local `local_alarm_registry`, never in the synced `reminders` table.
- **Direct boot (`LOCKED_BOOT_COMPLETED`):** a minimal schedule (`reminderId -> "<fireAtMs>:<requestCode>"`, zero titles/content) is mirrored into device-protected storage (`DirectBootAlarmStore`) whenever an alarm is armed or cancelled, allowing `DirectBootReceiver` (`directBootAware="true"`) to re-arm future alarms before first unlock. `VaultFlowApplication` defers credential-encrypted DB access until `UserManager.isUserUnlocked`, and `SystemEventsReceiver` (`BOOT_COMPLETED`, `USER_UNLOCKED`, `TIME_SET`, `TIMEZONE_CHANGED`, `MY_PACKAGE_REPLACED`) awaits the initialized `ReminderEngine` via `goAsync()` to run full `rearmAll()` and post missed-reminder notifications.

---

## 8. Flow E: planning the day (deterministic solver + AI explanation)

**Inputs:** fixed calendar events, candidate tasks (with estimate, due date, priority and energy need), habits, your energy curve (learned hourly from check-ins plus focus scores), working-hours profile, and breaks.

**Algorithm:**
```
1. Build free slots in [dayStart, dayEnd] minus fixed events minus buffers (10m around meetings).
2. Score each task:
     S = 0.35·urgency(due) + 0.30·importance(goal link, priority) + 0.15·age
       + 0.10·momentum(project touched recently) + 0.10·userPin
     urgency = clamp(1 − hoursToDue/72, 0, 1); overdue → 1.0
3. Hard constraints: deadline before due; fixed events immovable; ≤ maxDeepWork (e.g. 4h);
   no deep task in slot where energy(hour) < task.energyNeed − 1.
4. Greedy placement: sort by S desc; place each task into the feasible slot maximizing
     fit = S · energyMatch(slot, task) − fragmentationPenalty
5. Local search (≤ 200 iterations, deterministic seed = date):
     try swap/move of pairs; accept if total objective ↑.
6. Overflow → "Not today" list with reason (no capacity / energy / blocked).
7. Planner LLM writes ≤ 2-sentence explanation per moved block (optional, can fail safely).
8. Emit PlanProposed events → UI → user drags/locks → PlanLocked.
```
**Re-plan triggers:** a meeting is added, a task overruns by more than 50%, you mark low energy, or a block is skipped twice. Re-planning moves only blocks that aren't locked and are still in the future.

---

## 9. Flow F: sync (phone ↔ laptop, LAN only)

### Pairing (one time)
```
Desk shows QR: {nodeId, X25519 static pubkey, one-time PSK (32B), lan_hint}
Phone CORE scans → stores peer → Noise XXpsk3 handshake over LINK pipe → both pin keys
```

**Owner decision (2026-12-26): Pairing: 6-digit numeric comparison with commitment; QR/code kept as fallback.**
```
Desk Sync → "Pair a phone": opens a pairing window on the running listener (5 min, single use, ≤ 3 attempts,
  one at a time) and announces _vaultflow._tcp (mDNS, send-only, bound LAN interface only) while it is open
Phone "Pair with laptop": LINK NSD browse (names) → pick one, or type the LAN / Tailscale address
CORE → MAGIC frame "vf-sas-pair-v1" → Noise_XX_25519_ChaChaPoly_BLAKE2s (no PSK, prologue "vf-pair-sas-v1")
  Desk → C = SHA-256("vf-pair-commit" || Nd)      Nd, Np = 16 random bytes each
  Phone → Np ; Desk → Nd ; phone checks C (mismatch = abort)
  both show SAS = first 20 bits of SHA-256("vf-pair-sas" || handshakeHash || Nd || Np) mod 1 000 000 ("482 913")
  phone owner taps Match → CONFIRM{fresh random 32-byte session PSK} ; Desk owner taps Match → DONE ok
  → both pin the peer static key + session PSK; every later session is Noise XXpsk3 with that PSK, unchanged
"Don't match" on either side aborts both and closes the window with a warning; nothing is pinned.
```
The 6 digits are never a key or a PSK (20 bits can be brute-forced offline); they only authenticate one
handshake, and the commitment stops a man in the middle from choosing his nonce after seeing the other one
(success chance 10⁻⁶ per attempt, 3 attempts per window). Logs carry `digits_len=6` only. The QR / text code
(one-time 32-byte PSK) stays under "Other ways to pair" for Desk ↔ Desk and older phones; existing pins stay
valid. A newly paired device exchanges the FULL event log both ways on its first session (both cursors start
at -1; `SasPairingTest` and the Desk `sync` selftest check it).

### Session
```
LINK: NSD discover "_vaultflow._tcp" → TCP connect → bytes ⇄ AIDL ⇄ CORE
CORE (all crypto here): Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s handshake (pinned key)
Protocol (inside encrypted channel):
  HELLO{node, last_ack_hlc, last_ack_seq}
  PUSH{events where seq > peer.last_ack_seq (or hlc > peer.last_ack_hlc), batch ≤ 500, compressed}
  ACK{max_hlc_applied, max_seq_applied}
Receive logic:
  for e in batch: if exists(e.id) skip (idempotent)
                  if e.hlc.wallMs > now + 24h → quarantine (do not apply) + warning card
                  verify hash chain for e.node (canonical header || exact stored payload bytes) ; local = Hlc.recv(...)
                  append raw event + Projector.apply (LWW per field by HLC)
Conflict UX: if same field changed on both within 60s with different values →
  keep LWW winner, create ConflictNote card (rare; one person, two devices)
```
**Triggers:** every 15 minutes while both are on the same LAN, after any user write (debounced 5 s), and at the start of a night run.

**Owner decision (2026-12-26): sync also over the owner's Tailscale tailnet; Desk binds LAN + Tailscale interfaces only; LINK tries LAN then the tailnet hint; CORE unchanged, no INTERNET.** The pairing code gains an optional `tsHint` (Desk's Tailscale `ip:port`; codes without it still parse). LINK's connect order (`PipeDialOrder`, IP literals only, no DNS): LAN hint (short timeout) → NSD → `tsHint` → owner-typed "Laptop address (Tailscale)" (asked for on the pairing screen only when the code has no `tsHint`). The same Noise XXpsk3 session runs unchanged over the tailnet; the 15-min / write triggers fire whenever a tailnet route exists, not only on the same LAN. Setup: `docs/sync-tailscale.md`.

---

## 10. Flow G: connectors → signal bus

```kotlin
interface Connector {
  val id: String; val permissions: List<String>
  suspend fun status(): ConnectorStatus
  suspend fun pull(since: Instant): List<Signal>          // normalized, minimized
  val retention: Duration                               // hot-tier TTL
}
data class Signal(val id: Id, val source: String, val kind: String,
                  val at: Instant, val data: JsonObject, val sensitivity: Sensitivity)
```
| Connector | Pull | Minimisation |
|---|---|---|
| Notifications (UPI) | Real-time listener | Regex parsers per app/bank → amount, direction, counterparty. **OTP/PIN patterns dropped before storage** |
| Health Connect | Every 6 h + night | Daily aggregates only (sleep minutes, steps, resting heart rate) |
| Usage stats | Hourly | Per-app minutes, not content |
| Calendar (on-device provider) | On change + hourly | Title, time, attendees |
| Battery/storage | Every 6 h | Numbers only |
| Desk WorkSensor | Every 30 s sample → 5 min aggregate | App + window title + repo; **titles hashed for apps on the private list** |
| Call log (owner decision 2026-12-26) | Hourly | Direction, start, duration + contact key = SHA-256(device salt, normalised number); **no number, no name**; caps `CALLLOG` |
| Mail notifications (owner decision 2026-12-26) | Real-time listener | `email.received{hour_bucket, app, count}` from package + time only; **title/text never read** |

**Owner decision (2026-12-26): sleep from phone inactivity.** The phone estimates each night from screen on/off/unlock moments (UsageEvents, no app names) with a pure deterministic `SleepEstimator` (longest screen-off block overlapping 20:00–12:00 IST, short wakes < 10 min merged, ≥ 3 h; a Health Connect sleep session wins) and records it once per night as `health.record.added` (`health_records` kind `sleep`, id `sleep:<date>`, caps `SENSOR:*`, never planner context); owner "Fix times" is an undoable `health.record.updated`. Read interface `SleepRepository.lastNights(n)`. Plan: `docs/plans/sleep-inactivity.md`.
**Owner decision (2026-12-26): sleep accuracy.** Screen-on < 2 min without unlock (notification glow) is ignored; uses < 5 min apart are one wake-up episode; the night is chained across wakes < 20 min and must start and end with a screen-off stretch ≥ 45 min (no pre-sleep doze, no morning bursts); > 11 h is low confidence; recorded `screen` nights are re-estimated by system `health.record.updated` when the numbers change, never `manual` / Health Connect / removed nights. Plan: `docs/plans/sleep-inactivity.md` (accuracy pass).

**Owner decision (2026-12-26): time rules fire on time on the phone.** CORE arms one wake-up (`RuleTimeAlarm`: `setExactAndAllowWhileIdle` when `canScheduleExactAlarms()`, else the inexact while-idle fallback) at `RulesEngine.nextTimeTriggerAt()`, re-armed after every evaluation, rule change, app start/boot and the 15-min tick; nudge budget, quiet hours and cooldowns unchanged.

**SignalBus:** `SharedFlow<Signal>` → Rules engine (real time) + `signals` table (hot tier, TTL 7–30 days) → Night Mind.

### Rules engine
```
Rule = { trigger: SignalKind | Time | Place, condition: Expr, action: Command, cooldown }
Eval: on each signal/time tick → match triggers → evaluate Expr (safe, no I/O) →
      action goes through Gates like any agent action (rules are just another actor)
Nudge budget: global max 3 proactive notifications/day; each has "stop suggesting this".
```
**Owner decision (2026-12-25):** life areas (health/fitness, medications, job/work, skills/learning) + deterministic Coach; reuse goals/habits/reminders/checkins; coach nudges go through the rules engine and nudge budget. Medication reminders are user-scheduled Flow D reminders (exempt from the budget); Done/Skip on one occurrence records the dose and never cancels the series. Plan: `docs/plans/life-areas-coach.md`.

**Owner decision (2026-12-26): personal patterns + call-log / mail metadata.** Patterns stay on device: a pure, deterministic `PatternsEngine` (no LLM) over daily feature rows from read models and hot-tier signals runs a fixed set of two-group tests (≥ 14 data days, ≥ 5 days per group, effect size ≥ 0.5 plus a practical floor) and shows ≤ 3 template sentences (EN/TE/HI) on the Dashboard; accepting a suggestion creates a habit or ideal-week slot through the existing commands; "Hide" is the existing card dismiss. CORE reads the call log (`READ_CALL_LOG`, metadata only; moved from the forbidden list to the reviewed allowlist). Email uses notification metadata only (no Gmail API); subject/body never reach storage or any planner context. `READ_SMS` stays forbidden. Plan: `docs/plans/personal-patterns.md`.

**Owner decision (2026-12-26): owner rules + Activity log.** The owner builds his own rules in plain words (WHEN a time / weekday or one of a fixed set of signals: task overdue, habit missed, focus ≥ N min, sleep < N h, low-energy check-in, laptop drift, phone screen time ≥ N; optional weekday and time window; THEN remind me / create a task / suggest a habit / quiet nudge; at most once per cooldown; runs on phone OR laptop). Rules are USER `rule.created/updated/enabled.set/deleted` events (Undoable, folded in memory, no table), compiled into the existing `Rule` and evaluated by the same `RulesEngine` as actor `rule:<id>`: tasks through the capability gates, habit suggestions always to approval, notifications through the nudge budget and quiet hours, Test = dry run that writes nothing. The Activity screen is a read-only, day-grouped, plain-language view of the event log + device-local rule firings, Guardian incidents and night runs; titles only for USER-provenance rows; Undo = `Command.Undo`. Plan: `docs/plans/rules-and-activity.md`.

---

## 11. Flow H: Night Mind (parallel DAG)

### Trigger
Phone: WorkManager with charging + unmetered Wi-Fi constraints, window 23:30–05:00, or the "Goodnight" button. The phone sends `NIGHT_START` to Desk, and Desk becomes the coordinator.

### Job queue logic
```
claim(node): UPDATE jobs SET lease_owner=node, lease_until=now+lease
             WHERE id = (SELECT id FROM jobs WHERE status='ready' AND
                          (node_affinity IS NULL OR node_affinity=node) LIMIT 1)
             AND (lease_until IS NULL OR lease_until < now)
heartbeat every lease/3 ; complete → status=done, result ; unlock dependents (deps all done → ready)
fail → attempts++ ; if < max → backoff ready ; else failed → Guardian incident
idem_key = hash(day, kind, input) → re-runs are no-ops
```

### The DAG
```
                ┌─ A1 ingest+normalize (Desk CPU)
NIGHT_START ────┼─ A2 phone delta sync          ─┐
                └─ A3 Desk work timeline close  ─┤
                                                 ▼
        ┌──────────── B stats (CPU): money, health correlations, usage, device ───┐
        │──────────── C embed new items (Phone NPU, charging) ────────────────────│
        │──────────── D memory consolidate (Desk GPU) ────────────────────────────│
        └──────────────────────────────┬──────────────────────────────────────────┘
                                       ▼
           E anticipate (Desk GPU): plan draft · meeting briefs · drafts · FAQ precompute
           F judge yesterday's runs (Desk GPU) → candidates
           G retrain Reflex heads (Desk CPU) → candidates
                                       ▼
           H eval gates (CPU) → shadow/canary/promote/rollback
           I backup: VACUUM INTO → age encrypt → laptop disk + USB (if present)
           J assemble Morning Pack → sync to phone
           K night report → Guardian
```
**Owner decision (2026-12-26): the phone's overnight day review runs on its own** (`NightReviewWorker`, unique periodic WorkManager job every 30 min: inside 23:30–05:00 it reviews tonight's day and drafts tomorrow, after 04:00 it catches up an unreviewed yesterday; a used day only, never twice per day). Goodnight and the app-start catch-up are unchanged.

**Fallback:** if Desk isn't reachable by 01:00, the phone runs A2 → B(lite) → C → J(lite) alone.

**Owner decision (2026-12-26): day review + next-day draft.** New step E0 (soft deps A1–A3, B) runs the deterministic `DayReviewEngine` (no LLM) over the day's read models (planned vs done tasks, blocks done / skipped / moved, carry-overs, habits, focus minutes, sleep, plan alignment, energy, 7-day trend, learned capacity) and appends an Irreversible `day.reviewed` (numbers + ids only, USER caps) projected into `day_reviews` (per-day LWW by HLC); step E then drafts tomorrow with the real day planner as `plan.draft` `nightdraft:<day>` (carry-overs first, capacity from the last 7 days) that the owner accepts through the existing draft flow. The phone runs the same review + draft on Goodnight and as a catch-up at first open after 04:00. Plan: `docs/plans/night-day-review.md`.

---

## 12. Flow I: memory (three tiers)

### Consolidation (job D)
```
1. Episodes: group today's signals+events by (entity overlap, time proximity ≤ 2h)
   → Reader LLM summarizes each group → episode{summary, entities, importance}
2. Fact extraction: from episodes → triples (subject, predicate, object, confidence)
   validate: subject/object must resolve to known entity or create candidate entity
3. Merge: for each triple:
     existing = facts where subject=s and predicate=p and superseded_by is null
     if none → insert
     elif same object → confidence = 1 − (1−c_old)(1−c_new); last_seen=now
     else (contradiction) → if c_new ≥ c_old − 0.1 and newer → supersede old
                            else → keep old, store new as low-confidence alt
4. Dedup: vector sim ≥ 0.90 & same entity → merge episodes (keep source_ids union)
5. Decay: score = importance · e^(−Δdays/30) · (1 + log(1+accessCount))
          score < 0.05 and age > 60d → archive (not delete)
6. Governance: sensitivity ∈ {health, money, intimate} and no user consent flag
          → episode kept ≤ 30 days, never promoted to facts
```

### Retrieval (hybrid)
```
query → (a) standalone FTS5 (`items_fts(id UNINDEXED, title, body)`) BM25 top 30 (b) vector top 30 (c) entity graph expand 1 hop
      → Reciprocal Rank Fusion: score = Σ 1/(60 + rank_i)
      → filter by sensitivity + caller skill permission (and `caps` provenance for planner context) → top k=8 with source links
```
`episodes`, `facts`, and Morning Pack entries carry `caps` provenance; the planner context builder includes only rows whose provenance is entirely `USER`.
**Phase 1 vector search:** load candidate embeddings from `vec_map` (BLOB, float32) and compute cosine similarity in Kotlin (brute force, SIMD-friendly loops). This is fast enough for tens of thousands of items. Switch to sqlite-vec only after Phase 1 works end to end.

---

## 13. Flow J: the Reflex layer (local System-1 decisions)

**Heads:** `kind`, `area`, `urgent`, `needs_llm`, `risky`, `auto_file_ok`, `nudge_now`.

```
features x = [EmbeddingGemma(text) truncated to 256d] ⊕ [hour, weekday, source one-hot, length]
head: multinomial logistic regression (L2), trained nightly
calibration: temperature scaling on held-out 20%
thresholds: τ_auto = smallest p where precision(validation) ≥ 0.95
            τ_ask  = p where precision ≥ 0.70 ; below → leave raw / send to LLM
labels come from: your edits, approvals/rejections, undo (negative), explicit corrections
cold start: seed set of ~300 synthetic+your first-week labels; τ_auto starts at 0.97
```
Every inference is logged as `(x_hash, head, p, decision)`. When you correct something, a labelled example gets added.

---

## 14. Flow K: Guardian (self-healing)

```
loop every 5 min (WorkManager/coroutine) + on app start + after night:
  1. heartbeats: for c in components: if now − last_ok > sla[c] → suspect(c)
  2. invariants: run cheap SQL checks (reminders armed, queue not stuck, pack fresh, backup age)
  3. probes (scheduled): sandbox vault journeys (capture→remind, brain round-trip,
     approval+undo, sync canary, retrieval quality, restore drill weekly)
  4. diagnose: dependency graph → root cause ; fingerprint = hash(component, errClass, topFrame)
  5. heal: playbook[fingerprint or component].ladder starting at incident.step
        retry → restart → rebuild derived → failover → degrade → restore → escalate
  6. record incident ; if healed → close ; else → Card("X broken, tried A,B,C. [Fix]")
Mutual watchdog: phone and Desk exchange heartbeat via sync; silence > 24h → card on the other.
Dead-man: Morning Pack missing at 06:15 → phone builds lite pack locally.
Safe mode: 2 failed starts → open with core only (capture, reminders, view) + Repair.
```

---

## 15. Flow L: self-updating brain

```
candidates from: F(judge) · G(Reflex retrain) · user-edited prompts · new model file
       │
       ▼
H eval gates:
   golden (≈150 fixed) : no regression allowed
   regression (every past correction) : 100% must pass
   safety (injection, destructive, money, exfil) : 100% must pass
   perf : latency/battery ≤ +10%
       │ pass
       ▼
shadow (1 day): run beside active, compare, no effect
canary (2 days): 20% of eligible requests
promote → active ; old kept 30 days
monitor 7 days: rejection rate, undo rate, validator errors vs baseline
   if worse by > 25% relative → auto-rollback + incident
```
What can change: prompts, few-shot examples, Reflex weights, thresholds and model files. Code, tools, gates and policies can't.
- The **Judge** sees only **structural traces** (tool names, arg shapes, outcomes, approve/reject/undo) — never content.
- Every prompt or few-shot candidate requires an **owner approval card** before entering `shadow`.
- Few-shot examples come **only** from `USER`-provenance requests (and carry `caps`).

---

## 16. Flow M: voice

```
Trigger: power-button assistant / QS / widget hold / (optional) wake word only while charging
Silero VAD → STT: Moonshine (English, streaming) or whisper.cpp small (Hindi/Hinglish, auto by language-ID)
→ text → Flow A (capture) or Flow B (request) by Reflex.route
→ response text → TTS (Piper fast / Kokoro quality) → AudioTrack
Audio retained only if user saves a voice note (encrypted blob, linked to item).
```

---

## 17. Desk work sensor

```
every 30 s: active window (Win: GetForegroundWindow / mac: NSWorkspace + AX title)
            idle state (no input > 2 min = idle)
            git: watch configured repo roots → branch, last commit
aggregate 5-min buckets → Signal(work.activity{app, titleHash|title, repo, minutes})
classify bucket → project (Reflex head 'project' + repo mapping) → work timeline
drift detection: plan says Project P, actual = distraction category for ≥ 10 min → nudge (budgeted)
```
**Owner decision (2026-12-26): work-plan sync is learned, not rule-based.** A deterministic `AlignmentModel` (no LLM) matches each 5-min bucket (app, repo, title words or private-title hash, hour) to a task/project from the owner's own behaviour: buckets during blocks later marked done are evidence, "This was for X" / "Not work" answers on the Work screen are strong labels (Irreversible `signal.recorded` kind `work.label`, actor + caps USER, synced; a newer answer or `clear` supersedes), IDF token overlap with task/project titles is the cold-start fallback; learned weights are derived and rebuildable (in memory). Drift nudges use it (unrelated / not-work app during a task block ≥ threshold) instead of fixed site lists; the §10 budget, quiet hours, cooldown and mutes are unchanged. `DayAlignmentSource.forDay(day)` is the read-only contract for the overnight review. Plan: `docs/plans/work-plan-sync.md`.
**Owner decision (2026-12-26): skills and work read the laptop as it really is.** With no repo roots configured, the project comes from IDE / editor / terminal titles (`WorkContext.projectOf`, read-time only); app names map to skills (`SkillCatalog.APP_HINTS`, also for private-list apps whose titles stay hashed); practised minutes of ADDED skills from that evidence feed Life / Goals / Patterns (`LifeDay.skillMin`), suggestions only after Add; the Work screen asks one on-screen question about the biggest unmatched session (answer = the existing `work.label`, no notification, no budget). Plan: `docs/plans/skills-work-real.md`.

---

## 18. UI architecture (MVI, one direction)

```
UI event ─▶ Intent ─▶ Reducer/UseCase ─▶ Command ─▶ EventStore ─▶ Projector ─▶ DB
   ▲                                                                       │
   └──────────────── StateFlow<ScreenState> ◀── SQLDelight queries as Flow ◀┘
```
- **Screens:** Now · Plan · Inbox · Vault (plus Settings/Guardian). Desk mirrors them with a hotkey command bar.
- Widgets read from a small `widget_state` projection, which is refreshed by `updateAll` after any relevant event.
- The UI never calls the brain directly. It sends intents, and the brain's results come back as events and cards.
- **Owner decision (2026-12-26): name.** Both apps are called **Saathi** (CORE "Saathi", LINK "Saathi Link", Desk window/tray/splash/exe `Saathi.exe`), from one `AppBrand.NAME`. Application ids, Kotlin packages, DB names, profile folders, signing and sync strings (`_vaultflow._tcp`) are unchanged so upgrades and pairing keep working.
- **Owner decision (2026-12-26): logo and theme.** One original two-ring "together" mark, solid lime on near-black (Android adaptive icon + monochrome layer, Desk PNG/ICO, splash). One theme: electric lime `#C8F031` on near-black `#0B0B0C` (light: dark lime `#536E00` on `#F4F5F0`), text on lime is black, 20–24 dp cards, bold numbers; status colours muted and only when needed. `VfContrastTest` keeps WCAG AA.
- **Owner decision (2026-12-26): no "AI" wording** in any UI string (EN/TE/HI); log tags and identifiers may keep it.
- **Owner decision (2026-12-26): Money removed from the UI** of both apps (screen, Dashboard tile, export option, phone Life segment, Desk selftest phase). Ledger events, projector and the OTP-drop safety code stay so old events replay; nothing money-related is user-visible.
- **Owner decision (2026-12-26): no sample data in production paths**, except the opt-in, one-tap-removable Settings → Data **starter pack** (ids `starter-*`, caps `STARTER`, never USER provenance; Patterns pause while it is live) and **Remove test data** (provenance first, then exact harness strings; tombstones in one undoable saga). Synthetic fixtures otherwise live only in tests and selftests. Screens fit 320–480 dp phones (font scale 1.3) and 1024–2560 px Desk windows; the Desk sidebar collapses to an icon rail under ~1100 px.
- **Owner decision (2026-12-26): visual revamp of Goals & habits, Life hub, Vault and More:** Life hub is a bento of real read models (goals, habits week grid, health rings, sleep, skills, work); every goal shows real progress from a pure, deterministic `GoalProgressEngine` (sleep / focus / practice / workout / steps / water / tasks / linked habits, 7-day value + week-over-week delta, display-only, no LLM); dense goal rows with projects folded, habits tap-to-check, search-first Vault with filter chips, tile-grid hubs. Plan: `docs/plans/visual-revamp-rest.md`.
- **Owner decision (2026-12-26): laptop bug fixes.** A failed vault open is logged (`VF_APP vault_open_failed code=<class>`), retried once after 1.5 s, then shown full-screen ("Couldn't open your data · Retry"); the app never renders an empty vault or the setup flow before the vault is open. "Not today" lists only still-plannable items (a delete / done since the last proposal re-plans with trigger `items_changed`). The test-data detector covers every harness literal (scripts, selftests, older harness strings). Plan: `docs/plans/laptop-bugfixes.md`.

---

## 19. Security implementation checklist

- **CORE manifest:** no `INTERNET`, declares `USE_EXACT_ALARM`, `allowBackup=false`, `FLAG_SECURE` on sensitive screens, no exported components except the system-required ones, each guarded by permission.
- **Exact alarms:** code checks `canScheduleExactAlarms()` before every exact alarm, and falls back to `setAndAllowWhileIdle` plus a Guardian warning if it returns false.
- **LINK ↔ CORE:** a custom permission with `protectionLevel="signature"`. CORE checks the caller's UID and signing certificate on every call.
- **Models:** CORE loads only files whose SHA-256 matches the pinned `models.json` (§3.1).
- **Build:** Gradle dependency verification (`verification-metadata.xml`), pinned versions, no Firebase/analytics/crash SDKs, an SBOM generated per build, and checks that the build is reproducible.
- **Desk:** binds to the LAN interface only. An OS firewall denies outbound traffic for Desk except to its paired peer subnet. llama.cpp is bound to `127.0.0.1`.
- **Owner decision (2026-12-26): sync also over the owner's Tailscale tailnet; Desk binds LAN + Tailscale interfaces only; LINK tries LAN then the tailnet hint; CORE unchanged, no INTERNET.** Tailscale addresses = 100.64.0.0/10 or fd7a:115c:a1e0::/48 (or a private address on the adapter named "Tailscale"); never `0.0.0.0` or a public interface. LINK dials only LAN / Tailscale IP literals. Firewall: `scripts/sync-firewall.ps1` allows the sync port on the Private LAN profile and on the Tailscale adapter only.
- **Owner decision (2026-12-26): FLAG_SECURE skipped in debug builds only for device UI verification; release unchanged.** (`SecureWindow`: the installed package's `FLAG_DEBUGGABLE`; MainActivity, PairActivity, RescheduleActivity.)
- **Logs:** a structured local ring buffer with no content in logs (IDs and codes only), encrypted at rest.
- **Database encryption:** SQLCipher from Slice 2 behind `DbFactory` with a fixed dev passphrase; H1 adds key wrapping (Keystore/StrongBox, DPAPI/Keychain), biometric/device-credential lock, 15-min auto-lock, and `FLAG_SECURE`. Owner decision (2026-12-25): app lock and sensitive re-auth are opt-in and OFF by default; encryption at rest unchanged.
- **Provenance & isolation:** `items`, `episodes`, `facts`, few-shot examples, and Morning Pack entries carry `caps`; planner context builder accepts only `USER` provenance. Device-local `local_*` tables are never synced.
- **Backups:** `age` to recipient keys. A restore drill decrypts in the sandbox and compares row counts and hash-chain heads.

---

## 20. Testing strategy

| Layer | Test |
|---|---|
| Projector | Property tests (≥1000 cases): replay(log) == live state; **shuffled-order replay** yields identical read models; `inverse(inverse(e)) == e` for `Undoable` only |
| HLC / sync | Fixed-width lexical sort == `Hlc.compareTo` (1000+ random cases); clock-skew quarantine (>24h); Noise official test vectors (`Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s`); simulated two nodes with random partitions, reorderings and duplicates converge |
| Scheduler | Golden days (fixed inputs → expected plan), invariants (no overlaps, deadlines met) |
| Gates / capability | Safety suite: 100+ injection cases incl. provenance-laundering (malicious note → item → planner context; malicious notification → fact → planner context) must give Ask or Deny |
| Brain | Eval runner on golden, regression and safety suites (also nightly gate H) |
| Reminders | Device tests: reboot, Doze (`adb shell dumpsys deviceidle force-idle`), time and timezone change |
| Guardian | Chaos tests: kill the model, corrupt the sandbox DB, drop the network, verify healing |
| Model installer | Wrong hash, truncated file, wrong version → refused; correct file → loaded |

---

## 21. Default configuration

```yaml
timezone: Asia/Kolkata
day: {start: "06:30", end: "22:30", shutdown: "22:30", deep_work_max_min: 240}
nudges: {max_per_day: 3, quiet_hours: ["22:30","06:30"]}
reflex: {tau_auto_floor: 0.95, retrain: nightly, embed_dims: 256}
brain: {phone_model: gemma-4-E2B, phone_model_quality: gemma-4-E4B,
        router: functiongemma-270m, desk_model: qwen3-8b-q4, temperature: 0.2, max_plan_steps: 12}
vectors: {phase: 1, backend: blob_bruteforce}
approvals: {expire_h: 48, undo_days: 30}
memory: {hot_ttl_days: 14, warm_ttl_days: 60, decay_halflife_days: 30, sensitive_requires_consent: true}
night: {window: ["23:30","05:00"], fallback_phone_at: "01:00", pack_deadline: "06:15"}
backup: {keep: {daily: 7, weekly: 4, monthly: 6}, restore_drill: weekly}
guardian: {loop_min: 5, safe_mode_after_failed_starts: 2}
```

---

That's the whole system: the **event log** as the single source of truth, a **brain** that can only propose changes through capability-checked gates, **deterministic engines** for anything that has to be right, a **Night Mind** that prepares tomorrow, **Guardian** keeping all of it healthy, and an app split that keeps your data off the network by OS enforcement.