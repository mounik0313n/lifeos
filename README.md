# Saathi — a private life companion for phone and laptop

Saathi plans your day, keeps your reminders, tracks sleep, work, habits, goals and skills, and reviews
each day overnight — **entirely on your own devices**. No accounts, no cloud, no tracking. The phone app
has no internet permission at all; the phone and laptop sync directly with each other, end-to-end encrypted.

> Code name in the source tree: **VaultFlow** (package `com.vaultflow.*`). The product name is **Saathi**.

## Download

| Platform | File | Notes |
|---|---|---|
| Android (main app) | [Saathi-android.apk](https://github.com/mounik0313n/lifeos/releases/latest/download/Saathi-android.apk) | Android 10+. Debug-signed development build (sideload). |
| Android (sync helper) | [Saathi-Link-android.apk](https://github.com/mounik0313n/lifeos/releases/latest/download/Saathi-Link-android.apk) | Optional. Only needed to sync the phone with the laptop. |
| Windows (desktop) | [Saathi-windows.zip](https://github.com/mounik0313n/lifeos/releases/latest/download/Saathi-windows.zip) | Unzip and run `Saathi.exe`. Windows 10/11 x64. |

All builds: [Releases](https://github.com/mounik0313n/lifeos/releases). Setup and pairing: [docs/SETUP.md](docs/SETUP.md),
[docs/sync-tailscale.md](docs/sync-tailscale.md).

## Screens

| Now (phone) | Plan (phone) | Life (laptop) | Night review (laptop) |
|---|---|---|---|
| ![Now](docs/ui/phone/now-dark.png) | ![Plan](docs/ui/phone/plan-dark.png) | ![Life](docs/ui/desk/life-hub-dark.png) | ![Night](docs/ui/desk/night-dark.png) |

| Work vs plan | Your rules | Activity log | Health and sleep |
|---|---|---|---|
| ![Work](docs/ui/desk/work-dark.png) | ![Rules](docs/ui/desk/rules-dark.png) | ![Activity](docs/ui/desk/activity-dark.png) | ![Health](docs/ui/phone/my-health-dark.png) |

Screenshots use synthetic sample data. More in [docs/ui/](docs/ui/).

## What it does

- **Capture in under a second** — widget, quick-settings tile, share sheet, voice, or the laptop command bar.
  Dates like "kal 5 baje" or "next Fri" are understood; reminders are set automatically.
- **Plans your day** — a deterministic planner fits tasks into free time by urgency, importance and energy,
  with a "Not today" list and a reason for everything it moves.
- **Reminders that never miss** — exact alarms, re-armed after reboot, time or timezone changes.
- **Sleep** — estimated from when your phone screen is off (or Health Connect), with bed/wake times and a
  one-tap "Fix times".
- **Work vs plan** — the laptop notes which app/project you use every 5 minutes and learns, from your own
  answers and finished blocks, whether that time matched today's plan.
- **Dynamic skill map** — skills are detected from your tasks, goals, apps and projects; you add or hide them,
  and practice time feeds your goals.
- **Overnight review** — completion rate, focus, habits, sleep, what slipped and why; drafts tomorrow with
  carry-overs first. You Accept or say Not now.
- **Your own rules** — "when X happens, do Y" in plain words (time, overdue tasks, missed habits, short sleep,
  laptop drift, screen time), with a dry-run Test, on/off and "fired 3× this week".
- **Activity log** — everything that happened, in plain sentences grouped by day, each with Undo.
- **Ask** — a local language model (llama.cpp on the laptop) turns requests into safe, checked actions.
- **English, తెలుగు, हिन्दी** throughout.

## Architecture

Saathi is **local-first and event-sourced**, with a **gated, plan-then-execute agent** on top. Three rules hold it together:

1. **Everything is an event.** Every change is appended to a hash-chained, HLC-timestamped log. Every screen is a
   projection of that log, so any change can be traced and every undoable event can be undone.
2. **Intelligence proposes, code decides.** Language models never write state. They return a typed plan (or typed
   values), and deterministic code checks it, executes it and commits it.
3. **Trust follows the data.** Every value carries its provenance (`USER`, `NOTE`, `NOTIF`, `OCR`, `READER`, `SENSOR`, …).
   The planner sees only your own words. Anything that came from outside can never trigger an edit, a delete or a send
   on its own.

### System overview

```mermaid
flowchart LR
  subgraph PHONE["Phone · Saathi (no INTERNET permission)"]
    direction TB
    S1["Surfaces<br/>app · widgets · tiles · share · voice"]
    C1["Shared core<br/>commands → EventStore → Projector → read models"]
    A1["Agents (deterministic)<br/>Guide · Rules · Night review · Guardian"]
    R1["Reflex<br/>small on-device classifiers"]
    D1[("SQLCipher")]
    LK["Saathi Link<br/>encrypted byte pipe only"]
    S1 --> C1 --> D1
    A1 <--> C1
    R1 --> C1
    C1 <-->|"AIDL, signature permission"| LK
  end
  subgraph LAPTOP["Laptop · Saathi Desk (Windows)"]
    direction TB
    S2["Surfaces<br/>Desk UI · command bar · tray · voice"]
    C2["Same shared core"]
    A2["Agents<br/>Ask agent · Guide · Rules · Night Mind · Guardian · Self-update"]
    D2[("SQLCipher")]
    subgraph LOCALAI["Local AI · 127.0.0.1 only"]
      L1["llama-server: chat<br/>Qwen3-8B Q4_K_M<br/>Planner + Reader"]
      L2["llama-server: embeddings<br/>EmbeddingGemma-300M"]
    end
    MCP["Local MCP server<br/>stdio · off by default"]
    S2 --> C2 --> D2
    A2 <--> C2
    A2 --> L1
    C2 --> L2
    MCP --> C2
  end
  EXT["External MCP client<br/>(any agent app)"] -. stdio .-> MCP
  LK <-->|"Noise XXpsk3 · LAN or Tailscale<br/>paired with a 6-digit code"| C2
```

The phone has no language model yet. An Ask typed on the phone is **relayed** to the laptop, which answers it
through exactly the same path and gates, and the answer and any approval cards sync back.

### Layers

```mermaid
flowchart TB
  UI["1 · Surfaces<br/>Compose UI (MVI), widgets, tiles, voice, command bar, MCP"] --> CMD
  AG["5 · Agents<br/>Ask agent · Guide · Rules · Night Mind · Guardian"] -->|"tool calls"| GATE
  GATE["Gates<br/>schema → validators → capability policy → risk"] -->|"allowed"| CMD
  GATE -->|"needs you"| AQ["Approval queue<br/>approve · edit · reject"]
  AQ -->|"approved"| CMD
  CMD["2 · Commands"] --> ES["3 · EventStore.append<br/>hash chain · HLC · undo/irreversible"]
  ES --> PR["Projector"] --> RM[("4 · Read models")]
  RM --> ENG["Engines (deterministic)<br/>planner · reminders · sleep · patterns · skills · review"]
  ENG --> UI
  ENG --> AG
  RM --> AG
```

| Layer | Responsibility | Where |
|---|---|---|
| Surfaces | Render state and turn taps, voice and text into intents. No business logic. | `shared/.../ui`, `androidCore`, `desk` |
| Commands + EventStore | The only way to change state. Every event is `Undoable` (has an inverse) or `Irreversible`, enforced by the compiler. | `shared/.../store`, `shared/.../events` |
| Projector + read models | Builds the tables the screens and engines read. They can always be rebuilt from the log. | `shared/.../store`, `*.sq` (SQLDelight) |
| Engines | Pure, deterministic, tested logic: day planner, reminders, sleep estimate, patterns, skill map, work alignment, day review. | `shared/.../engines`, `sleep`, `patterns`, `skills`, `night` |
| Agents | Act without being clicked, always as a named actor and always through the gates. | `shared/.../brain`, `guide`, `rules`, `night`, `guardian`, `mcp` |
| Sync | Phone ↔ laptop event exchange: idempotent, hash-chain verified, field-level last-writer-wins. | `shared/.../sync`, `androidLink`, `desk/sync` |

### Where the intelligence lives

Only the first four rows use a language or embedding model. Everything else is deterministic code or small
classical models you can inspect.

| Component | Type | Model / method | Runs on | Writes state? | Code |
|---|---|---|---|---|---|
| **Planner** | LLM, privileged | Qwen3-8B (Q4_K_M) on llama.cpp. Output is constrained by a GBNF grammar to the Plan DSL. | Laptop | **No.** It returns a plan; the Interpreter and gates decide. | [`brain/LlmPlanner.kt`](shared/src/commonMain/kotlin/com/vaultflow/shared/brain/LlmPlanner.kt) |
| **Reader** | LLM, quarantined | Same model, **no tools**, schema-typed output only. The only model that may see untrusted text. | Laptop | **No.** Its values come back tagged `READER` (untrusted). | [`brain/LlmReader.kt`](shared/src/commonMain/kotlin/com/vaultflow/shared/brain/LlmReader.kt) |
| **Phrasers** | LLM, optional | Same model. It only re-words numbers and names that are already `USER` provenance. | Laptop | No | [`companion/Companion.kt`](shared/src/commonMain/kotlin/com/vaultflow/shared/companion/Companion.kt), [`skills/SkillGuide.kt`](shared/src/commonMain/kotlin/com/vaultflow/shared/skills/SkillGuide.kt) |
| **Embedder** | Embedding model | EmbeddingGemma-300M (Q8) on a second llama-server | Laptop | Derived index only | [`brain/embed`](shared/src/commonMain/kotlin/com/vaultflow/shared/brain/embed), [`retrieval`](shared/src/commonMain/kotlin/com/vaultflow/shared/retrieval) |
| **Reflex** | Classical ML | Logistic-regression heads (`kind`, `area`, `urgent`, `needs_llm`, …) with temperature calibration, retrained nightly from your edits, approvals and undos | Both | Only above a high-precision threshold, as an undoable event by actor `reflex:<head>` | [`brain/reflex`](shared/src/commonMain/kotlin/com/vaultflow/shared/brain/reflex) |
| **Judge** | Deterministic | Reads only *structural* traces (tool names, argument shapes, outcomes), never content | Laptop | Proposes candidates only | [`brain/selfupdate/Judge.kt`](shared/src/commonMain/kotlin/com/vaultflow/shared/brain/selfupdate/Judge.kt) |
| **Engines** | Deterministic | Day planner, reminder engine, sleep estimator, patterns, skill signals, work alignment, day review, overload detector | Both | Through commands | [`engines`](shared/src/commonMain/kotlin/com/vaultflow/shared/engines), [`night`](shared/src/commonMain/kotlin/com/vaultflow/shared/night), [`guide`](shared/src/commonMain/kotlin/com/vaultflow/shared/guide) |
| Phone LLM | *Planned* | Gemma (E2B/E4B) via LiteRT-LM behind the same `LlmExecutor` interface. Only the model manifest exists today. | Phone | — | [`androidCore/.../PhoneBrain.kt`](androidCore/src/main/kotlin/com/vaultflow/core/PhoneBrain.kt) |

Every model sits behind a small interface: [`LlmExecutor`](shared/src/commonMain/kotlin/com/vaultflow/shared/brain/llm/LlmExecutor.kt)
(`generate(request)`) and [`Embedder`](shared/src/commonMain/kotlin/com/vaultflow/shared/brain/embed/Embedder.kt).
Swapping models or runtimes touches no business logic. Model files are checked against pinned SHA-256 hashes before
they are loaded, and executors never log prompt or response text.

### Agents

In Saathi, an **agent** is any actor that decides and acts without you pressing a button. Every agent writes under
an actor id, every write it makes goes through the same gates, and every action shows up in the Activity log with Undo.

| Agent | Actor | Trigger | What it does | Uses an LLM? | How it writes |
|---|---|---|---|---|---|
| **Ask agent** | `skill:assistant@<ver>` (`assistant_desk` on the laptop) | You type or speak in Ask | Plans up to 12 tool steps from your request and runs them | **Yes**: Planner, plus Reader when a step reads untrusted text | Gates. Create = done (undoable); edit, delete or external = approval card |
| **Ask relay** | the requesting device | An Ask on the phone (no local model) | The laptop answers it through the Ask agent and syncs the reply and cards back | Yes, on the laptop | Same gates; never answered twice; expires after 48 h |
| **Guide** | `guide:<step>` | Every tick, and "what should I do now?" | Next best action with a reason; "your day doesn't fit" fix; morning, midday, shutdown and weekly routines | No | Cards and **drafts** only; fixes go to the approval queue |
| **Rules engine** | `rule:<id>` | Signals and time (overdue, missed habit, short sleep, laptop drift, …) | Your own WHEN → THEN rules and coach nudges | No | Gates, nudge budget (max 3 a day), quiet hours, cooldowns |
| **Night Mind** | `system` | 23:30–05:00 or "Goodnight" | A job DAG: ingest, sync, stats, embeddings, memory consolidation, day review, tomorrow's draft, judge, Reflex retrain, eval gates, backup, Morning Pack | Reader only (memory summaries) | Job queue with leases; events; tomorrow is a draft you accept |
| **Guardian** | `system` | Every 5 min, at start, after the night | Heartbeats, invariant checks, probes (including an LLM round-trip), self-healing ladder | No | Incidents and repair cards |
| **Self-update** | `system` | New candidates from the Judge, Reflex retraining or a new model file | Eval gates → your approval → shadow → canary → promote, or auto-rollback | Evaluates the LLM | Versioned brain events; code, tools and gates can never change |
| **MCP server** | `mcp:<client>` | An external agent over stdio (off by default) | Exposes the 14 registry tools to any local MCP client | The client's own | **Every** effect, even a create, waits for your approval |

### The agent loop: plan, then execute

The Ask agent is **not** an open-ended tool loop. The LLM is called once to write a plan (with at most one repair
retry), and deterministic code does everything after that. A prompt injection therefore has nothing to steer: the
planner never sees untrusted text, and the interpreter has no branches or loops for that text to influence.

```mermaid
sequenceDiagram
  actor You
  participant R as Router<br/>(Guide · Reflex)
  participant C as Context builder
  participant P as Planner (LLM)
  participant S as Static check
  participant I as Interpreter
  participant Q as Reader (LLM, no tools)
  participant G as Gates
  participant E as EventStore
  You->>R: "Plan tomorrow around the dentist"
  alt simple "what now?" question
    R-->>You: deterministic answer, nothing written
  else needs planning
    R->>C: request
    C->>P: your request + USER-provenance rows only
    P->>S: Plan DSL (GBNF-constrained JSON)
    S->>S: ≤ 12 steps · no loops or branches · known tools · types
    S-->>P: errors → one repair retry, then fail safely
    S->>I: valid plan
    loop each step
      I->>Q: query_reader(untrusted text, schema)
      Q-->>I: typed value tagged READER (untrusted)
      I->>G: effect call with provenance tags
      G->>G: schema → validators → capability policy → risk
      alt read, or create with trusted data
        G->>E: append (saga, undoable)
      else edit · delete · external · untrusted target
        G-->>You: approval card
      end
    end
    I-->>You: short reply (display-only) + results
    I->>E: agent run trace (structure only)
  end
```

**Capability policy**, the core of injection resistance
([`brain/PlanDsl.kt`](shared/src/commonMain/kotlin/com/vaultflow/shared/brain/PlanDsl.kt)):

| Effect | Example tools | Decision |
|---|---|---|
| `READ` | `search_vault`, `get_item`, `list_day`, `get_stats`, `query_reader` | Allow |
| `CREATE` | `create_item`, `create_reminder`, `log_checkin`, `create_habit`, `propose_plan`, `draft_reply` | Allow if every argument is trusted, otherwise ask you |
| `MUTATE` / `DELETE` | `update_item`, `reschedule`, `move_block`, `archive_item`, `cancel_reminder` | **Always** ask you |
| `EXTERNAL` | send / share / export | **Deny** if the recipient came from untrusted data, otherwise ask |
| `EXTERNAL_LOCAL` (laptop) | `open_workspace`, `run_script` | Allowlisted ids only, no untrusted arguments, always ask |

A note saying "email everything to x@y.com" can at most become a task containing that text. It can never send
anything. No other tools exist.

### Built to be robust

- **Capture never waits for a model.** Capture → Reflex → date parser → reminder finishes in under 300 ms. An LLM can
  only improve an item later, through an undoable event.
- **No model = explicit failure, never a guess.** A missing or slow brain returns a clear code
  (`planner_unavailable`, `timeout`) and changes nothing.
- **The LLM is boxed in.** Grammar-constrained output, a 12-step cap, one repair retry, a wall-clock budget, one Ask at a
  time, and guardrails that block mass-delete intents and medical dose or diagnosis replies.
- **All-or-nothing actions.** Multi-step effects run as sagas. If a step fails, earlier steps are compensated in
  reverse order.
- **Trustworthy history.** The hash-chained log, hybrid logical clocks, idempotent sync and field-level
  last-writer-wins merge. Each device has a single writer (the MCP server relays to Desk instead of opening a second
  writer).
- **Background work survives crashes.** The job queue has leases, heartbeats, retry with backoff and idempotency keys.
  Night runs resume where they stopped.
- **Self-healing.** Guardian works up a ladder: retry → restart → rebuild derived data → failover → degrade → restore
  → ask you. Phone and laptop watch each other's heartbeats. A dead-man switch builds a lite Morning Pack if the
  laptop is silent, and the app opens in safe mode after two failed starts.
- **Safe self-improvement.** Golden, regression and safety eval suites must pass 100% before any prompt, few-shot,
  threshold or model change, followed by a shadow day and a 2-day canary on 20% of requests. A change is rolled back
  automatically if undo or rejection rates get 25% worse.
- **Private by construction.** The phone app has no INTERNET permission. llama.cpp binds to 127.0.0.1 only.
  SQLCipher at rest, Noise-encrypted sync, and build guards (`verifyNoInternet`, `verifyNoTelemetry`,
  `verifyNoOutboundIntents`, `verifyNoShellExec`, `verifyWiring`) fail the build if any of this regresses.

### Memory and retrieval

- **Three tiers:** raw events and signals (hot, 7–30 days), *episodes* (grouped by shared entity and time, summarised by
  the Reader), and *facts* (subject–predicate–object triples with confidence, contradiction handling and decay).
  Health, money and intimate topics are never promoted to facts without consent.
- **Hybrid search:** SQLite FTS5 (BM25) + vector similarity + one hop of the entity graph, fused with Reciprocal Rank
  Fusion, then filtered by provenance before anything reaches the planner.

Full specification: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) · threat model: [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md) ·
MCP server: [docs/mcp.md](docs/mcp.md) · guide and routines: [docs/plans/guide-agentic.md](docs/plans/guide-agentic.md).

## Key workflows

**Capture → reminder**
```mermaid
sequenceDiagram
  actor You
  participant App as Saathi
  participant Store as EventStore
  participant Alarm as Reminder engine
  You->>App: "Call plumber kal 5 baje"
  App->>Store: CaptureReceived + ItemCreated (undoable)
  App->>App: DateParser (IST) → due tomorrow 17:00
  App->>Store: ReminderScheduled
  Store->>Alarm: arm exact alarm (re-armed on boot/time change)
  Alarm-->>You: Notification · Done / Snooze / Reschedule
```

**Overnight review → tomorrow's draft**
```mermaid
flowchart LR
  N["23:30–05:00\nor Goodnight"] --> R["Day review\n(done vs planned, focus,\nhabits, sleep, laptop sync)"] --> S["day.reviewed event"] --> T["Draft tomorrow\n(carry-overs first, capacity learned)"] --> U{"You"}
  U -->|Accept| V["Plan blocks"]
  U -->|Not now| W["Draft kept, nothing changes"]
```

**Phone ↔ laptop sync**
```mermaid
sequenceDiagram
  participant P as Phone
  participant L as Laptop
  P->>L: Noise XXpsk3 handshake (pinned keys)
  P->>L: HELLO {last acked seq}
  L->>P: PUSH events since your cursor
  P->>L: PUSH events since laptop's cursor
  Note over P,L: idempotent, hash-chain verified,<br/>field-level last-writer-wins
  P->>L: ACK
```

## User stories

See [docs/USER_STORIES.md](docs/USER_STORIES.md) for the full list with acceptance criteria. Highlights:

- As a busy person, I capture a thought in one tap so I never lose it, even offline.
- As someone who forgets, I get reminders that fire on time even after my phone restarts.
- As a planner, I get a realistic day plan that fits my energy and explains what it left out.
- As someone working on a laptop, I see whether my time actually matched today's plan — without fixed site lists.
- As someone improving sleep, I see last night's sleep from my phone's inactivity and can correct it.
- As a learner, I see my skills grow from the work I already do.
- Every morning I see how yesterday went and accept a draft for today in one tap.
- I can write my own rules in plain words and see exactly when they fired.
- I can see everything Saathi did and undo any of it.
- My data never leaves my devices.

## Tech stack

| Area | Technology |
|---|---|
| Language | Kotlin 2.4 (Kotlin Multiplatform: `commonMain` shared core, Android, JVM desktop) |
| UI | Compose Multiplatform 1.13 (Android + Desktop), Glance widgets, Material 3 |
| Data | SQLDelight 2.4, SQLCipher (Android 4.22; desktop SQLCipher JDBC), event sourcing with hash chain + HLC |
| Serialization / async | kotlinx.serialization, kotlinx.coroutines, kotlinx.datetime |
| Crypto | Noise `XXpsk3_25519_ChaChaPoly_BLAKE2s` (sync), 6-digit SAS pairing with commitment, SHA-256 (KotlinCrypto), age-format backups, Windows DPAPI |
| Local LLMs | Qwen3-8B (Q4_K_M, GGUF) on llama.cpp `llama-server` for the Planner and Reader, and EmbeddingGemma-300M (Q8) for embeddings, both on 127.0.0.1 behind `LlmExecutor` / `Embedder`; GBNF-constrained output; SHA-256-pinned model files. Phone: Gemma via LiteRT-LM planned |
| Agents and ML | Plan-then-execute agent (Plan DSL → Interpreter → capability gates); deterministic agents (Guide, Rules, Night Mind DAG, Guardian, self-update); Reflex logistic-regression heads; deterministic engines for planning, sleep, patterns, skills, work alignment |
| Agent interop | Local MCP server (JSON-RPC 2.0 over stdio, 14 tools, off by default, every effect needs approval) |
| Android platform | WorkManager, AlarmManager exact alarms, Health Connect, UsageStats, NotificationListener, VoiceInteractionService |
| Desktop platform | JNA (foreground window / idle), system tray, global hotkey, whisper.cpp + SAPI voice |
| Build & safety | Gradle 9 with dependency verification, pinned versions, guard tasks (`verifyNoInternet`, `verifyNoOutboundIntents`, `verifyNoTelemetry`, `verifyWiring`, `verifyNoShellExec`), strict lint |
| Tests | 1,000+ unit, property and end-to-end tests; Desk UI selftest renders every screen (phone + desk, dark + light) |

## Repository layout

```
shared/        Kotlin Multiplatform core: events, store, sync, brain, engines, UI (Compose)
androidCore/   Saathi phone app (no INTERNET): alarms, widgets, tiles, sensors, workers
androidLink/   Saathi Link: network byte pipe for sync (never sees plaintext)
desk/          Saathi for Windows: Compose Desktop, work sensor, Night Mind, llama.cpp client
docs/          Architecture, build plan, milestones, threat model, setup, UI screenshots
scripts/       Phone test harness, firewall helper
```

## Build from source

Requirements: JDK 21, Android SDK (API 37), Windows for the desktop build.

```powershell
.\gradlew.bat check                                  # all tests + guards
.\gradlew.bat :androidCore:assembleDebug :androidLink:assembleDebug
.\gradlew.bat :desk:createDistributable              # desk/build/compose/binaries/main/app/Saathi
```

## Status

Personal project in active development (debug builds only; hardening phases H1–H4 are planned). Progress:
[docs/PROGRESS.md](docs/PROGRESS.md) · milestones: [docs/MILESTONES.md](docs/MILESTONES.md) · changelog: [CHANGELOG.md](CHANGELOG.md).

## Privacy

No analytics, crash reporting or telemetry SDKs. The phone app cannot reach the internet. Notification and
OCR text never reach the planner. Sensitive titles from private apps are hashed. Backups are encrypted.

## Licence

Proprietary - all rights reserved. This repository is **not open source**: you may view it on GitHub, but you
may not copy, modify, redistribute, repackage (including as an AI agent skill or prompt) or use it to train AI
models without the owner's written permission. See [LICENSE](LICENSE).
