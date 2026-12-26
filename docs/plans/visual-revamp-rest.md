# Visual revamp: Goals & habits, Life hub, Vault, More, shell kit (2026-12-26)

Owner: "I hate this visuals." Lane `visual-revamp-rest` (other lanes own Now / Inbox / Plan / Ask, Skills, Work, Night, Rules / Activity).
Owner pre-approved; decisions below are recorded, not asked.

## Decisions
1. **Real goal progress, never a dead 0 %.** New pure engine `shared/goals/GoalProgress.kt` (`GoalProgressEngine`) picks ONE
   source per goal from its own words / area / target and measures the last 7 IST days (+ the 7 before for a week-over-week
   delta in points):
   sleep → average nightly sleep (HEALTH_DAILY `sleep_min`), focus / deep work → WorkSensor focus minutes, practice / learn →
   skill-log minutes (that skill when its slug is in the goal text), gym / workout → fitness minutes (weekly), steps, water,
   tasks of the goal's projects, habits that share a ≥ 4-letter word with the goal; otherwise "not measurable yet".
   An explicit time / metric word wins over tasks; activity goals with projects but no time target follow their tasks.
   No data = empty value ("no data yet"), not 0 %. Deterministic, no LLM, display-only (writes nothing).
   `GoalProgressReader` feeds it from `CoachEngine.range` (14 days, cached per event count + minute) and habit check-ins;
   `GoalsService.view()` attaches it to every active goal → `GoalUiModel.progress`.
2. **Life hub = bento.** `life/LifeBento.kt` builds `LifeBentoModel` from real read models (goals + progress, habits week
   + streak, steps / water / doses, sleep last night + 7-night bars, skills minutes this week + top skills, work focus +
   tasks done / planned + plan kept %). `ui/LifeBentoView.kt` renders it: wide = Goals (2/3) | Health rings, Habits (2/3)
   | Sleep, Skills | Work; phone = one column with Sleep | Skills paired. Every tile opens its screen. Sleep tile is
   neutral when there is no data ("Sleep appears when Health Connect shares it"). Desk: top of the Life hub page
   (`DeskNav.hubs(…, lifeTop)` → `LifeBentoHost`); phone: top of Life → Overview (was "Areas").
3. **Goals & habits screen.** Summary strip with three bold numbers (goals on track ≥ 70 %, habits done today, best
   streak); dense goal rows (progress ring, title, area chip on Desk, one plain progress line "6h 57m a night · goal 7h",
   7-day mini bars on wide screens, ± points pill, "⋯" menu: Edit / Add project / Archive); projects folded under the
   goal behind a count chip; "Projects without a goal" folded; habits as a Mon–Sun grid with tap-to-check today
   (`GoalsIntent.SetHabitDoneToday`), streak flame and schedule; one-line empty states with one action. Phone: one scroll,
   habits first (no inner segmented switch).
4. **Vault.** Search first (large field), filter chips with counts (All / Tasks / Notes / Events / Done; UI-local on the
   real results), result cards with a type icon tile, snippet, project / area chips and one plain "why"; tap opens the
   same task editor in place. One-line empty states.
5. **More hub.** Phone More = 2-column tile grid with one-line descriptions; Desk Life / More hub pages = tile grid
   (4 columns ≥ 900 dp) under an "Open" header.
6. **Kit.** `ui/kit/VfBento.kt` (BentoTile, BigNumber, DeltaPill, MiniBars, PercentRing, ConcentricRings, EmptyLine,
   HubTile, TileGrid); `SectionHeader` is now sentence-case 15 sp semi-bold with a count pill (no tiny grey caps);
   new icons Heart, Drop, Book, Note, User, Folder, Flame, Briefcase, More, Grid. Lime only on progress / primary.
7. Strings: `LB_*`, `GP_*`, `GH_*`, `VAULT_*` in EN + Telugu + Hindi script; `StringsCompletenessTest` cap 90..900.

## Tests
- `GoalProgressEngineTest` (source picking, parsing, per-source maths, delta, no-data, habits, none).
- `GoalProgressFlowE2ETest`: GoalsIntent → runtime → EventStore → projectors → CoachEngine → engine → `GoalsUiState`
  progress for sleep / focus / skill / habits / none, and `LifeHub.dashboard.build().bento` from the same data.
- Desk UI selftest shots: `goals`, `life-hub`, `more-hub`, `vault`, `settings`, `my-health`; phone `goals`,
  `life-areas`, `more`, `vault`, `settings` (+ light), `lang-te`, `lang-hi`. `--only` accepts a comma list.

## Not changed
Settings and Health screens keep their structure (already grouped by the screens audit) and inherit the new section
header; no new dependency, no migration, no new events, CORE manifest unchanged.
