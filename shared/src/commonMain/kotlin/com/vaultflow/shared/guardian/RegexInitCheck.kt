package com.vaultflow.shared.guardian

import com.vaultflow.shared.brain.ArgTime
import com.vaultflow.shared.brain.BrainGuardrails
import com.vaultflow.shared.brain.FriendlyTime
import com.vaultflow.shared.brain.PlanRefs
import com.vaultflow.shared.brain.ReplyComposer
import com.vaultflow.shared.brain.RoutingHints
import com.vaultflow.shared.brain.ToolCommandBuilder
import com.vaultflow.shared.brain.ToolSignatures
import com.vaultflow.shared.brain.selfupdate.StructuralTraceExtractor
import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.connectors.Minimize
import com.vaultflow.shared.connectors.SignalMinimizer
import com.vaultflow.shared.connectors.UpiNotificationParser
import com.vaultflow.shared.connectors.takeout.TakeoutPaths
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.SlotTemplates
import com.vaultflow.shared.guide.GuideAskRouter
import com.vaultflow.shared.health.HealthQuickLog
import com.vaultflow.shared.life.FoodCapture
import com.vaultflow.shared.life.LifeCapture
import com.vaultflow.shared.life.MedSchedule
import com.vaultflow.shared.memory.MemoryConsolidator
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.SchemaRepair
import com.vaultflow.shared.sync.SyncAddresses
import com.vaultflow.shared.ui.HumanFormat
import com.vaultflow.shared.voice.VoiceRouter
import com.vaultflow.shared.voice.VoiceText

data class RegexCheckResult(val ok: Int, val failed: List<String>) {
    /** `ok=<n> failed=<names|->` (names are object names, never content). */
    fun logLine(): String = "ok=$ok failed=${failed.joinToString(",").ifEmpty { "-" }}"
}

/**
 * Robustness audit 2026-12-26 (debug harness `REGEX_CHECK`): forces initialisation of every object / companion that
 * holds `Regex` vals, so an ICU-invalid pattern (valid on the JVM, a PatternSyntaxException on Android) shows up as a
 * named failure instead of silently killing the engine that first touches it. The build-time twin is
 * `verifyIcuSafeRegex`. Touching an object runs its initialiser once; a failed one is reported by name only.
 */
object RegexInitCheck {
    val targets: List<Pair<String, () -> Any>> = listOf(
        "DateParser" to { DateParser().parseAndStrip("call x tomorrow 5pm", 0L) },
        "RulesEngine" to { RulesEngine.Companion },
        "SignalMinimizer" to { SignalMinimizer },
        "Minimize" to { Minimize },
        "UpiNotificationParser" to { UpiNotificationParser },
        "BrainGuardrails" to { BrainGuardrails },
        "HealthQuickLog" to { HealthQuickLog },
        "FriendlyTime" to { FriendlyTime },
        "ReplyComposer" to { ReplyComposer },
        "RoutingHints" to { RoutingHints },
        "PlanRefs" to { PlanRefs },
        "ToolSignatures" to { ToolSignatures },
        "ArgTime" to { ArgTime },
        "ToolCommandBuilder" to { ToolCommandBuilder.Companion },
        "StructuralTraceExtractor" to { StructuralTraceExtractor.Companion },
        "TakeoutPaths" to { TakeoutPaths },
        "DeskSettingsCodec" to { DeskSettingsCodec },
        "SlotTemplates" to { SlotTemplates },
        "GuideAskRouter" to { GuideAskRouter },
        "FoodCapture" to { FoodCapture },
        "LifeCapture" to { LifeCapture },
        "MedSchedule" to { MedSchedule },
        "MemoryConsolidator" to { MemoryConsolidator.Companion },
        "Hlc" to { Hlc.Companion },
        "NodeId" to { NodeId },
        "SchemaRepair" to { SchemaRepair },
        "SyncAddresses" to { SyncAddresses },
        "HumanFormat" to { HumanFormat },
        "VoiceText" to { VoiceText },
        "VoiceRouter" to { VoiceRouter },
    )

    fun run(): RegexCheckResult {
        val failed = mutableListOf<String>()
        var ok = 0
        for ((name, touch) in targets) {
            // Throwable: an object whose initialiser threw surfaces as ExceptionInInitializerError / NoClassDefFoundError.
            if (runCatching { touch() }.isSuccess) ok++ else failed.add(name)
        }
        return RegexCheckResult(ok, failed)
    }
}
