# Changelog

## 0.1.4 — Docs realignment v2 (2026-12-25)
- Docs-only realignment: dropped Koog in favor of our own `LlmExecutor` interface (`LiteRtLmExecutor`, `LlamaCppExecutor`); adopted persistent keystore debug signing for CORE/LINK (`check` works without keystore) and SQLCipher from Slice 2 with a dev passphrase; redesigned Event model (`Undoable`/`Irreversible`, pure `before`/`after` undo, `seq` + `v` + upcaster registry, JSON payloads, canonical hash, fixed-width HLC, skew quarantine, shuffled replay test); split device-local `local_*` tables from synced event-sourced read models; switched `items_fts` to standalone FTS5; added `caps` provenance isolation for planner context and `cards` read model; split Slices 5→5a/5b and 8→8a/8b/8c; reduced H1 scope; aligned iOS shell after Slice 5b; added hostile self-review and milestone raw-output/XML requirements.

## 0.1.3 — Chore: build-logic convention plugins + audit gaps (2026-12-25)
- Extracted `verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`, `verifyReleaseSigning`, and `archiveReleaseMapping` into `build-logic/` convention plugins (`vaultflow.android.app-common`, `vaultflow.android.core-guards`), slimming `androidCore`/`androidLink` build scripts. Made all custom tasks configuration-cache compatible (verified via `--configuration-cache`, not enabled by default), recorded `kotlin-dsl` plugin checksums + unreachable key `51FBF517CE6D6B80`, and documented KGP `2.4.21` deprecation in `docs/HANDOFF.md`.

## 0.1.2 — Docs realignment: build first, harden later (2026-12-24)
- Reordered build plan & progress (Slices 2–10, hardening phases H1–H4, iOS app shell after slice 5), adopted DEBUG-ONLY development rule until H3, added `docs/REVIEW_CHECKLIST.md`, wired self-review into `/build`, updated `AGENTS.md`, `docs/ARCHITECTURE.md` §0, `docs/HANDOFF.md`, `docs/MILESTONES.md`, `docs/SETUP.md`, and `docs/SIGNING.md`.

## 0.1.1 — Slice 1.1: Hardening (2026-12-24)
- Added full backup/device-transfer exclusion + checks (`androidCore`, `androidLink`), tightened outbound-intent/exported-component guard + allowlist (`androidCore`), fail-closed release signing via `C:\Dev\lifeos-keys` + `scripts/create-release-key.ps1`, R8 release builds + mapping archive, PGP signature verification + exported offline keyring, strict lint/Kotlin warnings-as-errors, vector launcher icons, git pre-commit hook scripts, `docs/SIGNING.md`, `docs/SETUP.md`, and `.gitignore` entries for `golden.md` and `/notes/`.

## 0.1.0 — Slice 1: Project skeleton (2026-12-24)
- Added KMP skeleton (`:shared`, `:androidCore`, `:androidLink`, `:desk`) with shared `NowScreen`, Gradle 9.9.4 wrapper (`distributionSha256Sum`), strict `verification-metadata.xml` (769 components), AGP 9 `verifyNoInternet` check on `:androidCore`, `withHostTest {}` on `:shared`, Compose Multiplatform 1.13.0, and `compileSdk 37.1`.
