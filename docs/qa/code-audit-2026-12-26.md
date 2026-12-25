# Overnight code audit — main @ `439a6c9` (2026-12-26)

Read-only hostile audit (no Gradle run). Scope: EventStore/Projector, reminders, brain gates, sync,
DateParser/IST, Night Mind, Desk security, UI intents. Every finding below was traced through the code
path end to end; anything that could not be substantiated was dropped. Line numbers are on `439a6c9`.

Severity: **critical** = silent data loss / security break in normal use · **high** = wrong behaviour the
owner will hit soon · **medium** = real bug, needs a specific sequence · **low** = latent / edge case.

## Ranked findings

| # | Sev | Area | Finding |
|---|-----|------|---------|
| 1 | high (critical once real data lives here) | Night Mind I backup | Backups cannot be restored on any other machine; the restore drill falsely passes |
| 2 | high | DateParser | Dotted times (`5.30pm`, `10.30am`, `kal 5.30 baje`) lose the time completely |
| 3 | medium | Reminders | Reminders keep firing for tasks already marked done |
| 4 | medium | Reminders | Changing a due date in the task editor leaves the reminder at the old time |
| 5 | medium | Reminders | No re-arm after undo / approval / sync apply; Android has no repair loop |
| 6 | medium | Brain approvals | Concurrent Approve (double click, Approve + Approve all) commits twice; EXTERNAL-local can run twice |
| 7 | medium | Sync | Batches capped by count (500), not bytes; > 16 MiB push stalls that peer forever |
| 8 | medium | EventStore / sync | "Accept" on a clock-skew card drags this device's own HLC into the future |
| 9 | low-med | Sync | Seq gap / chain fork is held silently (no card, no resolve path) |
| 10 | low | Sync | Duplicate detection by event id alone still advances the cursor |
| 11 | low (latent) | Reminders | Recurring reminders: INTERVAL/COUNT/UNTIL/MONTHLY ignored; Done kills the series; repeat re-clears a remote cancel |
| 12 | low | Brain provenance | Dedupe reuse tags `$sN.id` with the request's caps, not the reused row's; two builders quote titles with arg caps only |
| 13 | low | Desk security | Brain `extraArgs` can override llama-server `--host 127.0.0.1` |
| 14 | low | Sync DoS | Dialing side reads handshake message 2 with the 16 MiB cap, not the 4 KiB one |
| 15 | low | Sync pairing | Responder commits the pairing before its confirmation is delivered (one-sided pairing) |
| 16 | low | DateParser | Fractions read as dates (`1/2 kg paneer` → 1 Feb, `7/10` → 7 Oct) |
| 17 | low | DateParser | `this friday` said on a Friday lands next week |
| 18 | low | Backup | Backup recipient is read from plaintext `backup.json`, never checked against the identity |
| 19 | low | Sync | Retry on a clock-skew card leaves stale rows in `local_quarantine` |

---

### 1. HIGH — backups are only restorable on this Windows profile; drill gives false assurance
- **Where:** `shared/src/desktopMain/kotlin/com/vaultflow/shared/backup/DeskBackupService.kt:97-100` (`VACUUM INTO` on
  `rawDriver(dbFile)`), `:241-242` (`rawDriver` keys every connection with the live `dbKey()`), `:147` and `:231-233`
  (drill opens the snapshot with that same live key). `desk/.../NightDesk.kt:28` passes the DPAPI-unwrapped raw key.
  `docs/plans/slice-9b-memory-night-backup.md:113` confirms the copy "stays SQLCipher-encrypted (`encryptedCopy=true`)".
- **Failure:** the laptop dies / Windows is reinstalled / the DPAPI master key is lost. The owner decrypts a USB `.age`
  with the saved recovery identity and gets a SQLCipher file keyed with a random 256-bit key that existed only in
  `keys/db.key.dpapi`. Nothing exports that key (`revealIdentity()` reveals only the age identity). Every backup is dead.
  The weekly drill passes because it runs on the same profile with the live key.
- **Fix:** produce a plaintext snapshot for age (e.g. `ATTACH ... KEY ''` + `sqlcipher_export`, or rekey the temp copy
  to empty) so age is the only layer; or put the raw DB key inside the age payload. Make the drill open the restored
  copy using only the `.age` + identity (no live key). Test: delete the DPAPI blob, restore, open.

### 2. HIGH — `5.30pm` / `10.30am` / `5.30 baje` drop the time
- **Where:** `shared/src/commonMain/kotlin/com/vaultflow/shared/capture/DateParser.kt:342-372`, regexes `:491-493`.
- **Failure:** `\b` matches between `.` and `3`, so `AMPM_TIME_RE` / `BAJE_RE` match `30pm` / `30 baje` → `rawHour = 30`
  → `return null` (`:346`, `:364`) exits `parseTime` entirely; no later pattern is tried. "kal 5.30pm call mom" becomes
  due tomorrow 23:59 with no time → no reminder; without a day word there is no date at all. Same path for Ask
  (`ArgTime.parse` → `DateParser`). Dotted times are the common Indian-English form.
- **Fix:** accept `[:.]` as the minute separator in all three time regexes, anchor the hour with `(?<![\d.])`, and
  `return@let`/continue instead of `return null` on an out-of-range match. Add phrases to `date_phrases.txt`.

### 3. MEDIUM — reminders fire for tasks already done
- **Where:** `shared/src/commonMain/sqldelight/com/vaultflow/shared/store/VaultFlow.sq:305-327` (`selectArmableReminders`
  / `selectMissedReminders` exclude only `deleted = 1` items), `engines/ReminderEngine.kt:186-200` (`onFired` checks
  cancelled / deleted only), `store/GoalsService.kt:171-176` (`setTaskDone` writes `status` only), also
  `BlockActionService.kt:77-78` and `ToolCommandBuilder.kt:450-453` (Ask "mark done").
- **Failure:** only the notification's own Done button cancels the reminder. Tick a task done in Now / Plan / Ask →
  the 17:00 notification still fires; after a restart a "Missed reminder" is posted for a completed task.
- **Fix:** treat a one-shot reminder whose item `status = 'done'` as not armable (both queries + `onFired` returns
  false and disarms); re-arm when the task is reopened.

### 4. MEDIUM — task-editor due change leaves the reminder behind
- **Where:** `store/GoalsService.kt:178-193` (`editTask` emits only `UpdateItem`), `store/VaultFlowRuntime.kt:868-881`.
- **Failure:** the round-3 "reminder follows reschedule" fix lives only in the Ask `reschedule` builder
  (`ToolCommandBuilder.kt:476-502`). Editing due 17:00 → 18:00 in the editor: reminder still fires at 17:00.
- **Fix:** extract the reschedule cancel+schedule logic into a shared helper; use it in `editTask` and arm the result.

### 5. MEDIUM — alarms are not re-armed after undo, approval, or sync apply
- **Where:** `brain/ApprovalService.kt:132-145` (`undoSaga`), `store/VaultFlowRuntime.kt:719-737`, `:754-760`, `:577-580`.
- **Failure:** (a) approve "cancel my 6pm reminder", restart, then Undo → reminder active again but no OS alarm →
  later reported as missed. (b) Desk moves a phone-affinity reminder; sync delivers it; the phone arms nothing until
  the next app start / boot / time change. Desk self-heals within the 5-min Guardian loop; Android has no such loop.
  Undo of a schedule also leaves the old alarm armed until it fires and is rejected in `onFired` (and leaves its
  entry in `DirectBootAlarmStore`).
- **Fix:** after `undoSaga`, approval commit, and every applied sync batch, call the (idempotent) `rearmAll()`.

### 6. MEDIUM — double approval commits twice
- **Where:** `brain/ApprovalService.kt:147-155` (status / expiry checked on a read-model snapshot, outside any lock),
  `store/VaultFlowRuntime.kt:754-757` (`approval {}` has no mutex), `ui/AskIntentHandler.kt:23-24` (each click
  `scope.launch`es), `ui/AskTab.kt:303-308` (Approve / Approve all stay enabled while in flight).
- **Failure:** a double click (or Approve then "Approve all in run") runs two `commit()`s that both see
  `needs_approval`. Undated `create_item` is created twice; `cancel_reminder` / `archive_item` second saga fails and its
  later `DecideAction("failed")` wins LWW over `approved`, so the card history lies; an EXTERNAL-local script runs
  twice, breaking the "at-most-once" comment at `:184`.
- **Fix:** serialize approvals with a runtime `Mutex` and re-read `status` inside it (or inside the EventStore
  transaction); disable the card's buttons while a decision is in flight.

### 7. MEDIUM — sync batch has no byte budget
- **Where:** `sync/SyncProtocol.kt:155-163` (`MAX_BATCH_SIZE` = 500 events), `desktopMain/.../TcpSyncTransport.kt:575-577`
  (frame ≤ 16 MiB). Payloads travel hex-encoded (2×); no cap on capture/payload size anywhere.
- **Failure:** once 500 pending events exceed 16 MiB (or one ~8 MB paste), the receiver rejects the frame; the sender
  rebuilds the identical batch from the same cursor every 15 min → that peer never syncs again, with a memory spike
  each try.
- **Fix:** stop filling a batch at ~4 MiB (always ≥ 1 event); cap raw capture text at append (e.g. 256 KiB).

### 8. MEDIUM — "Accept" on a clock-skew card poisons this device's HLC
- **Where:** `store/EventStore.kt:252-270` (`acceptQuarantined` applies far-future events), `:648-650` (`writeEvent`
  uses `selectMaxHlc` over **all nodes**), `VaultFlow.sq:246-247`.
- **Failure:** phone clock is +3 days; owner taps Accept on Desk. Every later Desk event takes `Hlc.next(prevMax)` →
  wallMs frozen 3 days ahead (counter bumps). Projector timestamps (`created_at`, `decided_at`, agent runs) are 3 days
  in the future; Night Mind `selectEventsBetweenHlc` files tonight's Desk events under a future IST day (episodes /
  stats miss them). When the phone's clock is corrected it sees Desk events > now + 24 h and quarantines Desk — sync
  breaks again in the other direction. The card text only warns that the peer's changes win LWW.
- **Fix:** compute the local `prevMax` from this node's own last event plus remote events with
  `wallMs <= now + 24h` only (accepted far-future events keep their HLC but do not drive ours); or rewrite the Accept
  card to say this device's clock follows and require a second confirm.

### 9. LOW-MEDIUM — seq gap / fork is held silently
- **Where:** `store/EventStore.kt:175-188` returns `Held` with no warning and no held copy; `SyncProtocol.kt:201-204`
  only counts it.
- **Failure:** a peer restored from an older backup re-sends seq N with a different hash → every later event from that
  node is held forever; the only trace is "held x/y" in the sync panel.
- **Fix:** write a `sync_fork` / `sync_gap` local warning (scope `node:seq`) and surface it in Guardian / held-sync UI.

### 10. LOW — duplicate check by id only
- **Where:** `store/EventStore.kt:131-133` + `SyncProtocol.kt:195-199`.
- **Failure:** a record whose id exists but whose node/seq/hash differ is counted as Duplicate and advances the cursor,
  skipping a never-applied event (only a buggy paired peer can trigger it), leading to #9's stall.
- **Fix:** Duplicate only if the stored row's `node`, `seq`, `hash` all match; otherwise Rejected.

### 11. LOW (latent; becomes HIGH when medication reminders land)
- `engines/Rrule.kt:33-79`: INTERVAL, COUNT, UNTIL ignored; MONTHLY / YEARLY return null → series ends silently after
  the first fire. `engines/ReminderEngine.kt:242-273`: Done on a recurring reminder cancels the whole series (one
  "Done" on a daily pill reminder kills it). `store/Projector.kt:381-391`: each repeat is a full `ReminderScheduled`
  that rewrites `cancelled = 0` with a fresh HLC, so a cancel made on the other device just before a fire is undone
  after sync.
- **Fix:** support or reject unsupported RRULE parts at creation; Done acknowledges one occurrence; the repeat writes
  only `fireAt` (+ `last_fired`), never `cancelled`.

### 12. LOW — provenance gap in dedupe reuse and two reply builders
- **Where:** `brain/PlanInterpreter.kt:355-358` sets the step output caps to the request's `mergedCaps` even when
  `ToolCommandBuilder.createItem` (`:326-340`) reused an existing row (candidates include untrusted items);
  `ToolCommandBuilder.kt:197` (`move_block`) and `:215,226` (`cancel_reminder`) quote the source title with arg caps
  only, unlike update/reschedule/archive (`:462-527`) which use the row's caps.
- **Failure:** "add rent tomorrow" matches (containment) an owner-approved untrusted item → `$s1.id` is tagged USER;
  `create_reminder item=$s1.id` auto-commits, a later `cancel_reminder item=$s1.id` approval card lists sources = USER
  and its reply quotes the untrusted title verbatim (spec §5: the reply never carries untrusted text). Untrusted item
  titles exist only after an owner approval (Reader titles are neutralized to "Review: …"), hence LOW.
- **Fix:** output caps = `mergedCaps ∪ dup.caps`; quote with `caps + row caps` in `move_block` / `cancel_reminder`;
  add both to the safety suite.

### 13. LOW — llama-server host override
- **Where:** `desktopMain/.../brain/desk/LlamaServerManager.kt:98` strips only `--api-key*` from `extraArgs`, appended
  after `--host 127.0.0.1` (llama.cpp takes the last value).
- **Failure:** `--host 0.0.0.0` (or `--webui`, `--slots`) in `brain.json` exposes the server on the LAN; completions
  still need the key, `/health` and DoS do not.
- **Fix:** allowlist extra flags, or also drop `--host`, `--port`, `--webui`, `--slots`, `--path`.

### 14-19. LOW
- **14** `TcpSyncTransport.kt:555`: initiator reads handshake msg 2 via `readFrame(inp)` (16 MiB) → a rogue host at the
  paired address forces a 16 MiB allocation per dial pre-auth. Pass `MAX_HANDSHAKE_FRAME`.
- **15** `TcpSyncTransport.kt:386-387, 482-485, 198`: responder persists the pairing before its confirmation is sent;
  if lost, retries are refused until a manual unpair. Allow re-pair with the same static key or commit after a final ack.
- **16** `DateParser.kt:477-485`: `1/2 kg`, `7/10` parsed as dates and stripped from the title. Reject slash pairs
  followed by a unit/quantity (reuse `RANGE_SUFFIX_RE`) or with first number > 31 / second > 12.
- **17** `DateParser.kt:288-297`: `sameWeekdayNextWeek` applies even with prefix `this`. With `this` + same weekday → today.
- **18** `DeskBackupService.kt:76-89`: recipient comes from plaintext `backup.json` once it exists; an edited/stale file
  makes nightly backups encrypt to a key the owner does not hold (only the weekly drill notices). Derive the recipient
  from the identity every run; warn on mismatch.
- **19** `sync/HeldSyncResolver.kt:48-51`: Retry lifts the quarantine but leaves `local_quarantine` rows; they linger
  after the events later apply normally. Route Retry through Accept/Discard or purge copies whose event id exists.

---

## Checked and found correct (no finding)
- **EventStore:** single-writer mutex + one transaction per `append`; seq gapless; hash = canonical header ‖ exact
  stored payload bytes (never re-serialized); remote own-node spoof rejected; > 24 h skew quarantines the node with a
  held copy; Accept re-verifies chain + hash.
- **Projector:** all timestamps from `event.hlc` (no clock reads in any projector); per-field LWW with strict `>`;
  `ItemDeleted` touches only `deleted`; undo-generated `ItemCreated` touches only `deleted = 0`; reminder cancel is a
  tombstone, undo schedule sets only `cancelled = 0`, `last_fired` max-merged; `ReminderFired` first inserts a
  placeholder that is never armable; `items.caps` is a conservative union; `clearSyncedReadModels()` touches no
  `local_*` table; action-queue projection is order-independent.
- **Undo:** pure `inverse()`; 30-day window; conflict on `current != after` writes a device-local warning only; a
  second undo of the same update conflicts; redo = undo of undo.
- **Capability policy** (`PlanDsl.kt:218-261`) matches §5 incl. EXTERNAL-local (untrusted → Deny, allowlist, Ask);
  approval re-runs the policy, Deny is never overridable, expired rows are refused and never auto-committed; saga
  compensation undoes completed Undoable events in reverse.
- **Planner context:** items, goals, projects, habits, plan blocks (caps from the source row), episodes/facts all go
  through `PlannerContextBuilder` (USER-only, empty caps rejected); Reader episodes carry `READER:*`; calendar fixed
  events carry SENSOR caps; the model `reply` is shown only for pure-read runs without code-built answers and is never
  resolved; `ask_user` text must be USER.
- **Sync:** Noise XXpsk3 order and PSK placement; both sides pin the static key; one-time, in-memory, 10-min PSK;
  PUSH node must equal HELLO node and every event's node; cursor never advances past held/rejected/quarantined;
  4 concurrent connections, 10 s handshake deadline, per-IP backoff, 30 s socket timeout; listener binds one LAN IPv4.
- **Desk security:** llama-server never attaches to a foreign server, binaries + model SHA-checked, fresh 32-byte API
  key passed via env; DPAPI CurrentUser scope with per-purpose entropy; `DbKeyMigration` crash-safe; logs carry
  ids/codes/counts only.
- **Reminders / DateParser / IST:** fixed +05:30 anchoring, missed occurrences skipped without loops, snooze is a
  separate one-shot, stale/early deliveries ignored; 31 Feb, `next Fri` on a Friday, midnight, `raat 12`, 12am/12pm,
  past-time roll-forward, late-night `kal` correct; no `java.*` in `commonMain`.
- **Night Mind:** job claim atomic, expired leases reclaimed, `idem_key` dedupes re-runs; age v1 (HKDF labels, header
  MAC, 64 KiB chunks, last-chunk flag, truncation refused) matches the spec; drill compares row counts, schema
  version, per-node chain heads and runs `integrity_check` (its gap is #1).
- **UI intents:** no direct writes to synced read models from UI/runtime; direct writes are device-local tables only
  (`local_cards_dismissed`, dead letters, nudges, reflex heads, eval cases); self-tests run on a temp profile.
