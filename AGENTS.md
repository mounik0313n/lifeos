# VaultFlow — Agent Rules
Start every task by reading docs/HANDOFF.md.
Source of truth: @docs/ARCHITECTURE.md. If code and spec disagree, stop and ask.

## Hard rules (never break)
- androidCore/AndroidManifest.xml must NEVER contain android.permission.INTERNET.
- No analytics, Firebase, crash-reporting, or telemetry SDKs anywhere.
- Every state change = an Event via EventStore.append(). No direct writes to read-model tables.
- Every Event is Undoable or Irreversible (compiler-enforced); every Undoable has inverse().
- AI code never writes state: Planner → Plan DSL → Interpreter → Gates → Commands.
- Planner context contains only USER-provenance data; untrusted text (mail, notifications, OCR, notes) is reachable only via query_reader.
- Times stored as UTC epoch ms; convert to Asia/Kolkata only in scheduling/display.
- commonMain must never use java.*, android.*, or JVM-only libraries.
- Add new dependencies only with a pinned version, recorded in gradle/verification-metadata.xml.
- Never read, print, or copy contents of: C:\Dev\lifeos-keys, *.jks, signing.properties, golden.md, /notes/, any *.db/*.sqlite/*.age file, or backups. Never paste real personal data into prompts or tests — use synthetic data.

## Stack
Kotlin Multiplatform, Compose Multiplatform (Android + Desktop + iOS (shared core)), SQLDelight,
SQLCipher (from Slice 2, dev passphrase), kotlinx.serialization, coroutines, LiteRT-LM (via our
`LlmExecutor` interface: `LiteRtLmExecutor` on Android, `LlamaCppExecutor` on Desk). Kotlin 2.4.x.

## Policy (owner decision, 2026-12-24): BUILD FIRST, HARDEN LATER
- Keep all existing checks (`verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`,
  strict lint, dependency verification). Do not remove them.
- No NEW security work until the hardening phases (`H1`–`H4`).
- **DEBUG-ONLY rule:** Development uses DEBUG builds only on the phone (signed with the persistent keystore at `C:\Dev\lifeos-keys` so H3 is an in-place upgrade; `check` works without the keystore). No release builds until `H3`.

## Working style
- Build process: use /build. WHAT to build = docs/BUILD_PLAN.md. HOW = docs/ARCHITECTURE.md.
  Review every plan and finished slice against `docs/REVIEW_CHECKLIST.md`.
  After every slice append to docs/MILESTONES.md and update docs/PROGRESS.md.
- At the start of every task read docs/PROGRESS.md; at the end of every slice update it.
- Before coding: write an implementation plan, list files to touch, list tests. Wait for approval.
- One slice at a time. Each slice ends with passing tests + a short CHANGELOG entry.
- Prefer boring, explicit code. No reflection magic, no code generation beyond SQLDelight/serialization.
- Shared logic goes in shared/; platform code stays thin (< 150 lines per Android component).
