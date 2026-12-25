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
)
