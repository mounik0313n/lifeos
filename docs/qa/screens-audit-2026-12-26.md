# Screens audit, 2026-12-26 (all screens except Now and Ask)

Reference style: big rounded cards, clear section titles, progress bars for goals, week grids + streak pill for habits,
projects as To do / In progress / Done, one lime-on-near-black theme, plain words (no "AI", "model", "planner",
"event", "projection"), technical facts behind "Details". Screens checked in `docs/ui/desk` and `docs/ui/phone`
(Desk UI selftest, dark + light, synthetic selftest data only).

New kit (add-only): `kit/VfProgress.kt`: `VfProgressBar`, `ProgressText`, `WeekGrid` / `WeekDay`, `StreakPill`,
`DetailsDisclosure`, `EmptyStateAction`, `BoardColumns`.

| Screen | Problems found | Fixed / listed |
|---|---|---|
| Goals & habits (Life, phone Plan) | Goals as small rings; no project stages; habits as plain rows with no week; empty states without action | Fixed: goal cards with progress bar "60% · 6/10 tasks"; Projects as To do / In progress / Done columns (stacked on phone) with "n/m tasks done"; each habit a card with Mon–Sun week grid, streak pill, "Not today", quiet Edit / Archive; plain schedule ("Mon, Wed, Fri"); "Add your first goal / habit" empty states. Read model: `countDoneTasksByProject` query + `HabitView.week` (read-only, no migration) |
| Vault | Jargon chips "keyword / semantic / linked / external"; "Reflex" chip on questions | Fixed: "Finds similar words too / Exact words", "Linked to X", "From outside", "Quick question" |
| Plan | Draft caption with zero parts ("replaces 0"); "Tomorrow · tomorrow" (already fixed in code, PNG was stale) | Fixed: caption shows only non-zero parts |
| Inbox | Desk approvals live in Ask (other lane) | No change needed |
| Settings | One flat list; tech rows ("Retrain", "embeddings") at top level | Fixed: General / Your data / Connectors / Sync / Labs groups; technical rows under Labs → "Technical details" (Desk); compact rows stack controls under text |
| Sync (Desk) | Node ids, ack seq, interfaces up front; long subtitle; small digits | Fixed: status card "Linked to phone · last sync 6 min ago" + one primary (Sync now / Turn sync on); 6-digit pairing prominent (56 sp); devices with Unpair + Details; "Needs a look" plain titles; Connection settings collapsed |
| Sync (phone pair screen, Android views) | "Paired with <node>" messages; small digits | Fixed: "Linked to your laptop · last sync HH:mm", 56 sp digits, Sync now / Unpair hidden when not paired. Listed: screen is still plain Android views (not Compose kit) |
| More hub (Desk + phone) | Rows without one-line descriptions on phone; Labs items | Fixed: every phone row gets a caption (configured caption, else the screen subtitle); Desk captions rewritten; Labs items stay hidden unless Labs is on |
| System / Guardian | "Event store", "Projections", "Chat model", "Embedder", hash-chain / 127.0.0.1 details, probe ms up front; banner titles like "Exact alarm fallback", "Same field 60s" | Fixed: plain part names ("Your saved data", "Lists and search", "Ask", "Similar-word search") + Working / Slow / Not working; details, probes and fingerprints under "Technical details"; plain banner titles for known card / warning kinds |
| Night | "Night Mind", "Morning Pack", step names "Ingest + normalize", "Embed", confidence %, "imp %", provenance tags "notif" | Fixed: subtitle "Overnight prep, morning briefing, backups and what Saathi remembers"; plain step names; steps behind "Steps" (open when one failed) with "n of m steps done"; "Things about you" / "Days"; source chips "from a notification / photo / note" |
| Skills (Labs) | Empty chart; jargon; no next action | Fixed: "Your target" card with readiness bar and preset chips, "Next steps", text instead of an empty chart |
| Life / Dashboard / Life hub | "planner" wording | Fixed: "Your plan keeps them for you", "Slot added. Your next plan keeps it free." |
| Rules (Desk) | Raw Material widgets, no kit | Fixed: kit cards, "Suggestions today x of y" bar, Dismiss + "Stop suggesting this", On / Off segmented, skeleton + empty state |
| Work (Desk) | "sensor", "Nudges", "Drift", settings file path + hotkey up front, "(private: hashed)" | Fixed: Focused / Distracted / Suggestions, "Tracking", "Off plan", settings file + hotkey under a disclosure, "(private title hidden)" |
| Voice (Desk) | "whisper.cpp", "Speech model", "hashed in N ms", "Thinking (local model)…", Piper engine text | Fixed: plain intro, "Speech files", "Installed and checked." with path + timing under Details, "Thinking…", "Uses the voice built into Windows." |
| Import (Desk, was "Connectors" / Takeout) | Raw Material, title "Settings · Connectors", long jargon paragraph, checkbox row | Fixed: renamed "Import", kit cards, one primary "Import a Takeout file", contact-details toggle chip, Watch a folder card, plain summary line |
| Security (Desk) | Raw Material; key mode / migration ms / event count up front | Fixed: kit cards, App lock On / Off + Lock now, "Your data is encrypted" with key facts under Details |
| Export (Desk) | "model files" | Fixed: "app files" |
| MCP (Desk, Labs) | "stdio", "PROPOSE" | Fixed subtitle: "Let another assistant app on this laptop read your data and suggest changes you approve". Listed: tool-name list and the long OFF-by-default paragraph are still technical |
| Scripts (Desk, Labs) | "the assistant" wording | Kept (Labs screen, plain enough); no change |
| Onboarding | Small step overline only | Fixed: step progress bar + headline-size step title; Desk device fact "Assistant" (no "model") |
| Phone Connectors section | "Connectors", "last pull", "Refresh connectors" | Fixed: "Phone data", "updated …", "Update now" |
| Selftest data | Old "VaultFlow" brand and "money" areas in synthetic data | Fixed: "Saathi beta", work / home areas; habit weeks and project done counts for the new layouts |

## Listed, not fixed (needs behaviour or belongs to another lane)
- Ask lane (not mine): `AskModels` / `AskTab` still say "model", "planner", "Brain"; `SelfUpdateUi` "Brain updates", "Planner prompt"; `PhoneBrain` "AI model not installed".
- Goals: the goal's own metric (e.g. "25 beta users") has no tracked current value, so the bar uses linked tasks. A "log progress" action needs a new event.
- Phone pairing screen is Android views, not the Compose kit; a Compose port is new work.
- Night step summaries ("5 episodes · 3 facts") come from the engines; they are now behind "Steps".
- No dead buttons found that needed removal; every button on the touched screens is wired.
