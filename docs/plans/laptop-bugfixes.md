# Lane: laptop-bugfixes (2026-12-26)

Three bugs seen on the owner's laptop today. Small, surgical fixes; no redesign.

## 1. "Remove test data" missed harness strings
- Left behind: `vf survival check in 5 minutes`, `vf doze check in 2 minutes` (titles `vf survival check`,
  `vf doze check`). Both were typed by older `scripts/phone-test.ps1` versions (`f285fca`, `39856c0`) and sit in
  vaults synced from the phone.
- `TestDataDetector.EXACT_TEXTS` now lists every harness capture literal in `scripts/**/*.ps1`, the Desk
  `*SelfTest*.kt` files and the Guardian probe, the strings older harness versions typed, and the titles those
  captures leave once the date words are parsed out. New placeholder `{nnnn}` = exactly 4 digits
  (`scripts/qa/emulator-desk-sync.ps1`: `vf emu sync p2d <1000-9999>`).
- Still whole-string only (trimmed, case-insensitive). `vf test` on its own stays owner text.
- `TestDataHarnessSyncTest` (desktopTest) scans the scripts (`Submit-CaptureText`, `Text =`, `$...Title =`) and every
  harness-prefixed literal (`vf `, `guardian selftest`, `guardian probe`, `h1 selftest`, `note: vf`) in selftest / debug /
  androidTest sources; a new literal fails the test until it is added to the detector or to `NOT_ITEMS` with a reason.

## 2. Stale "Not today" list
- Cause: `PlanView.notToday` was read straight from `plan_days.not_today`, the list stored by the LAST plan proposal.
  Items deleted / done since then stayed listed until a proposal rewrote it.
- Fix: `DayPlanService.view()` drops every entry that is no longer plannable (same rule as `computeProposal`: open
  task, or active habit not done today). The runtime refresh checks `notTodayIsStale()` and, when true, re-plans once
  with the new trigger `items_changed` (single-flight), so the stored list is rewritten as well, whatever path deleted
  the item (Remove test data, approved archive, synced delete, done).

## 3. Empty vault on a failed open
- Cause: a failed DB open set only `dbError` + a warning card; the next refresh replaced the warnings with the (empty)
  DB list, and the UI rendered an empty Inbox / Focus 0m. No log line.
- Fix (runtime): a failed open logs `VF_APP vault_open_failed code=<ExceptionClass> attempt=<n>` (no message, no path)
  and is retried once automatically after 1.5 s (e.g. the previous process still holds the profile/DB lock). Only after
  the retry fails: `DbState.Failed`, `uiState.vaultError = <class>`, the card, and `awaitReady()` fails fast (QA-05).
  `retryVaultOpen()` (intent `RetryVaultOpen`) opens again with a fresh ready-deferred; `awaitOpened()` waits across
  a Retry and never throws (Desk reminders/sensors/sync/guardian-start, phone wiring use it after a failure).
- Fix (UI): `VaultGateScreen` replaces the whole app while `vaultOpening` ("Opening your data…") or `vaultError`
  ("Couldn't open your data" · body · Retry). Onboarding decides "show setup" only after `dbState` is `Ready`.
- Strings: `VAULT_OPENING`, `VAULT_FAILED_TITLE`, `VAULT_FAILED_BODY`, `VAULT_RETRY` (EN/TE/HI).

## Tests
- `TestDataHarnessSyncTest` (3 tests), `DataToolsTest` (unchanged, still green).
- `LaptopBugfixesE2ETest`: overflow → Remove test data → state + stored list exclude deleted ids (auto + manual
  Re-plan), done task leaves Not today; open fails once → auto retry → data; open fails twice → FAILED gate, card kept
  across a refresh, onboarding not loaded/visible → Retry intent → data, then setup.
- UI selftest shots: `vault-failed`, `vault-opening` (Desk + `phone-` prefix, dark + light).
