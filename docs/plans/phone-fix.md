# Phone fix lane (2026-12-26)

Owner-approved fixes after the first real-phone run (OnePlus, Android 17, 360 dp wide at density 480).

## 1. FLAG_SECURE in debug builds
- `SecureWindow.apply(activity)` sets `FLAG_SECURE` only when the installed package is NOT debuggable
  (`ApplicationInfo.FLAG_DEBUGGABLE`, true only for debug builds). No BuildConfig switch, no Gradle change.
- Used by MainActivity, PairActivity and RescheduleActivity (the only CORE activities that showed vault content).
- Release behaviour is unchanged. ARCHITECTURE §19 owner-decision line.

## 2. Overnight day review on its own
- `NightReviewWorker`: unique periodic WorkManager job `vf-night-review` (30 min, KEEP), scheduled from
  `PhoneComposition.start()` next to the Guardian worker.
- Calls `VaultFlowRuntime.nightReviewTick()` → `DayReviewService.autoTick(now)`:
  - inside 23:30–05:00: review `NightWindow.nightDay(now)` and draft tomorrow, trigger `night_auto`;
  - outside it: the existing 04:00 `catchUp`.
- Idempotent: a stored review is reused; one night draft per day (`nightdraft:<day>`); only a day the owner used
  (plan blocks, done tasks, habits or check-ins) gets an automatic review (same rule as the catch-up).
- Test: `DayReviewE2ETest.overnightTickReviewsTonightInTheWindowOnceAndSkipsUnusedDays`.

## 3. Time rules fire on time
- `RulesEngine.nextTimeTriggerAt(now)`: earliest active `AtTime` rule of this device strictly after `now`
  (today if still ahead and not fired today, else tomorrow). Pure read.
- `RuleTimeAlarm` arms one wake-up (`setExactAndAllowWhileIdle` when `canScheduleExactAlarms()`, else
  `setAndAllowWhileIdle`) with a fixed request code (idempotent). `RuleTimeReceiver` (not exported) runs
  `PhoneComposition.ruleTimeTick()` = `onTimeTick()` + re-arm.
- Re-armed: after every evaluation (receiver and the 15-min Guardian tick), after a Rules screen change, at app start
  (which also runs after boot / package replaced / user unlocked through `SystemEventsReceiver`).
- Budget, quiet hours, cooldowns, grace window are unchanged (the engine's own).
- Test: `RulesAndActivityTest.timeRuleNextWakeUpIsItsOwnTimeAndMovesToTomorrowAfterFiring`.

## 4. Real-device visual pass
- Screens captured with `adb exec-out screencap` into the session scratchpad only (owner data, never in the repo).
- Fixes from the pass are in the CHANGELOG entry.
