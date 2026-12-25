# Google ecosystem connectors — design options (doc only, owner decides)

Date: 2026-12-25 · Status: PROPOSAL, no code · Constraint: CORE has no `INTERNET` permission (ARCHITECTURE §0, §19).

## What the owner wants
"Connectors like the Google whole ecosystem, health etc." — Calendar, Gmail, Tasks, Drive, Fit/health, Contacts,
feeding the planner, Morning Pack, coach and `people` table, without breaking the air gap.

## Option (a): on-device providers only (recommended now)
Android already syncs most Google data onto the phone. CORE reads the local copy through OS APIs: no network,
no tokens, no OAuth.

| Source | On-device API | Permission | Gives us | Status |
|---|---|---|---|---|
| Google Calendar | `CalendarContract` | `READ_CALENDAR` | meetings → `fixed_events` → planner, Morning Pack | BUILT tonight (`connectors-health-calendar.md`) |
| Google Fit / Samsung / OnePlus Health | Health Connect | `health.READ_*` | daily steps, sleep, resting HR, exercise minutes | BUILT tonight |
| Digital Wellbeing | `UsageStatsManager` | `PACKAGE_USAGE_STATS` (special access) | per-app minutes → categories (social/video/work) | BUILT tonight |
| Google Contacts | `ContactsContract` | `READ_CONTACTS` | names + "last contacted" for `people.cadence_days` | not built (next: ~1 h) |
| Gmail | NotificationListener (`SignalListener`) | notification access | new-mail notification: sender + subject → **untrusted** signal, triage card | owned by the notifications agent; Gmail is one more package in its parser |
| Google Tasks | none (no provider) | — | — | needs (b) or (c) |
| Drive / Docs | Storage Access Framework picker | none (per-file grant) | the owner picks a file → OCR/text → NOTE provenance | not built; manual, per file |

Security vs §19: unchanged. No new network path, no tokens, no exported components (except the Health
Connect rationale screen). All titles/subjects are SENSOR/NOTIF provenance, so they never reach the planner
context (only `query_reader`). Limits: no Google Tasks, no mail bodies, no writing back to Google.

## Option (b): LINK-mediated Google APIs (OAuth on the phone)
LINK (has INTERNET) would run the OAuth flow and call Google APIs, handing CORE the results over AIDL.

- **What LINK would see:** the OAuth refresh/access tokens and every API response **in plaintext** (mail bodies,
  task titles, Drive files). Today LINK is a "dumb encrypted byte pipe" that never sees plaintext (§3); this
  option breaks that invariant. Mitigation: the request/response could be end-to-end encrypted only if Google
  spoke our protocol, which it does not.
- **Token storage:** Keystore-wrapped in LINK's private storage; a stolen LINK process = full Google access in scope.
- **Scopes (minimum):** `calendar.readonly`, `tasks` (read/write for two-way), `gmail.metadata` (headers only, no
  bodies), `drive.file` (only files the app created/opened), `contacts.readonly`.
- **Risks:** Google OAuth "unverified app" warning and 100-user cap for a personal project (fine for one owner);
  sensitive/restricted scopes (Gmail) need a security assessment to leave "testing" mode, otherwise tokens expire
  every 7 days; a second network-facing codebase on the phone; THREAT_MODEL T-items for LINK compromise get much worse.

## Option (c): Desk-mediated Google APIs (OAuth on the laptop)
Desk (already has LAN networking) runs a small, separately firewalled Google client, writes results into the Desk
vault as events with `SENSOR:google.<api>` caps, and they reach the phone through the existing Noise sync.

- Phone stays fully air-gapped; LINK stays a ciphertext pipe.
- Desk firewall rule (§19 "deny outbound except the paired peer subnet") gets **one** allow rule for
  `*.googleapis.com` + `oauth2.googleapis.com`, ideally in a separate helper process so the main Desk JVM stays offline.
- Token: DPAPI-wrapped like the DB key (H1 pattern). Same scopes as (b).
- Works only when the laptop is on; Tasks/Gmail lag until the next Desk run (Night Mind could pull at 23:30).

## Recommendation
1. **Now: (a)** — it already gives the biggest wins (Calendar → planner, Health → energy, Wellbeing → coach) with zero
   security cost. Add Contacts next for the `people` cadence ("call Mom, it's been 14 days").
2. **Later, if Google Tasks / Gmail triage are wanted: (c), not (b).** It keeps the phone air gap and the LINK
   "never sees plaintext" invariant; the only §19 change is one scoped firewall allow rule on Desk, in a helper process.
3. **Never** two-way write to Gmail (send). Writing Google Tasks/Calendar back would be EXTERNAL effects → always `Ask`
   (capability policy), and recipients/targets from untrusted data → `Deny`.

## Productivity value (honest ranking)
| Connector | Value | Why |
|---|---|---|
| Calendar | very high | the planner stops double-booking; re-plans when invites arrive |
| Health (sleep) | high | short night → deep work moves into the peak; Morning Pack shows it |
| Usage / wellbeing | high | the coach compares plan vs actual (social/video minutes during focus blocks) |
| Contacts cadence | medium | feeds `people` (relation, cadence) for "keep in touch" nudges |
| Gmail triage | medium | already possible as notifications (untrusted, subject-only); full triage needs (c) |
| Google Tasks | low–medium | VaultFlow is the task system; import once via (c) or a CSV export |
| Drive | low | per-file SAF pick is enough for occasional documents |

## Owner decisions needed
- (a) only, or also (c) for Tasks/Gmail? (b) is not recommended.
- OK to add `READ_CONTACTS` for the people cadence?
