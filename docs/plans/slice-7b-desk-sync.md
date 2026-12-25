# Slice 7b — In-app Desk sync (LAN listener, pairing, triggers, conflict notes, status UI)

Date: 2026-12-25 · Spec: ARCHITECTURE §3, §9, §19, §20 · Builds on Slice 7 (protocol + Noise + TCP).

## Plan (as built)
- **Composition root:** `desk/Main.kt` builds `DeskSyncService` (desk/sync) and attaches its `SyncCoordinator`
  to the runtime as a `SyncTrigger`. Sync is **OFF by default** (`<profile>/sync.properties`).
- **Listener:** `DesktopTcpSyncServer` (shared desktopMain) binds ONE explicit IPv4 address. The address must
  come from `LanInterfaces.list()` (up, non-loopback, site-local IPv4), picked by the owner in the Sync tab.
  The server rejects the wildcard address in its `init` block. `loopbackMode` (127.0.0.1) exists only for
  selftests and tests: it is a constructor flag and is never read from settings. Default port 47811.
- **Pairing (§9):** Desk shows a QR plus the same text as a copyable code:
  `PairingQrPayload{nodeId, pubkeyHex (X25519 static), pskHex (one-time 32 B), lanHint "ip:port"}` (JSON).
  `PairingOfferBook` keeps the PSK in memory only, valid 10 min, single use; a new offer revokes the old one.
  `toString()` never prints the PSK.
  - The initiator (phone later, or the other Desk via "Pair with code") runs Noise XXpsk3 with the one-time
    PSK and checks that the responder's static key equals `pubkeyHex`.
  - It then sends `PAIR{node, sessionPskHex (fresh random 32 B), lanHint}` inside the encrypted channel.
    The responder consumes the offer, pins the key and stores the session PSK, then replies `PAIR_OK{node}`.
    Only after that does the initiator pin.
  - Later sessions use the per-peer session PSK. The responder picks the PSK from the initiator's static
    key (new `pskLookup` in `NoiseXXpsk3Handshake`, responder only, msg 3).
  - An unknown key with no active offer is refused (`NoisePeerRefusedException`).
- **Unpair** deletes the pin (`local_sync_peers`) and the session PSK (`local_sync_peer_secrets`) under the
  per-peer lock. The peer's next handshake fails.
- **Triggers (§9), `SyncCoordinator` (commonMain, phone-reusable):**
  - first contact at start;
  - 5 s debounce after any local append (`EventStore.onLocalAppend` → runtime → trigger);
  - every 15 min per peer;
  - `syncNow(reason)`;
  - exponential backoff after a failure: 30 s → 15 min cap, 0–25 % jitter; writes do not bypass it.
  - Time logic lives only in `tick(now)`; production calls it every 1 s.
  - A session loops rounds while a batch is full (500).
- **No concurrent sessions per peer:** `SyncPeerLocks` is shared by the dialer and the listener.
  - When two Desks dial each other at the same moment, the smaller node id answers an encrypted
    `BUSY{node}` and never waits. The larger node waits up to 10 s, because its own outgoing session gets
    BUSY and releases the lock.
  - BUSY is retried every 500 ms (up to 20 times) and is not counted as a failure.
- **Night Mind:** `VaultFlowRuntime.syncNow(reason)`. Step A2 of the 9b DAG now calls it as
  `syncNow("night_start")` through the new `NightWiring.syncNow`.
  - The step reports `unavailable` when sync is off, when no peer can be dialed (a phone dials Desk), or
    when a peer is unreachable. It reports `done` with counts otherwise.
- **Conflict UX (§9):** `SyncConflictDetector` runs on every applied remote event that has per-field
  `changes`. It writes a ConflictNote when this node changed the same field of the same entity within 60 s to
  a different value, and the remote change was not based on our value.
  - The note goes to device-local `local_warnings` (`kind=sync_conflict`, `scope=entity:id:field`,
    `code=sync_conflict:<field>:kept_<local|remote>`), the same place as `undo_conflict`.
  - LWW is unchanged.
- **Status UI:** a Desk **Sync** tab (Desk has no settings screen; this is the "Sync section"). It shows:
  - the listener: interface radio list, port, on/off, status;
  - the pairing QR (ZXing) with a copy-code button and an expiry countdown, plus "Pair with code";
  - peers with last seen, last ack seq, last session (reason / sent / received / held / error / failures /
    retry time), and Sync now and Unpair buttons;
  - the last served session;
  - held, quarantined and conflict notes with Retry and Dismiss, behind the `HeldSyncResolver` interface so
    H2 can replace it.
- **Storage:** `Sync.sq` plus migration **11.sqm** (additive). The coordinator assigned the numbers: 9 = Slice 9c, 10 = H2. SQLDelight rejects gaps, so `9.sqm` and `10.sqm` are comment-only **placeholders** that 9c and H2 replace on merge. Schema.version = 12:
  - `local_sync_identity` (Noise static key, in SQLCipher; H1 wraps it);
  - `local_sync_peer_secrets` (session PSK, lan_hint).
  - Neither table is synced or wiped by `rebuildProjections()`.
- **New dependency:** `com.google.zxing:core:3.5.4` (Desk only, pure Java).
  - 3.6.0 was 6 days old, so 3.5.4 (Nov 2025) was chosen.
  - Pinned in `libs.versions.toml`. SHA-256 recorded in `verification-metadata.xml` for the jar, its pom and
    `zxing-parent` pom.
  - Each hash was checked against the `.sha1` that Maven Central publishes (Central has no `.sha256` for
    these files): jar sha1 `955fcd6b…76a9` matched, sha256 `71de5d89…eb13`.
  - The signing key `F6CE9695C9318406` cannot be downloaded from any key server, so it was added to
    `ignored-keys`, the same as 40 existing entries. The checksums still apply.

## Wire protocol (frozen for the phone side)
- The prologue is `vf-sync-v1`.
- The handshake is `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s`, and the initiator is always the dialer.
- Frames are a 4-byte big-endian length followed by the bytes, at most 16 MiB. After the handshake, every
  frame is ChaChaPoly-encrypted with empty AD and carries JSON with `encodeDefaults=true`.
- **Pairing session** (uses the one-time PSK):
  1. initiator → `{"kind":"pair","node","sessionPskHex","lanHint"}`
  2. responder → `{"kind":"pair_ok","node"}`
  3. close.
- **Sync session** (uses the session PSK):
  1. initiator → `HELLO{node,lastAckHlc,lastAckSeq}`
  2. responder → `HELLO`, or `{"kind":"busy","node"}`, after which the initiator retries later
  3. initiator → `PUSH{fromNode,events[]}`
  4. responder → `ACK`
  5. responder → `PUSH`
  6. initiator → `ACK`
- A phone sends `lanHint:""` in PAIR. Desk then never dials it; the phone dials Desk.

## Scope table
| Bullet | Files | Tests | Status |
|---|---|---|---|
| Listener in composition root, OFF by default, settings port 47811 | desk/Main.kt, desk/sync/DeskSyncService.kt, DeskSyncSettings.kt | DeskSyncE2ETest (all) | DONE |
| Bind one chosen site-local IPv4 only, never 0.0.0.0; loopback selftest mode | DeskSyncService.resolveBindAddress, LanInterfaces, DesktopTcpSyncServer.init | `listenerNeverBindsWildcard`, ListenerBindGuardTest (+negative self-test) | DONE |
| Listener status shown | SyncPanel.kt | manual (UI) | DONE (visual check OWNER-PENDING) |
| Pairing QR (ZXing core) + text code + "Pair with code" | PairingQr.kt, SyncPanel.kt, TcpSyncPairing | `PairingQrTest` (encode→decode round trip), `pairThenWrite…` | DONE |
| PSK one-time, 10 min, single use, device-local, never logged | PairingOfferBook.kt, PairingQrPayload.toString | `expiredPskRefused`, `reusedPskRefused`, SyncCoordinatorTest.`pairingOfferIsOneTimeAndExpires` | DONE |
| Both sides pin keys in local_sync_peers | SyncKeyring.kt, KeyringResponderPolicy | `pair()` helper asserts both sides | DONE |
| Unpair → refused | DeskSyncService.unpair, SyncKeyring.unpair | `unpairedPeerRefused` (incl. a never-paired key) | DONE |
| Triggers: 15 min, 5 s after write, syncNow, backoff, no concurrent session | SyncCoordinator.kt, EventStore.onLocalAppend, runtime in-app sync block | SyncCoordinatorTest (6), `backoffOnFailureThenRecovers`, `simultaneousSyncFromBothSides…`, `liveTriggerLoop…` | DONE |
| syncNow for Night Mind | VaultFlowRuntime.syncNow, NightWiring.syncNow, NightMindRunner A2 | `nightMindStepA2SyncsAtNightStart`, NightMindE2ETest (A2 still `unavailable` w/o sync) | DONE |
| Conflict note (same field, 60 s, different values; LWW kept) | SyncConflictDetector.kt, SyncSession hook | `concurrentConflictingEdit…` (both sides, kept_local/kept_remote), `sequentialEditsAreNotConflicts` | DONE |
| Status UI: peers, last seen / ack seq, sent/received, held + Retry/Dismiss, Sync now, Unpair | SyncPanel.kt, HeldSyncResolver.kt | `concurrentConflicting…` (list + dismiss via service) | DONE (visual OWNER-PENDING) |
| Real two-process selftest `--phase sync` | desk/sync/SyncSelfTest.kt, DeskSelfTest.kt | `:desk:run --args="--selftest --profile <tmp> --phase sync"` | see timings |
| LAN (non-loopback) listener on the real Wi-Fi interface | — | — | OWNER-PENDING (Windows Firewall prompt: allow Java on **Private** networks only) |
| Phone side (CORE/LINK) | — | — | NOT IN SCOPE (checklist below) |

## Real counts and timings
- `:desk:test`: 14 tests (DeskSyncE2ETest 11, ListenerBindGuardTest 2, PairingQrTest 1), all PASS. Each E2E
  test takes about 1–3 s with real sockets and real SQLCipher file DBs.
- Shared tests: SyncCoordinatorTest 7 (commonTest), DesktopDbMigrationTest +1 (`previousVersionMigratesToLatestKeepingAllRowsAndAddsSyncTables`).
  The existing DeskToDeskSyncE2ETest (6) and NightMindE2ETest still pass.
- Full `check --no-daemon --rerun-tasks` on f7d426b plus this slice: **BUILD SUCCESSFUL in 10m 25s**, verifyWiring green, configuration cache reused. It was run again after merging 85b5a50 (see the commit).
- Two-process selftest `:desk:run --args="--selftest --profile <tmp> --phase sync"`: two JVMs, two SQLCipher profiles, 127.0.0.1.
  `DESK_SELFTEST_SYNC=PASS mode=two-process loopback=127.0.0.1 pair_ms=127 a_to_b_ms=1036 b_to_a_ms=51 conflict_ms=2048 conflict_a=sync_conflict:priority:kept_local conflict_b=sync_conflict:priority:kept_remote lww_priority=2 unpair_refused=true refused_ms=9 peer_exit=0`

## Phone checklist (next mobile slice; no phone code changed here)
- **androidLink:**
  - `PipeService` is a real byte pipe (signature permission, checks caller UID and signing certificate) and
    never parses or logs payloads;
  - NSD discovery of `_vaultflow._tcp` (Desk must also *advertise* it; Desk does not advertise yet, and the
    QR `lanHint` is the fallback);
  - a TCP socket to `lanHint`.
- **androidCore:**
  - `SyncBridgeClient` (AIDL) carrying the frames above;
  - a TCP-free `SyncPeerConnector` over the pipe (reuse `SyncCoordinator`, `SyncKeyring`, `PairingQrPayload`
    and the frame JSON). Port `TcpSyncPairing` and `tcpSyncRound` to a stream abstraction; today they are
    desktopMain only;
  - a ZXing scan screen with the `CAMERA` permission in CORE (decode only, ZXing core 3.5.4, no ML Kit).
- The phone sends `lanHint:""` and Desk never dials it. The phone's own triggers (WorkManager 15 min,
  debounce) reuse `SyncCoordinator`.
- Device test: phone ↔ laptop on the same Wi-Fi (`scripts/test-all.ps1` two-device stop point).

## Gaps (honest)
- **Not yet verified:**
  - Not run on a real LAN interface. All automated runs use 127.0.0.1; enabling LAN needs the owner and the
    firewall prompt.
  - No Desk NSD advertisement or discovery. If the Desk's DHCP address changes, the peer's stored `lanHint`
    goes stale and the owner must re-pair. There is no re-addressing yet.
- **Held events:**
  - "Retry" only clears the warning; for skew it lifts the quarantine.
  - "Dismiss" only hides the note. A rejected event still blocks that peer's cursor.
  - True accept or drop of held events is left to H2, behind `HeldSyncResolver`.
- **Pairing:**
  - If `PAIR_OK` is lost after the responder stored the peer, the initiator is not paired but the responder
    is. Unpair on the responder, then pair again.
- **Security:**
  - The identity key and session PSKs sit in the SQLCipher DB under the dev passphrase. H1 wraps them.
  - The selftest's pairing code passes over the child process's stdout pipe. It is never printed; the
    profiles are temporary and synthetic.
- **Trigger behaviour:**
  - Under continuous writes less than 5 s apart, the debounce keeps moving. The 15-min interval still fires.
  - The BUSY tie-break only resolves dial collisions between two Desks; a phone never listens.

## Hub files touched (merge attention)
- `VaultFlowRuntime.kt` (`// ---- in-app sync ----` block; one-line `onLocalAppend` at EventStore
  construction; `syncNow` in `effectiveNightWiring`)
- `EventStore.kt` (`onLocalAppend` constructor param)
- `NoiseXXpsk3.kt` (`psk` nullable for the responder plus `pskLookup`; official vectors still pass)
- `SyncProtocol.kt` (conflict hook, redacted `toString`)
- `TcpSyncTransport.kt` (rewritten; legacy constructors kept)
- `NightContracts.kt` / `NightMindRunner.kt` (A2)
- `DeskApp.kt` / `Main.kt` / `DeskSelfTest.kt`
- `desk/build.gradle.kts`, `libs.versions.toml`, `verification-metadata.xml`
- `DesktopDbMigrationTest.kt` (Schema.version 12; version asserts made relative)
- `11.sqm`, placeholders `9.sqm` and `10.sqm`
