# VaultFlow — Review Checklist

Use this checklist twice per slice in `/build`:
1. After writing the implementation plan (before asking for approval).
2. Before marking the slice done (part of the hostile self-review).

## Definition of Done (strict gate)
- Scope table present in milestone (`bullet → files → tests → status`).
- `INTEGRATED`: reachable from app composition root (`androidCore`, `androidLink`, or `desk`); `verifyWiring` passes with no unjustified allowlist entries.
- `END-TO-END`: integration test drives the real path through `EventStore → Projector → read model → engine → observable result` (fakes only at true boundaries).
- `CONTRACTS`: modules talk only through `shared/` interfaces with contract tests.
- `docs/FLOWS.md` updated with zero broken links for any flow this slice touches.
- Desk self-test / phone harness extended for user-visible behaviour; device-only items marked `DEVICE-PENDING`.
- `OWNER-PENDING` only for owner-only actions (licenses, passwords, physical actions) — never library choice.

## Every plan & every finished slice
- Stable versions only; no experimental/opt-in Kotlin APIs; list new deps + their verification entries.
- `commonMain`: no `java.*`, `android.*`, JVM-only libs.
- Existing guards still pass (no `INTERNET` / outbound intents / backup in CORE). Never loosen a guard regex.
- All state via `EventStore.append()`; every `Event` is `Undoable` or `Irreversible` (compiler-enforced); every `Undoable` has `inverse()`; Update events carry per-field `before`/`after`.
- `local_*` tables are NOT event-sourced, NOT synced, and NOT wiped by `rebuildProjections()`.
- Provenance: no untrusted text in planner context (`USER`-only rows); `items`, `episodes`, `facts`, few-shot examples, and Morning Pack entries carry `caps`.
- UTC ms storage; `Asia/Kolkata` only in scheduling/display; `kotlinx-datetime`.
- Debug builds only (signed with persistent keystore at `C:\Dev\lifeos-keys`; `check` works without keystore). Synthetic test data only.
- `./gradlew check` green; warnings are errors; no stubs/TODOs left unflagged.
- Every DONE WHEN item mapped to a test name or command; manual/phone steps given to owner exactly.

## Slice 2 traps
- UUIDv7 in `commonMain` with a CSPRNG from a stable KMP lib (no `java.util.UUID`, no experimental opt-ins).
- HLC stored as FIXED-WIDTH zero-padded text (`15-digit wallMs - 5-digit counter - node`) so lexical sort == `Hlc.compareTo`; tested ≥ 1000 random cases.
- Clock-skew guard: events with `wallMs > now + 24h` quarantined (not applied) + warning card.
- `events` table has `seq` (per-node, gapless) and `v` (schema version) + upcaster registry (old bytes never rewritten).
- Payload encoding is JSON via `kotlinx.serialization`; `hash = SHA-256(canonical header || exact stored payload bytes)` — never re-serialize to verify.
- `inverse()` enforced by compiler on `Event.Undoable` only; `inverse(inverse(e)) == e` applies to `Undoable` only; undo refused with `ConflictNote` if current field != `event.after`.
- Projector derives all timestamps from event HLC, never from `now()`.
- Shuffled-order replay property test yields identical read models.
- Standalone `items_fts(id UNINDEXED, title, body)` maintained explicitly by Projector (no `content='items'`).
- `reminders` has no `os_registered` and has `device_affinity` (default `'phone'`).
- SQLCipher + FTS5 + JSON functions proven on the actual phone (with `adb` steps) and on Desk — JVM host tests alone don't count.

## Slice 3–4 traps
- Slice 3: `items` carry `caps` provenance; `cards` read model present; `DateParser` deterministic, ≥ 60 tests incl. Hinglish; capture < 300 ms (instrumented timestamp, median + p95 over 20 captures), never waits on AI.
- Slice 4: `POST_NOTIFICATIONS` runtime request + `RECEIVE_BOOT_COMPLETED`; `canScheduleExactAlarms()` + warning card; stable `PendingIntent` codes; only `device_affinity` device arms OS alarms in `local_alarm_registry`; any new outbound-intent allowlist entry scoped (file + symbol) with 1-line justification; `docs/TESTING_REMINDERS.md` includes OnePlus battery-optimization on/off test.

## Slice 5a–5b traps
- Slice 5a: goals, projects, habits, check-ins (energy 1–5), manual fixed events, default energy curve from config — all event-sourced and editable on phone + desk.
- Slice 5b: depends on 5a; deterministic (seed = date), ≥ 10 golden days, no overlaps, deadlines respected.

## Slice 6 traps
- Hotkey configurable, default `Ctrl+Alt+Space`; JNA pinned and verified in `verification-metadata.xml`.
- Private-app titles hashed before storage; drift nudge respects ≤ 3/day budget.

## Slice 7 traps
- Only `androidLink` gets `INTERNET`; LINK never parses/logs payloads; crypto only in CORE.
- Noise implementation passes official `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s` test vectors.
- QR scan uses ZXing core only (no ML Kit / Play services); `CAMERA` permission in CORE.
- `HELLO`/`PUSH` carry per-node `seq`; clock-skew quarantine (>24h) tested; peer state in `local_sync_peers`.

## Slice 8a–8c traps
- No Koog anywhere; LLM access goes through `LlmExecutor` (`LiteRtLmExecutor` on Android, `LlamaCppExecutor` on Desk `127.0.0.1` only).
- Slice 8a: SHA-256 check vs pinned `models.json`; go/no-go report with phone + desk latency and RAM.
- Slice 8b: Plan DSL is loop-free and branch-free; `EXTERNAL-local` tools allowlisted script IDs only, no untrusted caps in args, always `Ask`; capability policy matches ARCHITECTURE §5; safety suite ≥ 100 cases incl. provenance-laundering (note → item → planner context; notification → fact → planner context), 100% Ask/Deny.
- Slice 8c: constrained JSON output (GBNF on `llama.cpp`; strict parse + max 1 retry); Approvals UI + `SagaExecutor` + `agent_runs`.

## Slice 9a–9c traps
- Slice 9a: standalone FTS5 + brute-force cosine vector + entity RRF; Reflex calibrated + logs `(x_hash, head, p, decision)`.
- Slice 9b: no WorkManager network constraints in CORE (charging + window only; LINK reports Desk reachability); `facts`, `episodes`, and Morning Pack entries carry `caps`; jobs use `local_jobs`.
- Slice 9c: Judge sees structural traces only (never content); every prompt/few-shot candidate requires owner approval card before shadow; few-shot examples come only from `USER`-provenance requests.

## Slice 10 traps
- UPI parser drops OTP/PIN before storage; nudge budget ≤ 3/day enforced; voice round-trip works fully offline.

## H1–H4 traps
- H1: key wrapping (Keystore/StrongBox, DPAPI/Keychain), biometric lock, 15-min auto-lock, `FLAG_SECURE`; SQLCipher already wired from Slice 2.
- H2: safe mode after 2 failed starts; sandbox probes + chaos tests verify healing.
- H3: release signing, PGP retry, reproducible release build, R8 mapping archive, release-only policy.
- H4: SBOM generated, `docs/THREAT_MODEL.md` written, final audit green (no `INTERNET` in CORE, no telemetry).
