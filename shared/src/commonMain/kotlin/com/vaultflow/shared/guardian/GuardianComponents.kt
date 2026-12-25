package com.vaultflow.shared.guardian

import com.vaultflow.shared.store.VaultFlowDatabase

/**
 * What Guardian may call on the shared runtime: ONLY existing safe paths (no direct read-model writes).
 * Implemented by `VaultFlowRuntime.guardianPorts()`.
 */
interface GuardianCorePorts {
    val deviceAffinity: String

    suspend fun database(): VaultFlowDatabase

    /** Re-runs every dead-lettered capture through the normal capture path. Returns how many are still failing. */
    suspend fun retryDeadLetters(): Int

    /** Existing interpreter path: appends `action.decided expired` for pending actions past `expires_at`. */
    suspend fun expireStaleApprovals(): Int

    /** `EventStore.rebuildFts()` — re-derives `items_fts` from `items`. */
    suspend fun rebuildFts()

    /** `EventStore.rebuildProjections()` on the live vault (only after a sandbox replay proved the log replays). */
    suspend fun rebuildProjections()

    /** Retrieval falls back to keyword + graph while degraded (embedder broken). */
    fun setSemanticDegraded(degraded: Boolean)

    /**
     * Slice 9b backups as the restore rung sees them: null = no backup service on this device, else
     * `verified:<backupId>` (latest backup whose restore drill passed) or `no_verified_backup`.
     */
    fun backupStatus(): String? = null
}

/** Explicit playbooks (no reflection). Every list is in ladder order: retry → restart → rebuild → degrade → restore. */
object GuardianComponents {
    /** Retry = re-check (transient failures heal here). */
    fun retry(label: String = "retry"): Rung = Rung(RungKind.RETRY, label) { RungOutcome.Done }

    /**
     * Restore rung. Restoring the LIVE vault is never automatic (it would overwrite the source of truth and
     * Slice 9b ships backup + sandbox restore drill only, no live-restore path), so this rung always reports
     * not-available and says whether a drill-verified backup exists for the owner to restore by hand.
     */
    fun restoreNotAvailable(backupStatus: () -> String? = { null }): Rung = Rung(RungKind.RESTORE, "restore_from_backup") {
        RungOutcome.NotAvailable("manual_only:${backupStatus() ?: "no_backup_service"}")
    }

    /**
     * Core components every platform has: event store, projections (+ FTS), capture queue, approvals,
     * reminders, sync quarantine. [rearmReminders] is the platform's `ReminderEngine.rearmAll()`.
     */
    fun core(
        ports: GuardianCorePorts,
        config: GuardianConfig,
        sandbox: (suspend () -> SandboxDb)?,
        probes: ProbeRunner?,
        rearmReminders: (suspend () -> Unit)?,
        syncWired: Boolean = false,
    ): List<GuardedComponent> {
        suspend fun checker() = InvariantChecker(ports.database(), ports.deviceAffinity, config, sandbox)
        return listOf(
            GuardedComponent(
                id = ComponentId.EVENT_STORE,
                check = { ctx -> checker().let { firstFailure(it.chainHeads(ctx.nowMs), it.hlcNotAhead(ctx.nowMs)) } },
                playbook = listOf(retry(), restoreNotAvailable(ports::backupStatus)),
            ),
            GuardedComponent(
                id = ComponentId.PROJECTIONS,
                check = { ctx ->
                    val c = checker()
                    val cheap = firstFailure(c.itemsCount(), c.ftsCount(), c.sampledReplay(ctx.cycle))
                    if (cheap is CheckResult.Fail || !ctx.deep || probes == null) cheap else when (val d = probes.rebuildCompare(ports.database())) {
                        is RebuildCompare.Match -> CheckResult.Ok((cheap as? CheckResult.Ok)?.metrics.orEmpty() + mapOf("deepEvents" to "${d.events}", "deepMs" to "${d.ms}"))
                        is RebuildCompare.Drift -> CheckResult.Fail("projection_drift", "sandbox_rebuild_compare", mapOf("tables" to d.tables.joinToString("+")))
                        is RebuildCompare.SandboxCorrupt -> CheckResult.Fail("sandbox_corrupt", d.code)
                    }
                },
                playbook = listOf(
                    retry(),
                    Rung(RungKind.REBUILD, "rebuild_derived") { fail ->
                        when (fail.errClass) {
                            "fts_count_mismatch" -> {
                                ports.rebuildFts()
                                RungOutcome.Done
                            }
                            // A broken sandbox copy says nothing about the live vault: never rebuild live for it.
                            "sandbox_corrupt" -> RungOutcome.Failed("sandbox_only")
                            else -> if (probes == null) {
                                RungOutcome.NotAvailable("no_sandbox")
                            } else if (probes.sandboxReplayOk(ports.database())) {
                                ports.rebuildProjections()
                                RungOutcome.Done
                            } else {
                                RungOutcome.Failed("sandbox_replay_failed")
                            }
                        }
                    },
                    restoreNotAvailable(ports::backupStatus),
                ),
            ),
            GuardedComponent(
                id = ComponentId.CAPTURE_QUEUE,
                check = { checker().deadLetters() },
                playbook = listOf(
                    Rung(RungKind.RETRY, "retry_dead_letters") {
                        ports.retryDeadLetters()
                        RungOutcome.Done
                    },
                ),
            ),
            GuardedComponent(
                id = ComponentId.APPROVALS,
                check = { ctx -> checker().actionQueueNotStuck(ctx.nowMs) },
                playbook = listOf(
                    Rung(RungKind.RETRY, "expire_stale_approvals") {
                        ports.expireStaleApprovals()
                        RungOutcome.Done
                    },
                ),
            ),
            GuardedComponent(
                id = ComponentId.REMINDERS,
                check = { ctx -> if (rearmReminders == null) CheckResult.Skipped("no_reminder_engine") else checker().remindersArmed(ctx.nowMs) },
                playbook = listOf(
                    retry(),
                    Rung(RungKind.RESTART, "rearm_all") {
                        if (rearmReminders == null) RungOutcome.NotAvailable("no_reminder_engine") else {
                            rearmReminders()
                            RungOutcome.Done
                        }
                    },
                ),
            ),
            GuardedComponent(
                id = ComponentId.SYNC,
                check = { ctx ->
                    val q = checker().quarantineAge(ctx.nowMs)
                    if (q is CheckResult.Fail || syncWired) q else CheckResult.Skipped("not_wired")
                },
                // Nothing safe to automate: the owner decides Accept / Discard on the clock-skew card.
                playbook = emptyList(),
            ),
        )
    }

    /**
     * A local loopback model server (chat model, embedder). [watch] decides whether it is expected to be up:
     * a server the owner never started or stopped on purpose is Skipped ("off"), never an incident.
     */
    fun service(
        id: ComponentId,
        watch: ServiceWatch,
        healthy: suspend () -> Boolean,
        restart: (suspend () -> Boolean)?,
        degrade: (suspend () -> Unit)?,
        recover: (suspend () -> Unit)?,
    ): GuardedComponent = GuardedComponent(
        id = id,
        check = { watch.check(healthy) },
        playbook = listOfNotNull(
            retry(),
            restart?.let { r -> Rung(RungKind.RESTART, "restart_server") { if (r()) RungOutcome.Done else RungOutcome.Failed("start_failed") } },
            degrade?.let { d ->
                Rung(RungKind.DEGRADE, "degrade") {
                    d()
                    RungOutcome.Done
                }
            },
        ),
        onRecovered = recover,
    )

    /**
     * A loop that must tick (work sensor): healthy while its last tick is within [slaMs]. [lastBeatMs] null =
     * not started (safe mode / not wired) → Skipped.
     */
    fun heartbeat(
        id: ComponentId,
        slaMs: Long,
        lastBeatMs: () -> Long?,
        restart: (suspend () -> Boolean)?,
        degrade: (suspend () -> Unit)? = null,
    ): GuardedComponent = GuardedComponent(
        id = id,
        check = { ctx ->
            val last = lastBeatMs()
            when {
                last == null -> CheckResult.Skipped("not_started")
                ctx.nowMs - last <= slaMs -> CheckResult.Ok(mapOf("ageSec" to "${(ctx.nowMs - last) / 1000L}"))
                else -> CheckResult.Fail("heartbeat_missed", "sla", mapOf("ageSec" to "${(ctx.nowMs - last) / 1000L}"))
            }
        },
        playbook = listOfNotNull(
            retry(),
            restart?.let { r -> Rung(RungKind.RESTART, "restart_loop") { if (r()) RungOutcome.Done else RungOutcome.Failed("restart_failed") } },
            degrade?.let { d ->
                Rung(RungKind.DEGRADE, "degrade") {
                    d()
                    RungOutcome.Done
                }
            },
        ),
    )
}
