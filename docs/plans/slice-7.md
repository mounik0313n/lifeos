# Slice 7 Plan — LINK + pairing + sync (Host sync engine + simulation)

Date: 2026-12-25
Spec refs: `docs/ARCHITECTURE.md` §3, §9, §19, §20

## Scope (host-verifiable now, zero new unverified deps)
- `shared/src/commonMain/kotlin/com/vaultflow/shared/sync/SyncProtocol.kt`:
  - `SyncMessage.Hello`, `SyncMessage.Push` (batch ≤ 500), `SyncMessage.Ack`.
  - `SyncSession`: builds delta batches by `seq > peerLastAckSeq`; applies batches via `EventStore.applyRemote()`.
  - **CRITICAL INVARIANT:** held events (seq gap, `prev_hash` fork, or clock-skew quarantine) **NEVER** advance `last_ack_seq` so the peer resends after resolution.
  - Updates `local_sync_peers` only with contiguous applied seq/hlc.
- `shared/src/commonTest/kotlin/com/vaultflow/shared/SyncSimulationTest.kt`:
  - Two-node in-process simulation with drops, duplicates, reorderings, partitions, and >24h skewed clocks.
  - Proves eventual convergence of valid nodes and strict quarantine + non-ADVANCING ACK for skewed/gapped nodes.

## Pending Owner / Hardware Items (never weakened or faked)
- **Noise `XXpsk3_25519_ChaChaPoly_BLAKE2s`** official test-vector implementation (requires pinned crypto dependency approval + vector verification).
- **ZXing core** QR scanner (`CAMERA` permission in CORE).
- **`androidLink`** `PipeService` + NSD `_vaultflow._tcp` + `INTERNET` permission (ONLY in `androidLink`).
- **Two-device LAN sync test** (phone ↔ laptop on same Wi-Fi).
