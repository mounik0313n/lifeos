# VaultFlow — Handoff (read this first in any new chat)
Last updated: 2026-12-24 23:58 IST · by: Antigravity · last commit: 37fcb50 (followed by docs realignment commit)

## 1. What this is
VaultFlow (repo: github.com/mounik0313n/lifeos, private) is a personal, offline-first,
zero-cost AI assistant that plans and guides the owner's day across work, health, money
and life. Runs only on the owner's devices: OnePlus 13 (Android), Windows laptop
(HP Omen 16), later MacBook M2 / iOS. No servers, no accounts, no paid APIs, no telemetry.

## 2. Non-negotiable decisions (do not change without the owner's explicit OK)
- Kotlin Multiplatform + Compose Multiplatform; SQLDelight; Koog; LiteRT-LM (Gemma 4 E2B/E4B);
  llama.cpp on Desk bound to 127.0.0.1. Java 21. Stable library versions only.
- Two Android apps: CORE (com.vaultflow.core) has NO INTERNET permission (OS-enforced air gap);
  LINK (com.vaultflow.link) is a dumb encrypted byte pipe. CORE does all crypto.
- Event sourcing: every state change is an Event via EventStore.append(); every Event has
  inverse(); read models are rebuildable projections. HLC + field-level LWW for sync.
- Brain = CaMeL pattern: privileged Planner (never sees untrusted text) → Plan DSL →
  Interpreter with capability tags → Gates → commit or approval queue. AI never writes state.
- Deterministic engines for anything that must be right (scheduler, reminders, dates, stats).
- Reflex layer (local classifiers with calibrated probabilities) handles most decisions.
- Night Mind (sleep-time compute) on Desk; Guardian self-healing; self-update changes data only
  (prompts, weights, thresholds, models), never code; eval gates + auto-rollback.
- Sync is LAN-only (Noise XXpsk3, QR pairing). Backups: age-encrypted, local + USB.
- Rejected on purpose: CrewAI (Python, telemetry, can't run on Android), Jev (hosted paid API),
  Tailscale as default (third-party coordination), cloud hosting, Telegram bot, Play Store.
- iOS: shared core targets iOS now; iOS app shell after slice 6 (needs MacBook). iOS loses
  UPI auto-tracking, usage stats, assistant replacement, hard network air gap.
- Timezone Asia/Kolkata; owner uses English + Hindi/Hinglish.

## 3. Where things are
- docs/ARCHITECTURE.md — HOW (full spec, §0–§21)
- docs/BUILD_PLAN.md — WHAT per slice + DONE WHEN criteria + global requirements
- docs/PROGRESS.md — checklist of slices
- docs/MILESTONES.md — append-only log of completed slices
- AGENTS.md — rules for coding agents; .agents/workflows/build.md — /build command
- docs/REVIEW_CHECKLIST.md — self-review checklist (PASS/FAIL before approval and before closing a slice)
- docs/SETUP.md — fresh machine setup & Gradle wrapper download workaround
- docs/SIGNING.md — release signing instructions (deferred until H3)

## 4. Current status
- Done: setup (spec, rules, build plan, milestones); Slice 1 Project skeleton (`8d7381e`); Slice 1.1 Hardening (`37fcb50`)
- In progress: none
- Next: Slice 2 Event core
- Blocked / waiting on owner: USB copy of keys folder (deferred, owner's choice), MacBook iOS compile (later)

## 5. Environment
- Windows laptop, repo at C:\Dev\lifeos (NOT OneDrive). JDK 21 (Temurin).
- Android SDK at C:\Users\mouni\AppData\Local\Android\Sdk (ANDROID_HOME).
- Git identity mounik0313n <mounik0313n@gmail.com>; remote origin = github.com/mounik0313n/lifeos.
- IDE/agent: Google Antigravity. Phone: OnePlus 13 via USB debugging.

## 6. Open questions & known issues
- Gradle wrapper download times out via Java's HttpURLConnection on this network (CDN redirect). Wrapper cache was pre-populated with the SHA-256-verified zip. See [SETUP.md](SETUP.md) for the workaround.
- Phone may still have release-signed CORE: run `adb uninstall com.vaultflow.core` before debug install (no data yet).
- iOS targets never compiled — compile on MacBook later (any time after slice 5).
- Replace grep-based outbound-intent guard in `:androidCore` with a custom Android Lint detector (future).
- PGP key download times out on this network; most deps are SHA-256 (TOFU) only — retry from another network (deferred to H3; now 23 ignored keys including `51FBF517CE6D6B80` for `gradle-kotlin-dsl-plugins:6.7.13`).
- Ignored PGP keys: 23 (SHA-256 pinned) — retry in H3.
- Gradle 9 deprecation warning from plugin (not our scripts): `KotlinNativeBundleArtifactsTypes` enum used as attribute value type in **Kotlin Gradle Plugin `2.4.21`** (fixed in KGP `2.5.0+`; error in Gradle 10).
- Configuration cache: all `build-logic/` guard tasks are compatible (`check --configuration-cache` stored in 31s, reused in 14s); not enabled by default yet.

## 7. Decision log (append-only, newest last)
- 2026-12-24 — Chose KMP over Flutter/RN: deep Android system integration, one language,
  iOS via KMP. Compose Hot Reload (stable) for fast UI iteration.
- 2026-12-24 — Phase 1 vectors = BLOB + brute-force cosine; sqlite-vec later.
- 2026-12-24 — Model files reach CORE only via LINK download or SAF pick + SHA-256 check.
- 2026-12-24 — Project moved out of OneDrive (privacy + Gradle file locks).
- 2026-12-24 — compileSdk 37.1 + Compose Multiplatform 1.13.0 (1.13 requires 37.1). Desk hot reload: .\gradlew.bat :desk:hotRun --mainClass com.vaultflow.desk.MainKt --auto
- 2026-12-24 — Single release keystore for CORE + LINK stored outside repo at C:\Dev\lifeos-keys\vaultflow-release.jks (created by owner via scripts/create-release-key.ps1); release builds fail closed without signing.properties; R8 mappings archived under C:\Dev\lifeos-keys\mappings\<version>\.
- 2026-12-24 — androidCore enforces an outbound-intent & exported-component guard (allowlist-only) alongside verifyNoInternet and full cloud/device-transfer backup exclusion.
- 2026-12-24 — BUILD FIRST, HARDEN LATER policy: keep all existing guards (`verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`, strict lint, dependency verification); no NEW security work until hardening phases H1–H4.
- 2026-12-24 — DEBUG-ONLY rule: development uses DEBUG builds only on the phone; no release builds or signing until H3.
- 2026-12-24 — `"5 baje"` rule for Slice 3 DateParser: no am/pm → 1–7 = PM, 8–11 = AM, 12 = noon (configurable).
- 2026-12-24 — Added `docs/REVIEW_CHECKLIST.md` self-review (PASS/FAIL table) in `/build` both before plan approval and before marking a slice done.
- 2026-12-25 — Extracted Android guard tasks, signing verification, and mapping archive into `build-logic/` convention plugins (`vaultflow.android.app-common`, `vaultflow.android.core-guards`).

## 8. How to resume (for any new AI chat)
Read this file, then the newest entry in docs/MILESTONES.md, then docs/PROGRESS.md.
Continue with the "Next" slice using /build. Never contradict section 2 without asking.
