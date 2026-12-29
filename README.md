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


## How a day goes

```mermaid
flowchart LR
  A["Morning<br/>briefing"] --> B["Capture<br/>anything"]
  B --> C["Plan<br/>my day"]
  C --> D["Reminders<br/>on time"]
  D --> E["Focus on<br/>the laptop"]
  E --> F["Close<br/>the day"]
  F --> G["Overnight<br/>review"]
  G --> A
```

1. **Capture** a thought in a second, from the phone or the laptop, typed or spoken, in English, Telugu or Hindi.
   "Call plumber kal 5 baje" becomes a task with a reminder for tomorrow at 5 pm.
2. **Plan my day** fits your tasks into the free time you actually have, and tells you what it left for later and why.
3. **Reminders** arrive on time, even after a restart.
4. **On the laptop**, Saathi notices what you're working on and shows how your day compared with the plan.
5. **Close the day**: roll over what's left in a few taps.
6. **Overnight**, Saathi reviews the day and drafts tomorrow. In the morning you accept it, or change it.
7. **Your phone and laptop stay in sync** directly with each other, end-to-end encrypted. Nothing goes to a cloud.

You can see everything Saathi did, and undo any of it.

## Status

In active development. Builds are early test builds, not yet ready for everyday use.

## Privacy

No accounts, no cloud, no analytics, crash reporting or telemetry. The phone app cannot reach the internet at all.
Your data stays on your own devices, and backups are encrypted.

## Licence

Proprietary - all rights reserved. This repository is **not open source**: you may view it on GitHub, but you
may not copy, modify, redistribute, repackage (including as an AI agent skill or prompt) or use it to train AI
models without the owner's written permission. See [LICENSE](LICENSE).
