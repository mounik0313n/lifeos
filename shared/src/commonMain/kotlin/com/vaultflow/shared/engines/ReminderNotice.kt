package com.vaultflow.shared.engines

import com.vaultflow.shared.life.MedSchedule
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang

/**
 * P0-2: what a reminder notification says. Title = the task (or medication) it is for; text = when it is
 * due and its project. Built from the read models only (no new state). The lock screen never sees this:
 * the notification is VISIBILITY_PRIVATE with a public version of [S.REM_PUBLIC].
 *
 * [itemId] is the task to open on tap (null for medications and unknown reminders).
 */
data class ReminderNotice(
    val title: String,
    val text: String,
    val itemId: String?,
    val medication: Boolean,
)

object ReminderNotices {
    const val TITLE_MAX = 80
    const val PROJECT_MAX = 40

    /** Pure builder (unit-tested). [whenMs] is the due time (or scheduled fire time) shown; null = no time. */
    fun build(
        lang: UiLang,
        rawTitle: String?,
        whenMs: Long?,
        project: String?,
        nowMs: Long,
        medication: Boolean = false,
        itemId: String? = null,
        missed: Boolean = false,
    ): ReminderNotice {
        val time = whenMs?.takeIf { it > 0L }?.let { timeLabel(it, nowMs) }
        val due = time?.let { (if (missed) S.REM_WAS_DUE else S.REM_DUE_AT).of(lang).replace("{0}", it) }
        val proj = project?.let { clip(it, PROJECT_MAX) }?.takeIf { it.isNotEmpty() }
        val text = listOfNotNull(due, proj).joinToString(" · ").ifEmpty { (if (missed) S.REM_MISSED else S.REM_DUE).of(lang) }
        return ReminderNotice(title(rawTitle, lang), text, itemId?.takeIf { !medication }, medication)
    }

    /** One line, whitespace collapsed, at most [TITLE_MAX] chars ending in "…"; blank = "Reminder". */
    fun title(raw: String?, lang: UiLang): String = clip(raw.orEmpty(), TITLE_MAX).ifEmpty { S.REM_NOTICE.of(lang) }

    /** Reads the reminder, its task (+ project) or medication from the read models. Never throws. */
    fun load(db: VaultFlowDatabase, reminderId: String, lang: UiLang, nowMs: Long, missedAtMs: Long? = null): ReminderNotice =
        runCatching { loadOrThrow(db, reminderId, lang, nowMs, missedAtMs) }
            .getOrElse { build(lang, null, missedAtMs, null, nowMs, missed = missedAtMs != null) }

    private fun loadOrThrow(db: VaultFlowDatabase, reminderId: String, lang: UiLang, nowMs: Long, missedAtMs: Long?): ReminderNotice {
        val missed = missedAtMs != null
        val rem = db.vaultFlowQueries.selectReminderById(reminderId).executeAsOneOrNull()
            ?: return build(lang, null, missedAtMs, null, nowMs, missed = missed)
        val isMed = rem.channel == MedSchedule.CHANNEL || reminderId.startsWith(MedSchedule.REMINDER_PREFIX)
        if (isMed) {
            val med = rem.item_id?.let { db.lifeQueries.selectMedicationById(it).executeAsOneOrNull() }
            val label = med?.let { if (it.dose.isBlank()) it.name else "${it.name} ${it.dose}" }
            return build(lang, label, missedAtMs ?: rem.fire_at, null, nowMs, medication = true, missed = missed)
        }
        val item = rem.item_id?.let { db.vaultFlowQueries.selectItemById(it).executeAsOneOrNull() }
        val project = item?.project_id?.let { db.goalsQueries.selectProjectById(it).executeAsOneOrNull() }
            ?.takeIf { it.deleted == 0L }?.title
        val whenMs = missedAtMs ?: item?.due_at ?: rem.fire_at
        return build(lang, item?.title, whenMs, project, nowMs, itemId = item?.id, missed = missed)
    }

    /** "17:00" today, else "27/12 17:00" (IST). */
    internal fun timeLabel(ms: Long, nowMs: Long): String =
        if (IstFormatter.isSameLocalDay(ms, nowMs)) IstFormatter.formatTime(ms) else IstFormatter.formatShort(ms).removeSuffix(" IST")

    private fun clip(raw: String, max: Int): String {
        val one = raw.split('\n', '\r', '\t', ' ').filter { it.isNotEmpty() }.joinToString(" ")
            .filter { !it.isISOControl() }
        if (one.length <= max) return one
        var end = max - 1
        if (one[end - 1].isHighSurrogate()) end--
        return one.substring(0, end).trimEnd() + "…"
    }
}
