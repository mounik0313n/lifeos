# Skill map: dynamic (lane skill-map-dynamic, 2026-12-26)

Owner feedback: the Skills screen was a fixed list of three target profiles, "No skills yet" and an empty ring.
Wanted: a skill map that grows from real behaviour. Owner pre-approved the work and was away, so the decisions
below were taken in the lane and are recorded here.

## What changed
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Deterministic SkillSignals engine (tasks, goals, projects, practice, quick logs, habits, Desk work → minutes per skill) | `shared/.../skills/SkillSignals.kt`, `SkillCatalog.kt` | `SkillSignalsTest` (8 cases) | DONE |
| Editable synonym table + learned co-occurrence (repo / project) | `SkillCatalog.kt`, per-skill "Words" (existing `skill.updated` keywords) | `workTitlesMapToSkills…`, E2E | DONE |
| Per skill: 7 / 30-day minutes, trend, last practised, confidence, 8-week series | `SkillSignal` | `trendWeeksAndConfidenceAreBounded` | DONE |
| Suggested skills: Add → `skill.created`; Hide → `skill.suggestion.hidden` (undoable, remembered) | `SkillEventPayload.kt`, `SkillFold.kt`, `SkillService.addSuggested/hideSuggestion` | E2E, `EventCodecTest` | DONE |
| Dynamic target from goals / projects / practice + optional typed target; templates only as "Ideas" | `SkillSignals.dynamicTarget`, `SkillService.setCustomTarget` | `dynamicTargetComes…`, E2E | DONE |
| Gaps + weekly DRAFT use dynamic levels (max(own rating, evidence level)) and the dynamic budget | `SkillEngine.gaps`, `SkillService.assemble` | `SkillMapTest` (unchanged, green), E2E (140 min → 3 blocks) | DONE |
| Redesigned Skills screen (Desk + phone): bento, bubble map, suggestions, next steps, target card, skill rows with level dots + 8-week bars, empty state | `shared/.../ui/SkillsScreen.kt`, `VfStrings.kt` (SK_*) | `controllerIntentReachesTheReadModelAndUiState`, UI selftest shots | DONE |
| UI shots desk + phone, dark + light | `desk/.../SkillsUiPreview.kt`, `UiSelfTest.kt` | `--selftest --phase ui --only skills*` / `life-skills*` | DONE |

## Engine (pure, commonMain, no LLM)
- Inputs (read by `SkillService.signalInput`): `skill.*` fold; USER-provenance tasks (done = minutes, open = mention),
  goals, projects, habits (done days × duration); Life skill quick logs; Desk `work.activity` samples (app, repo and
  the window title only when it is not on the private list: private titles arrive hashed and are never read).
- Tokens: lower-case words, camelCase split (`MainActivity.kt` → main, activity, kt), `c++` kept, stopwords
  dropped, plus bigrams ("system design"). Matching is whole-token / bigram only (never substrings). Blockers stop
  an alias in a context ("compose" in a Gmail or Docker title is not Jetpack Compose).
- Learned co-occurrence: per repo / project, the share of directly-matched minutes per skill; a sample in that repo
  with no skill words is split over skills with ≥ 25 % share once ≥ 30 min are explained.
- Quick log slugs that match nothing become their own skill ("studied Spanish 25 min" → Spanish).
- Confidence = `1 − e^(−m30/240)` + 0.08 per extra evidence kind + 0.12 per mention (max 3) + 0.2 when the owner
  logged it; suggestions need ≥ 0.25, max 6, hidden keys never shown.
- Habit minutes are skipped on a day a quick log already counted the same skill (the life log also ticks the habit).
- Totals (bento): minutes in 7 days counted once per evidence unit, active tracked skills, day streak.

## Dynamic target (no event; computed on every view)
- Owner's typed target (existing `skill.target.set`) is kept as is; a matching template adds its skills.
- Every skill a USER goal or project names → target max(3, level + 2); every tracked skill practised in 30 days →
  level + 1. Budget: typed target's, else parsed from a skills goal ("20 minutes a day" → 140 / week), else 180.
- Current level everywhere = max(own rating, evidence level), so real practice moves the map without re-rating.

## Privacy / rules
- Titles only from USER-provenance rows (NOTE / OCR / NOTIF / STARTER tasks never read); no window title is stored
  by this lane; the local model (Coach me) still sees only `SkillGuide.facts` (USER skill names + numbers).
- All writes are `EventStore.append()` with actor `user`; the new events are Undoable (hidden ⇄ restored).
- No new table, no migration (one read query added to `Skills.sq`).

## Not done / later
- Window-title words are used only when the Desk work sensor records them (titles of private-list apps stay hashed).
- Phone has no work sensor: on the phone the map grows from tasks, goals, quick logs and synced Desk samples.

## Navigation
Decision: the skill map is no longer a Labs extra (it was hidden by default). It now grows from real data, so it is always in navigation (Desk Life hub, phone Life → Skills). `Labs.DESTINATION_IDS` = Local MCP, Takeout import, Scripts.
