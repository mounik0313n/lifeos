package com.vaultflow.shared.night

import com.vaultflow.shared.jobs.JobStatus

/**
 * Honest selftest label for a night run (QA 2026-12-25 §5). `PASS` only when every checked outcome is ok AND no
 * DAG step is still a placeholder; checks ok but some steps `not_implemented` / `unavailable` → `PARTIAL` with
 * the step kinds listed; any failed check → `FAIL`.
 */
object NightVerdict {
    const val PASS = "PASS"
    const val PARTIAL = "PARTIAL"
    const val FAIL = "FAIL"

    data class Verdict(val label: String, val missingSteps: List<String>)

    fun of(checksOk: Boolean, stepStatuses: Map<String, String>): Verdict {
        val missing = stepStatuses.filterValues { it == JobStatus.NOT_IMPLEMENTED || it == JobStatus.UNAVAILABLE }
            .map { (kind, status) -> "$kind:$status" }
            .sorted()
        val label = when {
            !checksOk -> FAIL
            missing.isNotEmpty() -> PARTIAL
            else -> PASS
        }
        return Verdict(label, missing)
    }
}
