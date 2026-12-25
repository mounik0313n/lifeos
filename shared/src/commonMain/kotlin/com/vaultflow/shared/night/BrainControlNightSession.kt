package com.vaultflow.shared.night

import com.vaultflow.shared.brain.llm.BrainControl
import com.vaultflow.shared.brain.llm.ServerStatus

/**
 * Night step D's LLM session over the existing [BrainControl] (Desk: DeskBrainControl → llama-server on
 * 127.0.0.1). If the server is already READY it is used as-is and left running; otherwise it is started
 * for the step and stopped again afterwards (only if this session started it and owns the process).
 */
class BrainControlNightSession(private val control: BrainControl) : NightBrainSession {
    private var startedHere = false

    override suspend fun acquire(): Boolean {
        if (control.status.value.server == ServerStatus.READY) return true
        val s = control.start()
        startedHere = s.server == ServerStatus.READY && !s.attached
        return s.server == ServerStatus.READY
    }

    override suspend fun release() {
        if (startedHere) {
            startedHere = false
            control.stop()
        }
    }
}
