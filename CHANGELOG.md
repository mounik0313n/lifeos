# Changelog

## 0.1.1 — Slice 1.1: Hardening (2026-12-24)
- Added full backup/device-transfer exclusion + checks (`androidCore`, `androidLink`), tightened outbound-intent/exported-component guard + allowlist (`androidCore`), fail-closed release signing via `C:\Dev\lifeos-keys` + `scripts/create-release-key.ps1`, R8 release builds + mapping archive, PGP signature verification + exported offline keyring, strict lint/Kotlin warnings-as-errors, vector launcher icons, git pre-commit hook scripts, `docs/SIGNING.md`, `docs/SETUP.md`, and `.gitignore` entries for `golden.md` and `/notes/`.

## 0.1.0 — Slice 1: Project skeleton (2026-12-24)
- Added KMP skeleton (`:shared`, `:androidCore`, `:androidLink`, `:desk`) with shared `NowScreen`, Gradle 9.9.4 wrapper (`distributionSha256Sum`), strict `verification-metadata.xml` (769 components), AGP 9 `verifyNoInternet` check on `:androidCore`, `withHostTest {}` on `:shared`, Compose Multiplatform 1.13.0, and `compileSdk 37.1`.
