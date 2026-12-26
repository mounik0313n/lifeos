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

```mermaid
flowchart LR
  subgraph PHONE["Phone"]
    direction TB
    UI1["Saathi app (no INTERNET)\nUI · widgets · tiles · share · voice"]
    CORE1["Shared core\nEventStore → Projector → read models\nPlanner · Rules · Sleep · Night review"]
    DB1[("SQLCipher DB")]
    LINK["Saathi Link\nencrypted byte pipe only"]
    UI1 --> CORE1 --> DB1
    CORE1 <-->|AIDL, signature permission| LINK
  end
  subgraph LAPTOP["Laptop (Windows)"]
    direction TB
    UI2["Saathi Desk\nUI · command bar · tray"]
    CORE2["Same shared core\n+ Work sensor · Night Mind · Guardian"]
    DB2[("SQLCipher DB")]
    LLM["llama.cpp\n127.0.0.1 only"]
    UI2 --> CORE2 --> DB2
    CORE2 --> LLM
  end
  LINK <-->|"Noise XXpsk3, LAN or Tailscale\n(paired with a 6-digit code)"| CORE2
```

**Core principle:** every change is an **event** appended to a hash-chained log; every screen is a
**projection** of that log. The assistant never writes state directly — it proposes a plan that passes
through capability gates, and anything that edits or deletes needs your approval. Every event is either
undoable or explicitly irreversible (enforced by the compiler).

```mermaid
flowchart LR
  A["UI intent"] --> B["Command"] --> C["EventStore.append\n(hash chain, HLC time)"] --> D["Projector"] --> E[("Read models")] --> F["Engines\nplanner · rules · sleep · review"] --> G["Screen state"]
  F -->|new commands| B
```

Full specification: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) · threat model: [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md).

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

**Ask → safe action**
```mermaid
sequenceDiagram
  actor You
  participant Ctx as Context builder
  participant P as Planner (local LLM)
  participant I as Interpreter
  participant G as Gates
  You->>Ctx: "Plan tomorrow around the dentist"
  Ctx->>P: your own data only (never notifications/OCR text)
  P->>I: Plan DSL (≤ 12 steps, no loops)
  I->>G: each effect: schema → validators → capability policy
  G-->>You: create = done (undoable) · edit/delete = approval card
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
| On-device intelligence | llama.cpp (localhost) on the laptop via an `LlmExecutor` interface; deterministic engines for planning, rules, sleep, patterns, skills, work alignment; Reflex logistic-regression heads |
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
