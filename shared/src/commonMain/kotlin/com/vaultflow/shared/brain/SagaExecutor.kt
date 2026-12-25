package com.vaultflow.shared.brain

import com.vaultflow.shared.events.Event
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import kotlinx.coroutines.CancellationException

/**
 * One saga step. [prepare] runs right before the step executes (so it sees the effects of the
 * previous steps) and returns the commands to append, or [EffectBuild.Invalid] to fail the saga.
 */
data class SagaStep(
    val label: String,
    val prepare: suspend () -> EffectBuild,
)

sealed interface SagaResult {
    val sagaId: Id

    data class Completed(
        override val sagaId: Id,
        val eventIds: List<String>,
        val reminders: List<Pair<String, Long>>,
    ) : SagaResult

    data class Failed(
        override val sagaId: Id,
        val failedStep: String,
        val code: String,
        /** Events appended by earlier steps that were compensated (undone) in reverse order. */
        val compensatedEventIds: List<String>,
        /** Events that could not be compensated (irreversible or undo conflict). */
        val uncompensatedEventIds: List<String>,
    ) : SagaResult
}

/**
 * ARCHITECTURE §6 SagaExecutor: runs steps in order, every event carrying `saga_id`; on the first
 * failure applies the compensation (pure `Command.Undo` of each completed Undoable event) in
 * reverse order, then reports `Failed`. Never writes outside `EventStore.append()`.
 */
class SagaExecutor(private val eventStore: EventStore) {
    suspend fun run(sagaId: Id, actor: Actor, steps: List<SagaStep>): SagaResult {
        val done = mutableListOf<Event>()
        val reminders = mutableListOf<Pair<String, Long>>()
        for (step in steps) {
            val failure: String? = try {
                when (val build = step.prepare()) {
                    is EffectBuild.Invalid -> build.code
                    is EffectBuild.Ready -> {
                        val outcomes = eventStore.append(build.commands, actor, sagaId)
                        done += outcomes.filterIsInstance<AppendOutcome.Applied>().map { it.event }
                        build.scheduledReminder?.let(reminders::add)
                        outcomes.firstOrNull { it !is AppendOutcome.Applied }?.let { "append_${it::class.simpleName}" }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "error:${e::class.simpleName}"
            }
            if (failure != null) return compensate(sagaId, actor, step.label, failure, done)
        }
        return SagaResult.Completed(sagaId, done.map { it.id.value }, reminders)
    }

    private suspend fun compensate(
        sagaId: Id,
        actor: Actor,
        failedStep: String,
        code: String,
        done: List<Event>,
    ): SagaResult.Failed {
        val compensated = mutableListOf<String>()
        val uncompensated = mutableListOf<String>()
        for (e in done.asReversed()) {
            if (e !is Event.Undoable) {
                uncompensated += e.id.value
                continue
            }
            val out = eventStore.append(listOf(Command.Undo(e.id)), actor, sagaId).single()
            if (out is AppendOutcome.Applied) compensated += e.id.value else uncompensated += e.id.value
        }
        return SagaResult.Failed(sagaId, failedStep, code, compensated, uncompensated)
    }
}
