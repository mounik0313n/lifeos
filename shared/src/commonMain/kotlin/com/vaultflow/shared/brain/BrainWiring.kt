package com.vaultflow.shared.brain

import com.vaultflow.shared.brain.llm.BrainControl

/**
 * What a composition root hands to `VaultFlowRuntime` for Flow B. Desk passes
 * `LlmPlanner(LlamaCppExecutor)` + `LlmReader(LlamaCppExecutor)` + its `BrainControl`.
 * Without a wiring the runtime uses [UnconfiguredPlanner]: every request fails with
 * `planner_unavailable` (it never silently falls back to a fake).
 */
class BrainWiring(
    val planner: Planner,
    val reader: Reader,
    val control: BrainControl? = null,
    /** Slice 8d: static-check skill for Ask requests (`assistant`, or `assistant_desk` with EXTERNAL-local tools). */
    val skill: String = SkillRegistry.ASSISTANT,
    /**
     * Ask relay (proposed 2026-12-26): with an [UnconfiguredPlanner], Ask appends `ask.requested` for the paired
     * laptop instead of failing with `planner_unavailable` (phone). The laptop answers through its own gates.
     */
    val relayToPeer: Boolean = false,
)
