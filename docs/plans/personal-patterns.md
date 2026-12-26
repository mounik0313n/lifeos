# Personal patterns + call-log / mail metadata (2026-12-26)

Owner decisions (2026-12-26): patterns stay inside the app, on device; read the call log on the phone (metadata only);
email = notification metadata only (no Gmail API), never subject/body in storage or any planner context; skip `READ_SMS`;
CORE keeps no `INTERNET`.

## What it does
- **Call log** (`androidCore/CallLogConnector.kt`, hourly via `ConnectorWorker`): direction, start, duration and
  `contact_key = SHA-256("call|" + device salt + normalised number)` (32 hex). The number and cached name are never read
  into a signal. Signals `call.log` go to the hot tier (30 days) through `ConnectorService.ingest`, caps `CALLLOG`
  (untrusted). `people.last_contact` is **not** updated: no existing command does that (skipped as instructed).
- **Mail metadata** (`SignalListener` → `ConnectorService.onNotification`): a notification from a known mail app
  (`MailNotificationMeta.APPS`) becomes `email.received{hour_bucket (IST), app, count=1}`. Title/text are never read;
  group summaries are skipped. Caps `NOTIF:<pkg>`.
- **Patterns engine** (`shared/patterns/`, pure, deterministic, no LLM): `PatternFeatureReader` builds one
  `DayFeatures` row per IST day from read models + hot-tier signals (CoachEngine day, fixed events, WorkSensor focus by
  hour, late screen 23:00–03:00, calls, mail, spend, food, check-ins). `PatternsEngine.analyze` runs 12 fixed two-group
  tests over the last 28 days. Gates: ≥ 14 data days, ≥ 5 days per group, effect size (Cohen's d / h, capped 3) ≥ 0.5
  **and** a practical floor (e.g. 20 min sleep, 25 % workout rate). Strong = effect ≥ 0.8. No significance test.
- **Insight** = template sentence (EN/TE/HI in `VfStrings.kt`) + "Based on N days" + strength + optional suggestion.
  Accept → `GoalsCommand.CreateHabit` (Undoable `habit.created`) or an ideal-week slot (`slot.template.added`).
  Hide → existing `LifeCommand.DismissCard("pattern:<id>")`.
- **UI**: Dashboard "Patterns" card, ≤ 3 insights; before 14 days one line "Learning your patterns · N of 14 days".
- **Guide**: `GuidePatternsPort` appends the top visible insight to the primary action's `why` only when relevant
  (focus peak → task/block/slot during the window; late screen → shutdown/rest after 21:00; steps/mood → break).
  It never re-ranks.

## Scope table
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Call-log connector, hashed contact key, onboarding + Settings rows | `CallLogConnector.kt`, `ConnectorHub.kt`, `ConnectorWorker.kt`, `ConnectorPermissions.kt`, `OnboardingPermissions.kt`, manifest + `permission-allowlist.txt`, `AuditChecks.kt`, `CommsSignals.kt`, `SignalMinimizer.kt` | `PatternsFlowE2ETest.callLogMapperHashesNumbers`, `verifyCoreManifestPermissionsDebug` | DONE (host); reading the real call log DEVICE-PENDING |
| Mail notification metadata, text dropped | `CommsSignals.kt`, `ConnectorService.kt`, `UpiParser.kt`, `SignalListener.kt` | `PatternsFlowE2ETest.emailMetadataDropsTitleAndText` | DONE (host); real listener DEVICE-PENDING |
| Patterns engine (12 tests, gating, effect size) | `patterns/PatternFeatures.kt`, `PatternsEngine.kt`, `PatternsService.kt` | `PatternsEngineTest` (14 tests: positive, null, flat, min-sample, group-of-4, empty days, determinism) | DONE |
| Insights in EN/TE/HI, honest, no medical advice | `ui/i18n/VfStrings.kt` (48 `PAT_*` ids) | `everyFindingRendersInAllThreeLanguages`, `noSentenceGivesMedicalAdvice`, `StringsCompletenessTest` | DONE (translations machine-drafted) |
| Accept → habit/slot, Hide → card dismiss | `PatternsService.kt` | `PatternsFlowE2ETest.syntheticWeeksBecomeInsightsAndAcceptingCreatesAHabit` | DONE |
| Dashboard section + learning line | `ui/PatternsSection.kt`, `ui/DashboardScreen.kt`, `desk/LifeUiPreview.kt` | `beforeFourteenDaysTheDashboardSaysLearning`, Desk `--phase ui --only dashboard` | DONE |
| Guide `why` from top insight | `guide/GuideModels.kt`, `GuideSnapshotReader.kt`, `NextBestAction.kt`, `life/LifeGuidePorts.kt` | `guideWhyIsAppendedOnlyForMatchingKind`, E2E guide hint, `GuideEngineTest` | DONE |
| Desk: same engine + WorkSensor timeline, selftest | `desk/PatternsSelfTest.kt`, `DeskSelfTest.kt` (`patterns` = **117**), `WorkBucketing.recordCommand` | `DESK_SELFTEST_PATTERNS=PASS` | DONE |
| Phone harness | — | — | DEVICE-PENDING (no adb in this pass) |

## Honest limits
- Gmail can re-post a notification for the same mail (new key), so mail counts can be high. Counts are a rough
  "how busy was the inbox" signal, not an exact number.
- `health.daily` sleep is taken as the night that ended that morning.
- Two-group effect sizes on ≤ 28 days are correlations, not causes; the sentences say "after" / "on days with", never "because".
- No new event types, no migration (signals table, `life_cards` dismiss, existing habit/slot commands).
