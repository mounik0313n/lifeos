# Slice 10 (shared + Desk): rules engine, nudge budget, Desk drift nudges, UPI parser with OTP drop

Re-scoped on 2026-12-25 (phone disconnected): the platform-independent parts of Slice 10 are built and
wired on Desk. **No Android components in this commit** (no widgets, tiles, AssistantService,
NotificationListener, Android voice). They come in the phone half of Slice 10.

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Rules engine §10: Rule {trigger signal/time/place, safe Expr, action, cooldown} | `shared/.../rules/Rules.kt`, `rules/RulesEngine.kt` | `ConnectorsFlowE2ETest`, `ConnectorMinimizationTest.exprIsTotalAndFailsClosed` | DONE (place trigger: contract only, no producer → PARTIAL) |
| Actions through Gates (rules are actor `rule:<id>`) | `RulesEngine.runTool` → `ToolCommandBuilder` → `CapabilityPolicy` → Allow/Ask(action_queue)/Deny(action.rejected) | `ConnectorsFlowE2ETest.ruleToolActionsGoThroughTheBrainGates` | DONE |
| Nudge budget 3/day (shared with drift), quiet 22:30–06:30 IST, per-rule "stop suggesting", cooldown | `RulesEngine` (`local_nudges`, `local_nudge_mutes`, `local_rule_state`) | `cooldownBudgetQuietHoursAndMute`, `budgetIsSharedWithTheDeskDriftNudge`, `DeskDriftRulesE2ETest` | DONE |
| 3–5 default rules | `DefaultRules.all()`: desk_drift, upi_large_debit, low_battery_deep_work, storage_low, evening_spend_review | E2E tests above | DONE (phone-signal rules have no producer on Desk until the phone half) |
| Wired to the SignalBus | `connectors/Connector.kt` `SignalBus`; `RulesEngine.attach(bus, scope)`; Desk `DeskController` owns bus + engine | `DeskDriftRulesE2ETest` (attach + bus) | DONE |
| Desk drift §17 → budgeted nudge = tray notice + card | `engines/WorkDrift.kt` `DriftNudgeEngine.detect`; `engines/WorkSensorRunner.kt` (rules mode publishes bus-only `work.drift`); `desk/DeskController.kt` (sink → `DeskNotice` NUDGE tray); cards in device-local `local_rule_nudges` | `DeskDriftRulesE2ETest` (4 tests) | DONE |
| UPI/bank parser + OTP/PIN drop before storage (pure) | `connectors/UpiParser.kt`, `connectors/SignalMinimizer.kt` | `UpiParserTest` (38 synthetic cases, 9 OTP/PIN/CVV/password drops) | DONE |
| Connector interface + minimisation | `connectors/Connector.kt`, `SignalMinimizer.kt`, `ConnectorService.kt` (ingest → `signal.recorded` + `ledger.recorded`) | `ConnectorMinimizationTest`, `ConnectorsFlowE2ETest.otpNotificationStoresNothingButADropCount` | DONE in shared; Android producers DEVICE-PENDING (allowlisted in `wiring-allowlist.txt`) |
| Ledger read model (synced, event-sourced) | `events/LedgerEventPayload.kt`, `store/LedgerCommand.kt`, `store/LedgerProjector.kt`, `Connectors.sq`, `12.sqm` (schema v13; numbers 10 = sync and 11 = H2 must merge first, because SQLDelight's verifyMigration rejects gaps: `Expected migration N, got 12`) | `LedgerProjectionPropertyTest` (1000 cases: live == in-order == shuffled == rebuild), `DesktopDbMigrationTest` v12→v13 | DONE |
| Desk Settings → Rules section | `desk/RulesPanel.kt`, `DeskApp.kt` tab "Settings · Rules" | manual (UI) | DONE (not screenshot-verified by me) |
| Desk selftest | `desk/RulesSelfTest.kt`, `DeskSelfTest.kt` `--phase rules` | `DESK_SELFTEST_RULES=PASS` line | DONE (lead to run) |

## Decisions
- Drift detection stays in `DriftRule` (block + project/focus, trailing window, per-app mutes, threshold);
  in rules mode `DriftNudgeEngine.detect` skips budget/quiet/cooldown and records nothing. The rules
  engine is the single authority for budget, quiet hours, cooldown, rule mute and the nudge.
- `work.drift` is a bus-only signal (derived from already-recorded `work.activity` signals), caps `SENSOR:desk.work`. Not stored.
- Nudges, mutes, cooldowns and nudge cards are device-local UX state (`local_*`), never events, never synced.
  "Card" for a nudge = a `local_rule_nudges` row shown in Settings → Rules, not a synced `cards` row.
- The drift rule has no tool action (a nudge changes no state), so its "gate" is condition/mute/cooldown/quiet/budget;
  rules WITH tools (evening review) go through the real brain gates.

## Device / lead steps
- `.\gradlew.bat :desk:run --args="--selftest --profile <temp> --phase rules"` → expect `DESK_SELFTEST_RULES=PASS`.
- Real Desk: plan a block on a task that has a project, watch YouTube in a browser for 10 min → tray notice "Back to: …" + card in Settings · Rules; toggle the rule off → no more drift nudges.

## Gaps (honest)
- Android: NotificationListener, usage/calendar/battery/health connectors, widgets, focus tile, assistant, phone voice — not in this commit (re-scope).
  Parked shared phone pieces (PhoneVoiceController, WidgetStateReader, Connectors/Voice composables) were removed from this commit and must be redone in the phone half.
- Place trigger has no producer.
- Rule-created reminders would not be armed (no default rule creates one).
- Settings · Rules UI not visually verified.
