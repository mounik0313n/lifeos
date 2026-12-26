# Skills + Work on real laptop data (lane skills-work-real, 2026-12-26)

## Problem (owner's real Desk)
Life → Skills tile said "Log practice like 'Kotlin 30 min'" and the goal "Practice a skill 20 minutes a day" showed 0m
although the WorkSensor recorded 2h 31m of focus that day in coding tools. The Work screen matched only by word
overlap until the owner answered labels.

## Root cause
1. The Life tile, the Life day (`CoachEngine.day` → `LifeDay.skillMin`), Goals ("Practice a skill …") and patterns
   counted ONLY Life quick logs (`life.log` kind `skill`). The skill map's evidence (laptop work, done tasks,
   habits, Skills-screen practice) was never read there, so they stayed at 0 whatever the laptop did, and the tile
   never showed the skill map's suggestions.
2. With no repo roots configured (the default) every work sample had `repo = null`: no project context, no repo
   co-occurrence; app names were only matched when they happened to be catalogue words (`studio64`), so terminals,
   git clients and language IDEs contributed nothing on their own.

## Fix (deterministic, no LLM, no new event, no migration)
- `SkillCatalog.APP_HINTS`: process name → words (Android Studio → Android, terminals → Linux & shell, git clients →
  Git, PyCharm → Python, DataGrip / DBeaver → SQL, …). Only the app NAME is read, so it works for private-list apps
  whose titles stay hashed. More aliases: `kotlinlang`, `sh`, `zsh`, `mingw64`, `pwsh`, `command prompt`,
  `common main`, `ipynb`, `gitkraken`, `sourcetree`. File extensions already count (`.kt`, `.kts`, `.py`, `.sq`, …).
- `WorkContext.projectOf(app, title)`: the project an IDE / editor / terminal title names
  (`lifeos – X.kt [module]`, `X.kt - lifeos - Visual Studio Code`, `MINGW64:/c/Dev/lifeos`). Used as the repo
  context when no repo root is configured (skills co-occurrence + Work features / tokens). Nothing new is stored.
- `SkillSignalsResult.trackedByDay` / `trackedDayTotal`: practised minutes of ADDED skills per IST day from every
  source except quick logs. `CoachEngine.day` adds them to `skillMin` / `skillMinBySkill` (cached per event count +
  minute), so Life, Goals and Patterns move once the owner taps Add. Suggestions are never counted until added.
- Life bento Skills tile: when nothing is practised yet but the skill map saw skills, shows "Seen in your work:
  Kotlin · Android · …" + "Tap to add or hide" (opens Skills, existing Add / Hide flow).
- Work cold start: bucket tokens / repo feature use the inferred project; a skill-domain hint (bucket skills vs task
  skills, 0.4) joins word overlap; `DayAlignment.ask` = the biggest unlabeled unmatched session (≥ 10 min) with the
  best-scoring task (else the plan block it ran in). The Work screen shows it as a one-tap card
  "40m in claude: was this for 'Write onboarding copy'? Yes / Not work" → the existing `work.label` event. On-screen
  only: no notification, the nudge budget is untouched.
- Cleanup: Night memory browser strings → `S.REV_MEM_*` (EN / TE / HI). `GoalMeasureUi` is still produced by
  `shared/sleep/SleepService.kt` (another lane) and asserted by `SleepFlowE2ETest`, so it is left for that lane.

## Tests
`SkillsWorkRealE2ETest` (synthetic real-shaped buckets → events → projector → signals → skill suggestions + Life
bento → Add → Life day + goal progress; Work day 1 matching + ask → label), plus the existing skills / work / life /
goals / strings suites.
