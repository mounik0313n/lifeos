package com.vaultflow.shared.sync

import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase

/** A held / quarantined / rejected sync item or a ConflictNote, as shown in Sync status. Ids only. */
data class HeldSyncEntry(
    val kind: String,
    val scope: String,
    val messageCode: String,
    val createdAtMs: Long,
)

/**
 * Resolve actions for held sync state, behind an interface so H2 (Guardian) can replace the
 * implementation without touching the UI.
 *
 * [WarningHeldSyncResolver] (Slice 7b) is deliberately modest and honest about what it can do:
 * - `retry`: clears the device-local warning (for `skew_quarantine` this lifts the node quarantine) so
 *   the next session re-evaluates the peer's events. If the peer's clock is still > 24 h ahead, its
 *   events are quarantined again; held events are never force-applied here.
 *   For `sync_gap` / `sync_fork` (audit #9) it is "Resync from peer" ([SyncSession.resyncCursorFromStore]).
 *   For `sync_event_too_large` it only re-checks (the next session raises it again while the event exists).
 * - `dismiss`: hides the note. For `sync_rejected` the event is still not applied and the cursor
 *   still does not advance past it (the peer keeps re-sending it), so dismiss is "hide", not "drop".
 */
interface HeldSyncResolver {
    fun list(): List<HeldSyncEntry>
    suspend fun retry(entry: HeldSyncEntry)
    suspend fun dismiss(entry: HeldSyncEntry)
}

class WarningHeldSyncResolver(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) : HeldSyncResolver {
    private val kinds = listOf(
        EventStore.WARN_SKEW_QUARANTINE,
        SyncSession.WARN_SYNC_REJECTED,
        SyncConflictDetector.WARN_SYNC_CONFLICT,
        SyncSession.WARN_SYNC_GAP,
        SyncSession.WARN_SYNC_FORK,
        SyncSession.WARN_SYNC_EVENT_TOO_LARGE,
    )

    override fun list(): List<HeldSyncEntry> = kinds.flatMap { k ->
        database.syncQueries.selectActiveWarningsByKind(k).executeAsList().map {
            HeldSyncEntry(it.kind, it.scope, it.message_code, it.created_at)
        }
    }

    override suspend fun retry(entry: HeldSyncEntry) {
        when (entry.kind) {
            EventStore.WARN_SKEW_QUARANTINE -> eventStore.resolveQuarantine(entry.scope)
            SyncSession.WARN_SYNC_GAP, SyncSession.WARN_SYNC_FORK ->
                SyncSession.resyncCursorFromStore(database, entry.scope, clockNowMs())
            else -> resolve(entry)
        }
    }

    override suspend fun dismiss(entry: HeldSyncEntry) = resolve(entry)

    private fun resolve(entry: HeldSyncEntry) {
        require(entry.kind in kinds) { "not a sync warning" }
        database.vaultFlowQueries.resolveWarningByKindAndScope(clockNowMs(), entry.kind, entry.scope)
    }
}
