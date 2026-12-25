# VaultFlow: brutal product review + ideation (2026-12-26)

Reviewer: product critic (read-only, no Gradle). Basis: `main` @ `d0081ea`, `docs/HANDOFF.md`, `docs/PROGRESS.md` (stale: 12-25),
`docs/qa/*.md`, `docs/research/*.md`, `docs/plans/*.md`, the renders in `docs/ui/{desk,phone}/*.png` and the code under `shared/ui`,
`shared/brain`, `androidCore`. Tonight's in-flight work (life areas/meds/coach, health profile/BMI/vitals, skill map + MCP,
Takeout import, brain context) is counted as **not on main**. Where a plan exists (`life-areas-coach.md`), I review it.

**One-line verdict.** The engine room is excellent: event log, undo, capability gates, no-INTERNET phone, and 132/132 safety
cases. The product is a Desk power tool wearing a companion's clothes. There is no first-run setup, nothing lets you close the
day, the phone brain and voice are missing, and the UI chrome is English-only. Health has only just started, and a coach
does not exist on `main` yet. A real user would bounce in week 1 on the phone and would keep Desk as a nice to-do list.

---

## 1. Scorecard (1–10)

| Area | Score | Evidence |
|---|---|---|
| First-run experience | **2** | No onboarding code anywhere (`grep -ril onboard` hits only tests and seed data). `DayProfile` (06:30–22:30, energy peak 09–12) is hard-coded "editable in settings later" (`engines/DayProfile.kt:5`). Phone needs two APKs (CORE + LINK), QR pairing, a SAF model pick and 5 special-access grants (notifications, usage access, notification access, Health Connect, calendar) with no guided flow. Phone Settings = theme + "Developer" (`docs/ui/phone/settings-dark.png`). Desk hotkey `Ctrl+Alt+Space` is taken on the owner's own laptop. |
| Daily core loop (capture → plan → do → review) | **5** | Capture p50 17.7 ms, ranked Now, deterministic planner, locks and undo all work on Desk. **Review is missing**: no shutdown, no rollover and no weekly review on main. `userPinned` feeds 10 % of the plan score (`DayPlanner.kt:264`), but nothing ever sets it. Capture is O(n) (62.9 ms at 1000 items, `desk-qa` §Perf). |
| Speed | **6** | Ask p50 1.23 s, p90 2.72 s, cold first Ask 1.35 s after warm-up (`brain-perf-2026-12-26.md`). Model load is about 10 s. Voice is unusable: TTS 7.6–8.6 s per line and STT RTF 1.3–1.9. |
| AI usefulness | **5** | Golden 128/150. The 30-request run went **19/30 valid** before the context-full fix, and the post-fix 30-request score was never re-measured. Telugu: 2 of 5 correct (#26/#27 failed, #29 only searched). The planner sees **no** life, health or money data (`life-areas-coach.md` Gaps). No time-scoped recall ("what did I say last week"). Phone has no LLM on main. |
| Trust / safety | **8** | CORE has no INTERNET, SQLCipher with a Keystore-wrapped key (`8fd4ccd`), CaMeL gates, safety 132/132, and every write is undoable. Deductions: raw capture text is stored forever (T5), and backups were unrestorable until `0a58103` (`code-audit-2026-12-26.md` #1). Injection plans could still create tasks titled with attacker text (QA 12-25 #22/#25; not re-verified since). |
| UI/UX polish | **6** | The dark glass Desk looks premium (`docs/ui/desk/now-dark.png`). But jargon is everywhere: `P2/P3` chips, "Risk medium", unlabeled "Energy 1 2 3 4 5", a raw ISO "2026-12-26 · tomorrow" on the draft card (`phone/plan-dark.png`), "Reflex: trained on 186 labels", "SQLCipher database open" (`phone/settings-dark.png`). The Desk sidebar has 14 destinations. |
| Phone experience | **3** | Layout is done (bottom nav, renders), but every phone behaviour is DEVICE-PENDING. No phone harness run is recorded since 5a. No phone Ask (`PhoneBrain` is in another worktree). No voice and no `AssistantService` in the manifest. Share-to-capture is deliberately ignored (`MainActivity.kt:114`). |
| Widgets | **4** | NextAction, DayRing, Agenda and Capture widgets plus a Capture QS tile exist, with Done/Snooze (`HomeWidgets.kt`). None is device-verified. No lock-screen glance and no Focus tile. |
| Multilingual | **3** | Telugu content renders and DateParser knows Telugu/Tenglish. **All UI chrome is hard-coded English**: `VaultFlowStrings.kt` has 2 strings, and `phone/lang-te-dark.png` shows "NEXT ACTION", "Mark done" and "UP NEXT". Hinglish STT word match is 0.30, there is no Telugu STT/TTS, and the Reflex `area` head has 0.354 accuracy (wrong chips, e.g. "money" on "buy medicines for mom"). |
| Health / companion depth | **2** (→5 when life areas + health profile merge) | On main: Health Connect daily aggregates and usage minutes only. Meds, adherence, fitness, skills and wellbeing limits are in `life-areas-coach.md` (not merged). No BMI, vitals, food or emergency info on main. |
| Coaching quality | **2** (→4) | Rules engine, drift nudge and a 3/day budget exist. The deterministic coach (evening/weekly cards) is unmerged, and it is read-only: it reports but never helps you decide. No "why" on Now. |
| Data portability | **4** | age-encrypted backups (portable since `0a58103`). No human-readable export (CSV/JSON/Markdown). Import is only the in-flight Takeout work. |
| Reliability | **5** | 1119 tests, `kill -9` safe, hash chain, Guardian. But each nightly audit finds 9–22 real bugs (reminders firing on done tasks, wrong due after edit, double approval). Sync has **never** run on a real LAN, and the voice selftest is flaky. |

**Weighted overall: about 4.3/10.** Strong foundation, weak product surface.

### The 10 worst problems in week 1
1. **No setup, so wrong defaults forever.** A night-owl who works 11:00–20:00 gets plans from 06:30 with the energy peak at 09–12 (`DayProfile.kt`). There is nowhere to change this.
2. **Phone Ask is dead.** The headline "companion" tab has no model on main (HANDOFF §4b #2). On the phone, the Ask bar (`phone/ask-dark.png`) is a promise the app cannot keep.
3. **"Health" means Guardian.** A user looking for their health opens the Desk sidebar "Health" and sees "Chat model broken, tried retry, restart, degrade… `chat_model:timeout`" (`desk/health-dark.png`). That is a naming collision with the #1 thing they asked for.
4. **Telugu is skin-deep.** Chrome is English; "groceries task ayipoyindi, done ani mark cheyyi" only searches; 2 of 5 Telugu requests fail (`brain-perf` #26–30).
5. **Voice is not an assistant.** An 8 s spoken reply on Desk; no phone voice; no power-button assistant.
6. **The day never closes.** Unfinished tasks silently go overdue in red (`phone/now-dark.png`, "11:00 overdue"). There is no rollover, no "tomorrow's top 3" and no wind-down. This is exactly the Sunsama ritual the market scan says users value most.
7. **Approval fatigue for trivial acts.** "Mark the groceries task done" needs an approval click (`update_item` = MUTATE, QA #9). One reschedule produced two approvals (QA #15).
8. **Demotivating goals.** Progress = the share of projects with zero open tasks, so goals sit at "0%" for weeks while "Run a half marathon" shows 100 % (`desk/goals-dark.png`; `ui-redesign.md` Known gaps).
9. **Money is collected but never shown.** UPI notifications become `ledger.recorded` events (`LedgerProjector.kt`), but no screen reads `ledger`. The only consumers are a rule counter and `DebugPhoneReceiver.kt`.
10. **Two devices, two truths.** Phone↔laptop sync has never run on a real LAN, Desk rings reminders only while Desk runs, med reminders are phone-only (`MedSchedule.REMINDER_AFFINITY`), and reminder notifications lack the spec'd "Reschedule" action (`ReminderReceivers.kt:92-93`: Done and Snooze only).

---

## 2. What is missing for a "companion"

| Capability | On main | Verdict |
|---|---|---|
| Morning ritual | Morning Pack card on Desk only; needs Night Mind overnight; no phone delivery at wake time | **Extend:** 1 calm notification at wake time, built from the pack (exempt from the budget, user-scheduled) |
| Evening ritual / sleep wind-down | Missing (the coach evening card is a read-only report) | **Build #2** (shutdown + rollover + wind-down line) |
| Conversational memory ("you said last week…") | Hybrid retrieval, episodes and facts exist; no time-scoped recall tool; replies never cite past captures | **Build #11** (USER-provenance only, date-windowed read tool) |
| Life timeline | Missing | **Build #12** (read-only view over events) |
| Relationships / people cadence | `people` is in the spec §2.2 but **absent from the schema** | **Build #9** |
| Finance overview from UPI | Data yes, UI no | **Build #4** |
| Goals → projects → weekly review | Goals and projects yes; weekly card read-only (unmerged); no "pick next week's 3 outcomes" | **Build #10** |
| Focus mode with app friction | Desk focus overlay + drift nudge; phone nothing | **Build #14** (L: Accessibility/overlay policy risk) |
| Habit stacking | Missing | Later: a habit `after:` anchor so the planner places it right after the anchor block |
| Streak protection | Missing; streaks are unforgiving | **Build #8** |
| "Why" explanations | Plan block reasons and Not-today reasons exist; Now hero has no why | **Build #6** |
| 3-minute onboarding | Missing | **Build #1** |
| Data export | Encrypted backups only | **Build #5** |
| Emergency card | Missing | **Build #13** after the health profile merges |
| Travel mode | Missing; IST is a hard rule for display | Defer: needs an owner decision on a display time zone |
| Bilingual voice replies | English SAPI only | **Build #15** (L) |
| Quick actions from notifications | Done/Snooze only; Skip constant added without a button (life-areas) | **Build #6** (Tomorrow / Skip buttons) |
| Lock-screen / glance | Home widgets only | **Build #7** (ongoing "Now" notification) |
| Telugu-first copy tone | No string table | **Build #3** + §5 |

---

## 3. Top 15 features ranked by impact/effort

★ = **build next** (about 2–3 h each, one agent, self-contained, no overlap with tonight's agents). Each must follow AGENTS.md: events only, Undoable/Irreversible, an E2E test through EventStore → Projector, and Desk selftest coverage. Each takes the next free migration number at merge time (life-areas takes `13.sqm`).

### ★1. 3-minute setup + permissions checklist (M)
- **Story:** "On first launch I tell it my name, language, wake/sleep times, work hours and when I'm sharpest. I pick up to 3 starter goals, and it shows me which permissions are missing."
- **Flow:** shown when `user_profile.onboarded_at` is null.
  1. Name + language (`en`/`te`/`hi`).
  2. Wake/sleep and work start/end as preset chips (06:00/07:00/08:00…), plus peak (Morning / Afternoon / Evening).
  3. Starter templates: Walk 30 min daily (habit, area health); Practice a skill 20 min (goal + habit, area skills); Deep work 2 h on weekdays (habit, work); Track spending (no-op flag). These go through the existing `GoalsService.createGoal/createHabit`.
  4. Checklist: one row per permission with its live status and an "Open settings" button (allowlisted intents only). Desk shows the model, hotkey and sync status.
  "Later" sets `onboarded_at` too. Settings → "Profile" reopens steps 1–2.
- **Components:** new `profile.set` event, Undoable with per-field before/after, projecting a single-row `user_profile` table (`me`; display_name, language, day_start_min, day_end_min, work_start_min, work_end_min, peak, onboarded_at). `DayProfile.fromProfile()` shifts the energy curve by peak. Also `ui/OnboardingScreen.kt`, `VaultFlowApp` gate, Desk + phone composition roots. Keep it separate from the health-profile agent's tables.
- **Acceptance tests:** `OnboardingFlowTest`:
  - completing the steps appends exactly 1 `profile.set` and N goal/habit events;
  - tomorrow's `DayPlanner` output has no block before `day_start_min` = 07:00 and puts deep tasks in the evening when peak = evening;
  - undo of `profile.set` restores the defaults;
  - `LifeProjectionPropertyTest`-style live == shuffled == rebuild for profile events.

  Desk `--selftest --phase ui --only onboarding` renders all 4 steps.
- **Risks:** migration-number clash; scope creep into health fields (they belong to the health-profile agent).

### ★2. Close the day: shutdown + rollover + wind-down (M)
- **Story:** "At 21:30 a 2-minute card walks me through today's leftovers. I move each one with one tap, pick tomorrow's top 3, and see how tomorrow starts."
- **Flow:** the Now card "Close the day (2 min)" appears after `day_end − 60 min`, or on demand from the command bar ("close day").
  1. A summary line: done/planned, plus coach numbers when merged.
  2. Each open task due today or overdue gets 5 actions: **Tomorrow** (same clock time, or date-only), **Pick day**, **Someday** (clear due), **Done**, **Drop** (archive). All run as USER actor through existing `UpdateItem`/archive commands. Reminders follow through the shared reschedule helper from `0a58103`.
  3. Pick ≤ 3 for tomorrow: `priority = 1`, due tomorrow, and finally set `userPinned` from `priority == 1 && due == tomorrow` in the planner input.
  4. Draft tomorrow's plan through `DayPlanService` (draft, not locked). Then show one wind-down line: "Tomorrow starts 09:30 with *X*. Quiet hours from 22:30."
  Appends an Irreversible `day.closed{day}`, and the card hides once it exists.
- **Components:** `engines/ShutdownService.kt`, `ui/ShutdownCard.kt`, `GoalsService.editTask` reuse, `DayPlanner` pin wiring, `MorningPack` reads `day.closed` ("You closed yesterday at 21:40").
- **Acceptance tests:** `ShutdownFlowTest` seeds 5 tasks due today (2 done, 1 with an 18:00 reminder):
  - Tomorrow on the reminder task gives due and armed alarm = tomorrow 18:00 IST, with the old alarm cancelled;
  - Drop gives `deleted = 1` and no armed alarm;
  - top-3 tasks are the first placed blocks in tomorrow's plan;
  - a second run on the same day appends **no** `day.closed`;
  - undo of the session restores all dues and alarms.
- **Risks:** overlap with the coach evening card (render it as the header, don't duplicate the numbers); nudge budget (the card is not a notification by default).

### ★3. Language switch: Telugu/Hindi UI chrome (M)
- **Story:** "I switch to తెలుగు and the buttons, headers, dates and empty states are Telugu. Task text stays as I typed it."
- **Flow:** Settings → Language (English / తెలుగు / हिन्दी), stored as a device-local setting like the theme (and written by ★1 when present). `LocalVfStrings` CompositionLocal.
- **Components:** `ui/i18n/VfStrings.kt` (an interface of about 90 keys: nav labels, Now/Plan/Inbox/Ask/Settings headers, buttons, empty states, capture placeholder, approval verbs) with `EnStrings`/`TeStrings`/`HiStrings`. `HumanFormat` gets weekday/month/today/tomorrow/overdue per language. Copy follows §5. Screens touched: NowScreen, PlanTab, InboxTab, AskTab, SettingsScreen, and the `AppScaffold` nav only (avoid LifeTab and the other agents' files).
- **Acceptance tests:**
  - `StringsCompletenessTest`: every key is non-blank in all 3 languages, and `te`/`hi` values contain no ASCII words outside an allowlist (VaultFlow, OK, AI, app names).
  - `HumanFormatI18nTest`: `te` → "రేపు 10:00" and "గడువు దాటింది"; `hi` → "कल 10:00".
  - UI selftest `lang-te`: the nav labels' rendered text contains Telugu code points (U+0C00–U+0C7F).
- **Risks:** merge conflicts in hot UI files (land it early); Telugu glyph clipping in 34 dp controls.

### ★4. Money view from the UPI ledger (M)
- **Story:** "I see what I spent today, this week and this month, where it went, and I can fix a wrong category."
- **Flow:** Desk sidebar "Money" (Library group) and phone More → Money. It shows today, 7 days and 30 days of debits; credits are separate. Also the top 5 counterparties, category split, a 30-day sparkline and the largest payment. Tap a row → category picker.
- **Components:**
  - `ledger/MoneyService.kt` (shared, queries `ledger` only);
  - `ui/MoneyTab.kt`;
  - new Undoable event `ledger.categorized{ledgerId, before, after}`, projected into a `ledger_category_override(ledger_id PK, category, hlc)` table with LWW by HLC;
  - an `IndianRupee` formatter.

  Counterparty text is NOTIF provenance: it is displayed with the small "from a notification" chip and never enters planner context.
- **Acceptance tests:**
  - `MoneySummaryTest`: 40 synthetic `ledger.recorded` events over 35 days give exact paise totals per window, IST boundaries (23:59 vs 00:01 IST) and credits excluded from spend.
  - `LedgerCategorizeUndoTest`: categorize → undo → original; live == shuffled replay.
  - `IndianRupeeFormatTest`: 123456789 paise → "₹12,34,567.89".
  - UI selftest `--only money`.
- **Risks:** low on-device data until the phone listener runs (DEVICE-PENDING); a budgeting scope creep (no budgets tonight).

### ★5. Export my data (readable) (S)
- **Story:** "With one button I get my whole life as files I can open in Excel or any editor. No lock-in."
- **Flow:** Settings → Data → Export. A plaintext warning ("These files are not encrypted"; unlock is required if the app lock is on). Folder picker → `vaultflow-export-YYYYMMDD/`:
  - `items.csv`, `goals.csv`, `projects.csv`, `habits.csv`, `habit_checkins.csv`, `checkins.csv`, `plan_blocks.csv`, `reminders.csv`, `ledger.csv`;
  - `events.jsonl` (header fields + exact payload);
  - `README.txt` (what each file is; times in UTC ms plus an IST column).

  Excluded: `local_*` tables, keys, vectors, sync secrets, backups. Appends an Irreversible `export.created{counts}`.
- **Components:** `desktopMain/export/ExportService.kt`, a Settings row, a Desk composition-root button. The phone (SAF `CREATE_DOCUMENT` plus an outbound-intent allowlist entry) is a follow-up.
- **Acceptance tests:**
  - `ExportServiceTest`: CSV row counts == table counts; RFC 4180 quoting of commas, quotes, newlines and Telugu text (UTF-8 with BOM so Excel shows Telugu); `events.jsonl` line count == `events` count, and each line's hash recomputes from header + payload bytes.
  - `ExportExcludesSecretsTest`: no output file contains the DB key bytes, the age identity or `local_sync_peer_secrets` values.
  - Desk `--selftest --phase export`.
- **Risks:** plaintext on disk (that is the point; warn clearly, and offer "encrypt with my backup key" later).

### 6–15

| # | Feature | User story · flow | Components | Effort | Risks |
|---|---|---|---|---|---|
| 6 | "Why this?" + smarter notification actions | The Now hero shows a "why" line built from the score terms ("due 17:00 · linked to *Beta launch* · you pinned it"). Reminder notifications get **Tomorrow 9:00** and **Skip** | `DayPlanner` score breakdown → `NowScreen`; `ReminderReceivers` (2 actions), `ReminderEngine.markSkipped` (life-areas) | S | Notification action limit is 3: drop Snooze 10m → long-press |
| 7 | Lock-screen glance | A silent, ongoing "Now" notification with the next action + Done; it hides during quiet hours | `androidCore/NowNotification.kt`, widget snapshot reuse | S–M | Notification fatigue; make it opt-in |
| 8 | Streak protection | One free "rest day" per week is applied automatically; you can mark sick/travel days; the copy never shames | `habit.rest_used` (Undoable), streak calc in `HabitSchedule` | S | Streak inflation; cap at 1/week |
| 9 | People cadence | "Call Amma every 3 days": pick contacts (Contacts provider) or add them by hand; a card shows when the cadence is overdue; logging a call resets it | `people` table + `person.*` events, `ContactsContract` read (`READ_CONTACTS`), coach card | M | Contacts permission is sensitive: names only, no numbers stored |
| 10 | Weekly review loop | Sunday: goals → "this week's 3 outcomes" → each becomes a pinned task or project; last week's outcomes are shown done or not | extends the coach weekly card; `GoalsService` | M | Ritual fatigue: keep it under 5 min, skippable |
| 11 | Conversational recall | "What did I say about the landlord last week?" gives an answer that cites the dated capture | read tool `recall(query, from, to)` over USER-provenance rows; reply builder in code | M | Brain-context agent owns this; provenance laundering (test it in the safety suite) |
| 12 | Life timeline | One scroll per day: captures, done tasks, workouts, doses, spend, focus minutes | read-only projection over events + `signals`; `ui/TimelineTab.kt` | M | Performance on large logs (page by day) |
| 13 | Emergency card | Blood group, allergies, conditions, meds and an emergency contact on one screen; can be exported as a PNG for the lock-screen wallpaper | depends on the health profile; render to an image locally | S (after HP) | Sensitive data on the lock screen: explicit opt-in |
| 14 | Focus mode with friction | Starting a deep-work block opens a 10 s "Are you sure?" pause screen before flagged apps; Desk uses the overlay | Accessibility/overlay service on the phone; Desk `FocusOverlayWindow` | L | Play-policy irrelevant (sideloaded), but Accessibility is powerful: needs its own threat-model entry |
| 15 | Bilingual voice | Push-to-talk on the phone; replies in Telugu/Hindi via Piper voices | sherpa-onnx STT + Piper TTS, pinned models via the installer | L | Model size, latency, and the quality of Telugu voices |

Also worth it later: share-sheet capture as **NOTE provenance** (today `MainActivity` ignores all shared text); habit stacking; travel mode.

---

## 4. Kill list (cut or fold; less is more)

1. **Rename Guardian "Health" → "System"**, and fold Night, Sync, Security, Rules, Brain updates and Developer into it. This frees "Health" for the user's body.
2. **Desk sidebar 14 → 6:** Now · Plan · Inbox · Ask · Life · More. Vault becomes `Ctrl K` search, not a tab.
3. **Scripts tab:** Desk ships zero scripts. Hide it until one exists.
4. **`draft_reply`, `open_workspace`, `run_script` in the planner prompt** while there's no mail connector or script. They cost prompt tokens (context-full was a real failure) and add attack surface.
5. **`P1/P2/P3` chips** → one "Important" flag. **"Risk medium"** → a plain sentence ("Changes a date. You can undo it.").
6. **Energy 1–5 segmented** → Low / OK / High, defaulted from last night's sleep (Health Connect).
7. **Now duplication:** the hero item repeats in the Today strip, and the "16 %" ring repeats "1/6 done". Keep one of each.
8. **Goal ring "% of projects clear"** → show the target metric, or no ring at all.
9. **Desk SAPI spoken replies** default OFF until a TTS under 1 s exists. Keep voice capture.
10. **Four Desk entry points** (tray, hotkey, command bar, focus overlay) → keep the command bar + tray.
11. **Phone "Developer" section** → hidden behind 7 taps on the version row.
12. **"Earlier runs" + "Brain updates" in the Ask chat column** → move them to System. Ask should be a conversation.

---

## 5. UX copy and tone guide

**Voice:** a calm older sibling, not a cheerleader and not a doctor. Default to respectful-warm (మీరు / आप), with an optional casual mode (నువ్వు / तुम).

**Rules:**
- Lead with the number or the fact.
- At most 1 sentence + 1 question.
- No "!", no emojis, no guilt words ("failed", "lazy", "you should").
- Always offer the next tap.
- Cite the source ("from your sleep data").
- Health text never gives dosing advice.
- In Telugu/Hindi, keep tech nouns and app names in English when that's how people speak (టాస్క్, ఫోకస్, YouTube).
- Dates follow the language ("రేపు", "कल"), with digits in Latin.

| Moment | English | తెలుగు | हिन्दी |
|---|---|---|---|
| Morning | Morning, Ravi. Three things today; the first is at 9:30. | శుభోదయం రవి. ఈరోజు మూడు పనులు; మొదటిది 9:30కి. | सुप्रभात रवि। आज तीन काम हैं; पहला 9:30 बजे। |
| Leftover task | Didn't get to "Pay electricity bill". Move it to tomorrow? | "కరెంట్ బిల్లు కట్టడం" కాలేదు. రేపటికి మార్చనా? | "बिजली का बिल" नहीं हो पाया। कल पर कर दूँ? |
| Overcommit | 9 h of tasks, 6 h free. Pick what can wait. | 9 గంటల పనులు, ఖాళీ 6 గంటలే. ఏది ఆగొచ్చో ఎంచుకోండి. | 9 घंटे के काम, खाली 6 घंटे। जो रुक सकता है, चुनिए। |
| Streak saved | Missed yesterday's walk. A rest day covered it; your streak is safe. | నిన్న వాక్ మిస్ అయ్యింది. విశ్రాంతి రోజుగా లెక్కించాను; మీ వరుస అలాగే ఉంది. | कल की सैर छूट गई। आराम का दिन गिन लिया; आपकी लय बनी हुई है। |
| Medication | Time for Metformin 500 mg. Taken? | Metformin 500 mg వేసుకునే సమయం. వేసుకున్నారా? | Metformin 500 mg लेने का समय। ले ली? |
| Focus nudge | 45 min on YouTube in your focus block. Back to "Beta checklist"? | ఫోకస్ సమయంలో YouTubeలో 45 నిమిషాలు. "Beta checklist"కి వెళ్దామా? | फोकस समय में YouTube पर 45 मिनट। "Beta checklist" पर लौटें? |
| Approval | Move "Passport renewal" to Mon 28 Dec, 10:00? You can undo it. | "Passport renewal"ని సోమ 28 డిసెంబర్, 10:00కి మార్చనా? తర్వాత రద్దు చేయొచ్చు. | "Passport renewal" को सोम 28 दिसंबर, 10:00 पर कर दूँ? बाद में बदल सकते हैं। |
| Model off | I can't think right now; the model is off. Your note is saved. | ఇప్పుడు ఆలోచించలేను; మోడల్ ఆఫ్‌లో ఉంది. మీ నోట్ సేవ్ అయ్యింది. | अभी सोच नहीं पा रहा; मॉडल बंद है। आपका नोट सेव हो गया। |
| Evening | 4 of 6 done and a 35-min walk. Anything for tomorrow? | 6లో 4 పూర్తి, 35 నిమిషాల వాక్. రేపటికి ఏమైనా ఉందా? | 6 में से 4 पूरे, 35 मिनट की सैर। कल के लिए कुछ? |
| Health disclaimer | I'm not a doctor. For dose changes, ask your doctor or pharmacist. | నేను డాక్టర్‌ని కాను. డోస్ మార్పుకు మీ డాక్టర్ లేదా ఫార్మసిస్ట్‌ని అడగండి. | मैं डॉक्टर नहीं हूँ। खुराक बदलने के लिए डॉक्टर या फार्मासिस्ट से पूछें। |

**Never write:** "You failed your goal", "Great job!!!", "You should sleep more", "AI is thinking…", "τ", "caps:USER", or "Risk medium". The Telugu strings above are a first draft and need one read by a native speaker before they ship (owner).
