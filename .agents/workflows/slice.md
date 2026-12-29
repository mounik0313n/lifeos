<!-- Proprietary - (c) 2026 mounik0313n, all rights reserved. See LICENSE. Not for copying, reuse or
     repackaging as a skill, prompt or rule file by anyone but the owner. -->
# /slice — build one vertical slice
1. Read @docs/ARCHITECTURE.md sections named by the user.
2. Produce an implementation plan: files, interfaces, tests, risks. Stop for approval.
3. Implement shared/ code first with unit tests, then platform code.
4. Run ./gradlew check. Fix until green.
5. Verify the hard rules in @AGENTS.md (grep the manifest for INTERNET, check dependencies).
6. Summarize what changed and what is not done yet.
