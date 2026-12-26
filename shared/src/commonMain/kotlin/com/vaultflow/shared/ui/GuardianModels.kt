package com.vaultflow.shared.ui

/** H2 Guardian / Repair screen state (Desk-first). Codes and counts only, never vault content. */
data class GuardianUiState(
    /** False on platforms where Guardian is not wired yet (Android in this build). */
    val available: Boolean = false,
    val safeMode: Boolean = false,
    val running: Boolean = false,
    val lastRunAtMs: Long? = null,
    val lastDurationMs: Long? = null,
    val lastDeepAtMs: Long? = null,
    val lastTrigger: String = "",
    val components: List<ComponentHealthUi> = emptyList(),
    val incidents: List<IncidentUi> = emptyList(),
    val probes: List<ProbeUi> = emptyList(),
    /** Capability flag: a sandbox [com.vaultflow.shared.guardian.ProbeRunner] is wired (Desk). False = no probes / Deep check rows. */
    val probesWired: Boolean = false,
    val peerWatchdog: String = "not wired (needs sync)",
    val message: String? = null,
)

data class ComponentHealthUi(
    val id: String,
    val label: String,
    /** GREEN | YELLOW | RED | GREY */
    val light: String,
    val detail: String,
    val suspect: Boolean = false,
    val rootCause: String? = null,
)

data class IncidentUi(
    val id: String,
    /** `ComponentId` name (= the `guardian` warning's scope). */
    val componentId: String,
    val component: String,
    val status: String,
    val tried: List<String>,
    val openedAtMs: Long,
    val fingerprint: String,
) {
    /** "X broken, tried A, B, C." (§14 escalation card text). */
    val summary: String
        get() = "$component broken, tried ${if (tried.isEmpty()) "nothing yet" else tried.joinToString(", ")}."
}

data class ProbeUi(val name: String, val status: String, val code: String, val ms: Long)

/** Capture whose persist failed (dead letter). Raw text is shown locally only, never logged. */
data class DeadLetterUi(val itemId: String, val preview: String, val attempts: Int, val lastError: String)

/** Remote node quarantined for clock skew, with its held events (audit #9 resolve path). */
data class QuarantineUi(val node: String, val held: Int, val aheadMin: Long)

sealed interface GuardianIntent : VaultFlowIntent {
    data object RunChecks : GuardianIntent
    data object RunDeepChecks : GuardianIntent
    data class Repair(val incidentId: String) : GuardianIntent
    data object RetryDeadLetters : GuardianIntent
    data class AcceptQuarantine(val node: String) : GuardianIntent
    data class DiscardQuarantine(val node: String) : GuardianIntent
    data object TrustClock : GuardianIntent
    data object LeaveSafeModeNextStart : GuardianIntent
}

/** Guardian screen capability gates (pure; host-tested). */
object GuardianGates {
    /** "Deep check (sandbox rebuild)" and the "Sandbox probes" section need a wired probe runner. */
    fun showsProbes(g: GuardianUiState): Boolean = g.probesWired
}
