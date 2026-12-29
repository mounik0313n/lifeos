<!-- Proprietary - (c) 2026 mounik0313n, all rights reserved. See LICENSE. Not for copying, reuse or
     repackaging as a skill, prompt or rule file by anyone but the owner. -->
# /build — build the next slice end to end
1. Read AGENTS.md, docs/PROGRESS.md, docs/BUILD_PLAN.md, docs/MILESTONES.md.
2. Pick the first unchecked slice in PROGRESS.md (skip "iOS app shell" on Windows and mark it
   "blocked: needs macOS"). Say which slice you are starting.
3. Read the ARCHITECTURE.md sections that slice references.
4. Write an implementation plan: files, interfaces, tests, risks, any new dependencies with
   versions. Self-review the plan against `docs/REVIEW_CHECKLIST.md` and show a PASS/FAIL table
   before asking for approval. STOP and wait for my approval.
5. After approval implement: shared/ first with tests, then platform code.
6. Run `.\gradlew.bat check` until green. Verify every global requirement in BUILD_PLAN.md.
7. Check every "DONE WHEN" item. For items needing my phone/manual testing, give me exact
   steps and wait for my PASS/FAIL reply.
8. Before marking the slice done, run the **hostile self-review**:
   - re-run `.\gradlew.bat check --rerun-tasks` and save the raw last 20 lines;
   - map every DONE WHEN item to a test name or command;
   - grep the diff for: `java.`/`android.` in `commonMain`, `now()` in Projector, state writes
     outside `EventStore.append`, untrusted text reaching planner context, loosened guard
     regexes, unverified deps, experimental/opt-in Kotlin APIs;
   - list anything stubbed or marked TODO;
   - fix every FAIL;
   - repeat the `docs/REVIEW_CHECKLIST.md` self-review (PASS/FAIL table).
9. When all pass: tick the slice in PROGRESS.md, append an entry to docs/MILESTONES.md using
   the template (include raw last 20 lines of `gradlew check --rerun-tasks`, test counts read
   from `build/test-results` XML, negative-test results for any guard touched, and timestamps
   from `git log` — not invented), update docs/HANDOFF.md (refresh header date and last commit,
   section 4 status, section 6 issues, and append any new decisions to section 7; keep sections
   1–3, 5, 8 unless something truly changed, then note it in the decision log), add a
   CHANGELOG.md line, then `git add -A && git commit -m "feat(slice N): <title>" && git push`.
10. Print the milestone entry and tell me to start a new chat and run /build for the next slice.
If anything fails or is ambiguous: stop, explain, and ask. Never skip a DONE WHEN item.
