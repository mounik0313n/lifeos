# UI redesign (Desk first)

Status: Desk restyled screen by screen. The kit is shared (commonMain). Phone layout work (bottom nav, swipe actions, phone screenshots) is **paused by owner decision**; the phone currently renders the same sidebar shell.

## Before / after

**Before (f7d426b):** stock Material 3 on a white surface; a row of `TextButton` tabs ("Now (5) Plan (8) …") in the header; every row a default `Card` with `TextButton`s; status strings like `caps:USER`; Plan = flat coloured boxes with emoji locks; Ask = debug console text; Desk had a second tab strip ("VaultFlow / Work / Command bar / Voice") above the shared app. No dark theme, no tokens, no icons. (No PNGs of the old UI were captured; the old code is at `f7d426b`.)

**After:** `docs/ui/desk/<screen>-{light,dark}.png` (1280×800, synthetic data), rendered by `--selftest --phase ui`:

| Screen | Light | Dark |
|---|---|---|
| Now | `docs/ui/desk/now-light.png` | `docs/ui/desk/now-dark.png` |
| Plan | `plan-light.png` | `plan-dark.png` |
| Inbox | `inbox-light.png` | `inbox-dark.png` |
| Ask | `ask-light.png` | `ask-dark.png` |
| Goals | `goals-light.png` | `goals-dark.png` |
| Vault | `vault-light.png` | `vault-dark.png` |
| Night | `night-light.png` | `night-dark.png` |
| Work (Desk) | `work-light.png` | `work-dark.png` |
| Settings | `settings-light.png` | `settings-dark.png` |
| Scripts (Desk, Slice 8d) | `scripts-light.png` | `scripts-dark.png` |
| Command bar (Desk, 680×400) | `commandbar-light.png` | `commandbar-dark.png` |

Regenerate: `.\gradlew.bat :desk:run --args="--selftest --phase ui --profile <temp dir> --out <abs path>\docs\ui\desk"` (add `--only plan` for one screen). Without `--out` it only asserts: no crash and ≥ 24 distinct colours per frame.

### Critique log
- Round 1: Morning-Pack overline "DRAFT PLAN (PREVIEW — OPEN PLAN TO COMMIT)" wrapped → short "Draft plan" in the briefing. Plan subtitle was a raw ISO date → long date. Work durations "1h 25m" wrapped → wider column.
- Round 2 (after merging Slice 8d): command bar rendered blank because `VfTextField` applied the caller's `Modifier.weight` to an inner Column child (vertical weight) → modifier now goes on the outer container. Vault showed two "external" chips → removed the duplicate. Plan draft card header wrapped into three lines in the 320 dp rail → stats moved to their own line.
- Slice 8d pieces restyled with the kit, behaviour unchanged: Plan draft Accept / Reject (right rail, AI-tinted card) and "Draft accepted · Undo accept" banner; Ask `ask_user` question card (option buttons, answer field, Skip / Answer) and READ-tool facts block (untrusted lines get a warning chip); Desk Scripts tab is now an `ExtraDestination` in the sidebar.
- Slice 9c (merged 93ef45b): "Brain updates" (active versions with roll back, candidate cards with gate chips, eval report lines, +/- diff, Approve / Reject, Run eval gates / Judge / Edit prompt, stage history) restyled with the kit; it sits at the bottom of the Ask chat column. Not in a screenshot yet (synthetic state has no candidates).

### QA pass (docs/qa/desk-qa-2026-12-25.md, commit 49647e6)
- Debug strings gone from day-to-day screens: Ask steps read "Set a reminder · done" / "Move to a new time · waiting for your OK"; raw step ids, tool names, `args …`, sources and risk codes sit behind a per-run **Details** disclosure. Untrusted provenance shows only as a "from a notification / note / scan" chip. Approval cards use the plain action name, the reason, an expiry like "Sun 27 Dec 14:10" and field names like "Scheduled:" in the before/after diff.
- Reflex status (τ) and "Retrain" moved to **Settings → Developer** (with semantic-search status). Vault shows only "Searching by meaning too" / "Keyword search".
- Dues: `HumanFormat.due` shows "16:00", "tomorrow 10:00", "Sat 26 Dec 10:00"; date-only dues (stored 23:59 IST) show "today" / "tomorrow" / "Fri 27 Dec" and are not overdue until the day ends.
- Now: hero + at most 6 more rows, then "+N more in Inbox" (UI cap until the ranked `nowItems` field lands in state).
- Plan: already auto-scrolls to now − 90 min and draws the now-line; Not-today is capped at 10 with "Show all N"; energy label explains the 1–5 scale.
- Model-not-running and failure messages rewritten in plain words (`AskMessages`; tests reference the constants).

### Polish round (after merging main 307eeb5, Slice 7b Desk sync)
- **Sync** is a sidebar `ExtraDestination` ("Desk" group, link icon). `SyncPanel` is now a thin wrapper over a stateless `SyncScreen(state, nowMs, SyncActions)`: a status chip ("Listening" / "Off"), a Listener card (interface chips, port field, Apply / Turn off), a Pair card (pairing code + QR, copy / cancel, "Pair with code" field with an inline Pair button), paired-device cards (last-sync chip, Sync now / Unpair, session counts) and held/conflict rows (kind chip, Retry / Dismiss). Same service calls. Screenshot `sync-*.png` uses synthetic state.
- Ask: chat column gets extra bottom padding and the composer has top spacing, so the floating ask bar no longer covers "Brain updates". The approval diff maps field keys to labels ("Scheduled", "Due", "Title", "Priority", "Status", …) and rewrites ISO / epoch times with `HumanFormat` (`HumanFormat.diffLine`).
- Plan: timeline blocks have a minimum height of one control (34 dp), so 15-minute blocks show title + time on one line, vertically centred. The now-line is drawn before the blocks, so blocks paint over it and only the "14:10" pill in the gutter stays on top.
- Item rows: at most 3 chips (external / queued flags first, then area, priority, then estimate or project); the "Task" kind chip is gone (other kinds still show). Due stays as the trailing label.
- `readableWidth()` now comes before `fillMaxSize()` in Vault, Scripts, Settings, Inbox and Sync, so the content width cap applies.
- Theme override is persisted: `DeskSettings.theme` (`system` / `light` / `dark`, validated) in `desk-settings.json`; `VaultFlowApp(initialTheme, onThemeChange)`; Desk reads/saves it through `DeskController.theme()` / `saveTheme()`.
- Voice: `MicButton` is a round icon button (accent soft / danger while recording); `VoiceStrip` uses chips, a segmented level meter, Segmented route picker ("Save as capture" / "Ask VaultFlow"), kit buttons and key hints; `VoicePanel` is three kit cards (Speech model with a Verified chip, Microphone with Hold/Click segmented, Spoken replies with On/Off, rate stepper, voice picker, Test voice).
### Integration on main c72bcd6 (H1, H2, rules, UX fixes)
- H1: the lock screen replaces the whole shell while locked (inside `VfTheme`); Lock is a ghost button in the top bar; Security is a sidebar destination; `LocalSensitiveOpenGate` wraps the app and the row Edit button calls `gate.requestOpen(item.sensitivity)`; non-normal items get a sensitivity chip (counts toward the 3-chip cap, after safety flags).
- H2: Health is a Library nav item shown only when `guardian.available`, badged with open incidents; safe mode switches to it and shows a "Safe mode" chip in the top bar. Warnings render as kit `Banner`s with Trust clock / Fix / Accept / Discard; `H2Banners` (dead-letter Retry, quarantine Accept / Discard) sit above every tab except Health. `GuardianTab` is rebuilt with the kit (run buttons + health chip, incidents with Fix, component lights card, probe chips); labels and intents unchanged. Screenshot `health-*.png`.
- Rules (Slice 10 engine) is a sidebar destination wrapping `RulesPanel`, not yet restyled.
- UX: Now renders the runtime's ranked, capped `nowItems` and "+N more in Inbox" from `nowMoreCount`; the Morning Pack card labels `PLAN_TODAY` "Today's plan". `CaptureResult.dueRolledForward` is not surfaced in UI state, so no hint yet.
## Design system (`shared/src/commonMain/kotlin/com/vaultflow/shared/ui/theme/`)
- `VfTokens.kt`: `VfColors` (light + true dark #0F1013, never pure black): bg / chrome / surface / raised / sunken / hover, border / borderStrong, text / muted / faint, one accent (indigo), semantic success / warning / danger / info, and **ai** (violet) used only for brain/companion content. `VfSpace` (4-pt), `VfSize` (touch 48, control 34, sidebar, gutter…), `VfRadius`, `VfMotion` (120/180/220 ms tweens, springs for list placement and expand).
- `VfTheme.kt`: `VfTheme(mode, nowMs)`; `ThemeMode.SYSTEM|LIGHT|DARK`; `Vf.colors`, `Vf.type`; `LocalVfNowMs`. Also maps tokens onto `MaterialTheme` so leftover Material components (menus, snackbars) match.
- Type scale: display 26/32, headline 20/26, title 16/22, subtitle 14/20, body 14/20, bodySmall 13/18, label 12/16, overline 11/14, caption 11/14, mono 12/16, `time` with tabular figures (`tnum`).
- `VfIcons.kt`: ~40 line icons drawn as `ImageVector`s in code (material-icons is not on the classpath; no icon fonts or downloads).

## Component kit (`shared/.../ui/kit/`)
`AppScaffold` (sidebar: icons, labels, counts, Ctrl 1–9 hints on hover, groups, status dot; Ctrl/Cmd+1..9 wired), `VfTopBar`, `CommandEntry` (Ctrl K), `SectionHeader`, `ListRow` (leading check, title, meta chips, trailing time, hover actions), `VfChip` + `Tone`, `KeyHint`, `VfButton` (primary/secondary/ghost/danger/ai, focus ring, hover), `VfIconButton`, `VfTextField`, `Segmented`, `VfCheck`, `VfSurface`/`VfCard`, `EmptyState` (vector-only illustration), `InlineCapture` (button text stays **"Add"** for the phone harness), `TimelineBlock` (accent bar, hatched fixed events, lock, done), `ProgressRing`, `ChatBubble`, `DiffBlock` (before/after), `VfToast` + `VfSnackbarHost` (Undo), `Banner`, `ConfirmStrip`, `Skeleton`/`SkeletonRows`, `Modifier.vfFocusRing()`.

Accessibility: icon buttons and checks carry `contentDescription`; tab rows set `selected`; toasts are polite live regions; every clickable has a 2 dp focus ring for keyboard users; `VfButton(touch = true)` gives 48 dp targets (phone pass pending).

## How other branches adopt the kit
1. Wrap nothing: `VaultFlowApp` already applies `VfTheme`. Inside, use `Vf.colors.*`, `Vf.type.*`, `VfSpace.*`, `VfRadius.*` — never hex colours or raw dp.
2. **New Desk screen** (sync, guardian, brain tools…): pass an `ExtraDestination(NavItem(id, "Sync", VfIcons.Link, group = "Desk"), title, subtitle) { MyScreen() }` in `extraDestinations` from `DeskApp.kt`. It appears in the sidebar with a Ctrl+N shortcut; no change to `VaultFlowTab` or the runtime.
3. **New shared screen**: keep it in its own file, build it from `VfCard`, `SectionHeader`, `ListRow`, `VfButton`, `Banner`, `EmptyState`. Cards for guardian/warnings: `Banner(text, tone = Tone.WARNING, title = …) { VfButton("Fix", …) }`.
4. App lock screen: render it outside `VaultFlowApp` inside `VfTheme { … }` and use `VfSurface(raised = true)` + `VfTextField` + `VfButton(kind = PRIMARY)`.
5. Phone connectors settings: add rows to `SettingsScreen.kt` using its `SettingRow` pattern, or an `ExtraDestination` with `showCapture = false`.
6. Widgets (Glance) cannot use Compose UI components; copy colour values from `VfPalette` only.

## Known gaps (honest)
- Not restyled: tray menu (OS-native), focus overlay window, H1 lock screen / Security panel and Rules panel (stock Material on kit colours). Voice has no screenshot (needs a live `DeskVoice`).
- Goal progress = share of projects with zero open tasks, so most goals show 0% until a project is cleared; it is honest but not motivating.
- Theme persistence is Desk-only; the phone still starts on System each launch.
- Item rows with chips are about 64 px (title line + chip line), not the 48 px target: chips stay on their own line for readability.
- Phone: no bottom nav / swipe actions / phone screenshots yet (paused). `scripts/phone-screenshots.ps1` not written.
- `VfTextField` uses the value-based `BasicTextField` (deprecated; suppressed) because all UI state is plain `String`.

## Futuristic pass (2026-12-25)
Owner ask: "futuristic, cutting-edge, but minimal", no new features. UI-only; no domain, event, runtime or DB changes.

**Tokens / theme**
- Dark-first: `DeskSettings.theme` default is now `THEME_DEFAULT = "dark"` (invalid values fall back to dark); a saved `system`/`light`/`dark` still wins. `VfTheme` / `VaultFlowApp` default to `ThemeMode.DARK`; the command bar and lock screen follow the saved Desk theme (`deskThemeMode`).
- Dark palette: base `#07080C`; glass surfaces are white at 4–7 % alpha (`surface`, `raised`, `sunken`), hairlines white at 9 % / 16 %; text `#EDEEF3`, muted `#A3A8B7` (≈ 8:1 on the base), faint `#7D8393` (≈ 5:1, captions only). New tokens: `solid` (opaque popovers, toasts, Material surfaces), `gradA`/`gradB` (violet `#8B5CF6` → cyan `#22D3EE`), `highlight` (glass top edge), `auroraA`/`auroraB`.
- `Vf.gradient` / `Vf.gradientH` brushes. Radii l 14, xl 20. Sidebar 208 dp.
- Type: display 30 sp Bold −0.035 em; headline 21; overline 10.5 sp SemiBold +0.16 em tracking (uppercase micro-labels); `mono` and `time` use the platform monospace family + `tnum` for every time, count and duration. System fonts only.

**Kit**
- `Modifier.aurora()`: two static, very low-alpha radial glows behind the content area (no animation). `Modifier.glassBorder()`: hairline whose top edge is brighter (inner highlight, no shadows on dark). `Modifier.gradientBorder()`. `GlowDot` (status lights).
- `VfButton(PRIMARY)`: gradient fill + soft violet glow on hover/press. Text fields: gradient focus border instead of a flat ring.
- Sidebar: glass active row with a short gradient pill on the left edge, mono count badges, live dot + "Encrypted · on-device".
- `ListRow`, `ChatBubble`, `DiffBlock`, `CommandEntry`, `VfCard` use glass + highlight hairline. `DiffBlock` rows: mono text, faint tint and a 2 dp red/green left hairline.
- `TimelineBlock`: opaque base (grid never shows through) + glass fill washed with the block colour, coloured left edge; selected = gradient border.
- `Skeleton`: sweeping shimmer band. `EmptyState`: minimal line-art (thin ring + gradient arc around a line glyph) + one line of copy. `ProgressRing` draws the gradient when no colour is passed. Chips are pills.

**Screens**
- Now hero: gradient hairline card, gradient "NEXT ACTION" micro-label, large mono countdown (`DUE IN 2h 50m` / `OVERDUE BY …`, estimate when undated) and a day-progress ring (done / total of today's Now items). Max 3 chips.
- Plan: gradient time pill + pulsing gradient dot + glowing gradient now-line (under blocks so it never strikes through block text), mono hour labels, half-hour lines at half the hairline alpha.
- Ask: floating command-palette composer with a pooled violet/cyan glow, `Enter` key hint and a gradient "Ask" button; replies are glass cards; skeleton shimmer only while running; approval diff in mono with red/green hairlines.
- Command bar (Ctrl K): opaque glass panel with aurora and highlight hairline, 17 sp input, key-hint rows.
- Health: glowing status dots; incident card with a red hairline border and a red glow dot; incident meta in mono.

**Motion**: hover/selection 120–180 ms (`VfMotion`), primary glow on hover, shimmer while loading, one slow 1.6 s now-dot pulse. There is no reduce-motion setting in the codebase yet, so nothing to respect; the aurora is static.

**Gaps (honest)**: vault search results can show more than 3 chips (item chips + match-reason chips, kept because they explain the match); the command bar window is square (undecorated, not transparent) so its border is square; the light theme got the same structure but is not "futuristic" (dark is the default); phone screens only inherit token changes (not separately reviewed on device).

Renders: `docs/ui/desk/*-dark.png` and `*-light.png` (13 screens each, UI selftest).

## Overnight revamp (2026-12-25): phone layout, minimal pass, widgets, Telugu/Hindi

Phone and Desk share one UI. `VaultFlowApp` measures its width and below 600 dp switches to the
compact (phone) layout through `LocalVfCompact` / `Vf.compact`. On phone that means a bottom nav with
four tabs plus More, a big title bar, the capture bar docked above the nav where the thumb reaches,
and single-column screens.

| Scope bullet | Files | Tests / evidence | Status |
|---|---|---|---|
| Phone layout: bottom nav (Now/Plan/Inbox/Ask + More sheet), docked capture ("Add" kept), compact top bar, safe-drawing insets | `ui/kit/VfLayout.kt` (`CompactScaffold`, `SplitPane`), `ui/VaultFlowApp.kt`, `ui/theme/VfTheme.kt` | `docs/ui/phone/*.png` (412×915 dp @2×), UI selftest `phone-*` PASS | DONE (desktop render); DEVICE-PENDING on phone |
| Phone screens: Plan inspector stacks only when needed + compact toolbar; Goals/Night split into a segmented Habits/Goals and Briefing/Run view; Ask brain rail hidden; Settings hides Desk keyboard row; approval card expiry moves to caption | `PlanTab.kt`, `GoalsTab.kt`, `NightTab.kt`, `AskTab.kt`, `SettingsScreen.kt` | phone renders | DONE |
| Dark by default on Android (window theme) | `androidCore/AndroidManifest.xml` | `:androidCore:lintDebug` | DONE |
| Minimal Now (Desk + phone): hero + Today strip + up to 5 next + "+N more in Inbox"; Morning briefing collapsed; one primary action ("Open plan" removed from the hero); at most 2 chips per row | `NowTab.kt`, `MorningPackCard.kt` (`collapsible`), `TaskEditor.kt` (`MAX_ROW_CHIPS = 2`) | desk + phone renders | DONE |
| Widget state mapping (pure, shared) | `ui/widget/WidgetSnapshot.kt` | `WidgetSnapshotTest` (7 cases) | DONE |
| NextAction widget (title, due countdown, Done, Snooze 10m when a reminder exists) | `androidCore/.../HomeWidgets.kt`, `res/xml/next_action_widget_info.xml` | Done → `runtime.setTaskDone` (TaskDone event); Snooze → `ReminderEngine.snooze10m` (ReminderScheduled event); harness 5b | DEVICE-PENDING |
| DayRing widget (ring, next block, free time left) | `HomeWidgets.kt`, `day_ring_widget_info.xml` | mapping tests (progress, free minutes) | DEVICE-PENDING |
| Agenda 4×2 widget (next 4 rows with times, tap opens app) | `HomeWidgets.kt`, `agenda_widget_info.xml` | mapping tests (agenda, fallback to timed tasks) | DEVICE-PENDING |
| Capture widget restyle (dark glass, accent pill, label "+ Capture" kept) | `CaptureWidget.kt` | harness step 5 (existing) | DEVICE-PENDING |
| Capture widget voice entry | — | — | NOT DONE: there is no on-device speech-to-text yet, and handing off to a system recogniser would break the no-outbound-intent rule. Needs the voice slice (Moonshine/whisper.cpp). |
| Widget refresh | `WidgetRefresher` (re-renders when the snapshot key changes, 5-min tick only while the process lives and only if a widget is placed; 30-min `updatePeriodMillis`) + 1 line in `VaultFlowApplication` | compile + lint | DONE |
| Phone harness widget checks | `scripts/phone-test.ps1` step 5b (Done → title gone from the home screen; Snooze → a reminder about 10 min out in the DB dump; MANUAL if the widget isn't placed) | — | DEVICE-PENDING |
| Telugu / Devanagari on Desk | `UiSelfTest` `lang-te` / `lang-hi` (Desk 1280×800 + phone) | `docs/ui/desk/lang-*-dark.png`, `docs/ui/phone/lang-*-dark.png`: glyphs render correctly through the system fallback (Nirmala UI); no font download | DONE |

Known gaps: widget rendering and the Glance actions are compiled and linted but not yet run on a
phone. The DayRing ring is a bitmap because Glance has no arc primitive. Swipe-to-done wasn't added
because it isn't cheap with the current card list.
