package com.vaultflow.shared.life

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.guide.GuideMedDoseSource
import com.vaultflow.shared.guide.GuideMedsPort
import com.vaultflow.shared.guide.GuidePorts
import com.vaultflow.shared.guide.GuideTimeSlotSource
import com.vaultflow.shared.guide.GuideTimeSlotsPort
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/**
 * Final audit 2026-12-26: the Guide's meds and time-slot ports over the life read models. They were left at the
 * no-op defaults when the lanes merged, so "what should I do now" never showed a due dose or the current
 * ideal-week slot. Read models only; [GuideMedsPort.markTaken] appends ONE `RecordDose` event (same command
 * the Life screen and the notification Done use).
 */
class LifeGuidePorts(private val database: VaultFlowDatabase, private val eventStore: EventStore) {
    private val life get() = database.lifeQueries

    val meds: GuideMedsPort = object : GuideMedsPort {
        override fun dosesToday(nowMs: Long): List<GuideMedDoseSource> {
            val from = dayStart(nowMs)
            val to = from + DAY_MS
            val stated = life.selectDosesBetween(from, to).executeAsList().map { it.med_id to it.slot_at }.toSet()
            return life.selectLiveMedications().executeAsList().mapNotNull { row ->
                Med.from(row)?.takeIf { it.active }?.let { it to EventCodec.decodeCaps(row.caps) }
            }.flatMap { (m, caps) ->
                // A taken OR skipped statement means the dose is handled: the Guide stops asking.
                MedSchedule.slots(m, from, to).map { slot ->
                    GuideMedDoseSource(LifeCommand.doseId(m.id, slot), m.label, slot, (m.id to slot) in stated, caps.ifEmpty { USER_CAPS })
                }
            }
        }

        override suspend fun markTaken(doseId: String, nowMs: Long): Boolean {
            val rest = doseId.removePrefix(DOSE_PREFIX).takeIf { it != doseId } ?: return false
            val cut = rest.lastIndexOf(':').takeIf { it > 0 } ?: return false
            val medId = rest.substring(0, cut)
            val slot = rest.substring(cut + 1).toLongOrNull() ?: return false
            val med = life.selectMedicationById(medId).executeAsOneOrNull()?.let(Med::from)?.takeIf { it.active } ?: return false
            if (slot > nowMs + 60L * 60_000L || slot !in MedSchedule.slots(med, slot, slot + 1)) return false
            eventStore.append(listOf(LifeCommand.RecordDose(medId, slot, taken = true, at = nowMs)), Actor.USER)
            return true
        }
    }

    val slots: GuideTimeSlotsPort = object : GuideTimeSlotsPort {
        override fun slotsToday(nowMs: Long): List<GuideTimeSlotSource> {
            val date = IstTime.toLocalDateTime(nowMs).date
            val from = dayStart(nowMs)
            return DayPlanService.slotTemplatesOf(life).filter { it.appliesOn(date) }.map {
                GuideTimeSlotSource(it.id, it.label, it.area, from + it.startMin * 60_000L, from + it.endMin * 60_000L)
            }
        }
    }

    /** Personal patterns why-hint. Every call passes nowMs explicitly, so the engines' own clocks are never read. */
    private val patternsService by lazy {
        com.vaultflow.shared.patterns.PatternsService(database, eventStore, CoachEngine(database, eventStore, { 0L }), { 0L })
    }
    val patterns: com.vaultflow.shared.guide.GuidePatternsPort = com.vaultflow.shared.guide.GuidePatternsPort { now -> patternsService.guideHint(now) }

    fun ports(): GuidePorts = GuidePorts(meds = meds, slots = slots, patterns = patterns)

    private fun dayStart(nowMs: Long): Long = IstTime.toEpochMs(LocalDateTime(IstTime.toLocalDateTime(nowMs).date, LocalTime(0, 0)))

    private companion object {
        const val DAY_MS = 86_400_000L
        const val DOSE_PREFIX = "dose:"
        val USER_CAPS = listOf(com.vaultflow.shared.model.CapSource.USER)
    }
}

