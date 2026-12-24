# VaultFlow — Review Checklist

Use this checklist twice per slice in `/build`:
1. After writing the implementation plan (before asking for approval).
2. Before marking the slice done.

## Every plan & every finished slice
- Stable versions only; list new deps + their verification entries.
- `commonMain`: no `java.*`, `android.*`, JVM-only libs.
- Existing guards still pass (no `INTERNET` / outbound intents / backup in CORE).
- All state via `EventStore.append()`; every `Event` has `inverse()`.
- UTC ms storage; `Asia/Kolkata` only in scheduling/display; `kotlinx-datetime`.
- Debug builds only. Synthetic test data only.
- `./gradlew check` green; warnings are errors.
- Every DONE WHEN item tested; manual/phone steps given to owner exactly.

## Slice 2 traps
- UUIDv7 in `commonMain` (no `java.util.UUID`).
- HLC stored as FIXED-WIDTH zero-padded text so string sort == HLC order; test it.
- SHA-256 via KMP lib (Okio or KotlinCrypto) over a CANONICAL deterministic encoding.
- `inverse()` enforced by compiler (abstract member of sealed `Event`).
- Kotest property tests ≥ 1000 cases.

## Slice 3–5 traps
- `DateParser` deterministic, ≥ 60 tests incl. Hinglish; capture < 300 ms, never waits on AI.
- Reminders: `canScheduleExactAlarms()`, stable `PendingIntent` codes, re-arm on boot/time/tz.
- Planner deterministic (seed = date), ≥ 10 golden days, no overlaps.

## Slice 7–8 traps
- Only `androidLink` gets `INTERNET`; LINK never parses/logs payloads; crypto only in CORE.
- Planner never sees untrusted text; capability policy exactly as ARCHITECTURE §5;
  safety suite 100% Ask/Deny.
