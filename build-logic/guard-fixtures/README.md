Negative / clean fixtures for the H4 audit guards (`verifyAuditGuardSelfTests`, run by `check`).
These files are never compiled (not in any source set) and are excluded from the real scans.
Each `*Bad*` / `Impure` / `Unbound` / `Unlisted` / `Allowlisted*Shell` file MUST be flagged; each `Clean` / `Good` / `Bound`
/ `Guarded` file MUST pass. Line numbers are asserted, so edit with care.