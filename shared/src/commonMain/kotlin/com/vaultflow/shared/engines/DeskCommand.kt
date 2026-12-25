package com.vaultflow.shared.engines

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.night.GoodnightResult
import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.VaultFlowRuntime

/** Hotkey command-bar input (Slice 6). Plain text = capture; `/x` = command. */
sealed interface DeskCommand {
    data object Empty : DeskCommand
    data class Capture(val text: String) : DeskCommand
    data object Replan : DeskCommand
    data object Focus : DeskCommand
    data object Done : DeskCommand
    data class Ask(val text: String) : DeskCommand
    data object Goodnight : DeskCommand // Slice 9b `/goodnight`

    /** Slice 10 (Desk voice): start a toggle-mode voice recording from the bar. */
    data object Voice : DeskCommand
    data class Unknown(val name: String) : DeskCommand
}

object DeskCommandParser {
    fun parse(input: String): DeskCommand {
        val t = input.trim()
        if (t.isEmpty()) return DeskCommand.Empty
        if (!t.startsWith("/")) return DeskCommand.Capture(t)
        val name = t.drop(1).substringBefore(' ').lowercase()
        val rest = t.drop(1).substringAfter(' ', "").trim()
        return when (name) {
            "plan" -> DeskCommand.Replan
            "focus" -> DeskCommand.Focus
            "done" -> DeskCommand.Done
            "ask" -> DeskCommand.Ask(rest)
            "goodnight" -> DeskCommand.Goodnight // Slice 9b
            "voice" -> DeskCommand.Voice
            else -> DeskCommand.Unknown(name)
        }
    }
}

data class DeskCommandResult(
    val message: String,
    val ok: Boolean,
    /** True when the bar can close (e.g. after a capture). */
    val close: Boolean,
)

/**
 * Executes command-bar input against the shared runtime. Honest about what is not wired:
 * - `/done`: marks the CURRENT plan block done via the Slice 5a `doneBlock` path (undoable
 *   `plan.block.progress` + task done + re-plan trigger); with no current block, nothing changes.
 * - `/ask`: forwards only if an [askBridge] (real brain, Slice 8a/8c) is supplied; Desk passes none.
 */
class DeskCommandHandler(
    private val runtime: VaultFlowRuntime,
    private val currentFocusTarget: () -> FocusTarget?,
    private val startFocus: (FocusTarget) -> Boolean,
    private val askBridge: (suspend (String) -> String)? = null,
    private val onBlockDone: (blockId: String) -> Unit = {},
    /** Slice 10: starts a voice recording (Desk); null = voice not available on this platform. */
    private val voiceBridge: (() -> String)? = null,
) {
    suspend fun execute(input: String): DeskCommandResult = when (val cmd = DeskCommandParser.parse(input)) {
        DeskCommand.Empty -> DeskCommandResult("Type to capture, or /plan /focus /done /ask", ok = false, close = false)
        is DeskCommand.Capture -> {
            runtime.submitCapture(raw = cmd.text, source = SOURCE_HOTKEY, caps = listOf(CapSource.USER))
            DeskCommandResult("Captured: ${cmd.text.take(48)}", ok = true, close = true)
        }
        DeskCommand.Replan -> {
            val out = runtime.replanToday()
            DeskCommandResult(if (out.changed) "Re-planned today" else "Plan unchanged", ok = true, close = true)
        }
        DeskCommand.Focus -> {
            val target = currentFocusTarget()
            when {
                target == null -> DeskCommandResult("No plan block right now. Use /plan first.", ok = false, close = false)
                startFocus(target) -> DeskCommandResult("Focus: ${target.title.take(48)}", ok = true, close = true)
                else -> DeskCommandResult("That block has already ended.", ok = false, close = false)
            }
        }
        DeskCommand.Done -> {
            val target = currentFocusTarget()
            if (target == null) {
                DeskCommandResult("No plan block right now. Nothing changed.", ok = false, close = false)
            } else {
                when (val r = runtime.doneBlock(target.blockId)) {
                    is PlanEditResult.Applied -> {
                        onBlockDone(target.blockId)
                        DeskCommandResult("Done: ${target.title.take(48)}", ok = true, close = true)
                    }
                    is PlanEditResult.Rejected -> DeskCommandResult("Not done: ${r.reason}", ok = false, close = false)
                }
            }
        }
        is DeskCommand.Ask -> {
            val bridge = askBridge
            when {
                cmd.text.isEmpty() -> DeskCommandResult("Usage: /ask <question>", ok = false, close = false)
                bridge == null -> DeskCommandResult("Brain not connected yet (Slice 8a/8c). Nothing was sent.", ok = false, close = false)
                else -> DeskCommandResult(bridge(cmd.text), ok = true, close = false)
            }
        }
        DeskCommand.Goodnight -> when (val out = runtime.goodnight()) { // Slice 9b
            null -> DeskCommandResult("Night Mind not available here.", ok = false, close = false)
            is GoodnightResult.Ran -> DeskCommandResult("Night run: ${out.run.status}", ok = true, close = true)
            is GoodnightResult.AlreadyRan -> DeskCommandResult("Tonight already ran (${out.run.status}).", ok = true, close = true)
        }
        DeskCommand.Voice -> {
            val bridge = voiceBridge
            if (bridge == null) DeskCommandResult("Voice is not available here.", ok = false, close = false) else DeskCommandResult(bridge(), ok = true, close = false)
        }
        is DeskCommand.Unknown -> DeskCommandResult("Unknown command /${cmd.name}. Try /plan /focus /done /ask /goodnight /voice", ok = false, close = false)
    }

    companion object {
        const val SOURCE_HOTKEY = "desk_hotkey"
    }
}
