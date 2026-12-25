# UI language switch: Telugu / Hindi chrome

Product review 2026-12-26, build #3 (`docs/review/product-review-2026-12-26.md` §3 and the tone guide in §5).

> **Review needed.** The Telugu and Hindi strings are **machine-drafted**. A native speaker must read them once
> before they ship (the owner, or someone they trust). Wording, politeness level (మీరు / आप) and the choice of
> English loanwords (టాస్క్, ఫోకస్, ప్లాన్) are first drafts. Known open points: Hindi "yesterday" is drafted as
> "बीता कल" so it does not clash with "कल" (tomorrow), and "I'm stuck" is drafted as "help needed"
> (సహాయం కావాలి / मदद चाहिए) to avoid gendered verb forms.

## What it does
- Settings → Language (English / తెలుగు / हिन्दी), and step 1 of the 3-minute setup, set the UI language.
- The choice is the onboarding profile field `language`, written as ONE `profile.set` event (actor USER, caps USER)
  through `OnboardingService.setLanguage`. It is Undoable (per-field before/after), so the existing `Command.Undo`
  path restores the previous language. Same language again writes nothing. It syncs like the rest of the profile.
- Only chrome is translated. Task titles, notes, goal names and every other piece of user data are shown exactly
  as typed. Digits stay Latin; times stay `10:00` / `4:00 PM`.

## Where
| Piece | File |
|---|---|
| `UiLang` (EN / TE / HI), `S` string ids with EN / TE / HI text, `VfStrings.get` (English fallback, `{0}` args), weekday / month names | `shared/.../ui/i18n/VfStrings.kt` (pure Kotlin, commonMain, no dependency) |
| `LocalUiLang` CompositionLocal + `tr()` | `shared/.../ui/i18n/LocalUiLang.kt` |
| Language from the profile into UI state (`VaultFlowUiState.language`) | `store/VaultFlowRuntime.kt` (`refreshStateOnce`, `setLanguage`) |
| `VaultFlowIntent.SetLanguage` → runtime | `ui/VaultFlowModels.kt`, `ui/VaultFlowIntentHandler.kt` |
| Provider (+ no letter-spacing on Indic overlines) | `ui/VaultFlowApp.kt`; onboarding follows the draft language at once (`OnboardingScreen.kt`) |
| Friendly dates per language (Today / Tomorrow / Yesterday, weekdays, months, Overdue) | `ui/HumanFormat.kt` (`lang` parameter, default English) |

Translated (about 130 ids): sidebar / bottom nav (Now, Plan, Inbox, Ask, Life, Vault, More, Settings; also Goals,
Night, System), screen titles and subtitles, Now hero and guide buttons (Start, Done, Snooze, Move to tomorrow,
Break, I'm stuck, Close the day), capture placeholder + Add + snackbar Undo, Plan headers and buttons, Inbox empty
state and groups, Ask placeholder + Approve / Edit / Reject, phone reminder notification (title, Done / Snooze 10m /
Reschedule) and Desk reminder notices, Settings language / appearance / setup rows, onboarding step titles and
buttons. Everything else stays English for now (chips like "High priority", Vault, Night, Life screens, Desk panels).

Phone notifications use the profile language once the vault is unlocked; a direct-boot (locked) fire stays English.

## Tests
- `StringsCompletenessTest` (commonTest): every id has English; every id has Telugu in Telugu script and Hindi in
  Devanagari; no ASCII words outside an allowlist (VaultFlow, OK, AI, YouTube); placeholders match; switching the
  language changes the nav labels; unknown codes fall back to English.
- `HumanFormatI18nTest`: `te` → "రేపు 10:00", "గడువు దాటింది"; `hi` → "कल 10:00"; long dates and plan days.
- `UiLanguageSwitchTest`: intent → one `profile.set` (language only) → UI state → Telugu labels → undo → English.
- Desk `--selftest --phase ui`: `lang-te` / `lang-hi` render Now with the chrome in that language at Desk
  (1280×800) and phone (412×915 dp) size, plus `lang-te-settings` (phone). `lang-*-chrome` checks the nav labels
  contain Telugu (U+0C00–U+0C7F) / Devanagari (U+0900–U+097F) code points. Fonts: system fallback (Nirmala UI on
  Windows), checked by eye in `docs/ui/desk/lang-*.png` and `docs/ui/phone/lang-*.png`; no font is bundled.
- Phone rendering on a device: DEVICE-PENDING.
