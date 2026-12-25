package com.vaultflow.core

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.vaultflow.shared.connectors.CalendarSync
import com.vaultflow.shared.connectors.Connector
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorState
import com.vaultflow.shared.connectors.ConnectorStatus
import com.vaultflow.shared.connectors.DeviceSignals
import com.vaultflow.shared.connectors.Signal

/**
 * §10 Calendar connector over the on-device CalendarContract provider (READ_CALENDAR only). Google Calendar
 * is already synced onto the phone by Android, so this needs no network. Reads instances in
 * [CalendarSync.window] (today + 14 days): title, begin/end, attendee count. Skips all-day, "free" and
 * declined events (they must not block the planner). Titles are minimised and tagged SENSOR provenance
 * by the shared hub; provider ids are hashed (never stored).
 */
class CalendarConnector(private val context: Context) : Connector {
    override val id = ConnectorIds.CALENDAR
    override val permissions = listOf(Manifest.permission.READ_CALENDAR)
    override val purpose = "Meetings from your phone calendar, so the plan works around them"
    override val retentionMs = 14L * 86_400_000L

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    override suspend fun status(): ConnectorStatus =
        if (hasPermission()) ConnectorStatus(ConnectorState.READY) else ConnectorStatus(ConnectorState.NEEDS_PERMISSION, "calendar")

    override suspend fun pull(sinceMs: Long, nowMs: Long): List<Signal> {
        if (!hasPermission()) return emptyList()
        val (from, to) = CalendarSync.window(nowMs)
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from)
            ContentUris.appendId(it, to)
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.AVAILABILITY,
            CalendarContract.Instances.SELF_ATTENDEE_STATUS,
        )
        data class Row(val eventId: Long, val begin: Long, val end: Long, val title: String?)
        val rows = mutableListOf<Row>()
        context.contentResolver.query(uri, projection, null, null, CalendarContract.Instances.BEGIN + " ASC")?.use { c ->
            while (c.moveToNext() && rows.size < MAX_INSTANCES) {
                if (c.getInt(4) == 1) continue // all-day: informational, never a fixed block
                if (c.getInt(5) == CalendarContract.Events.AVAILABILITY_FREE) continue
                if (c.getInt(6) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue
                rows += Row(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3))
            }
        }
        val attendees = attendeeCounts(rows.map { it.eventId }.distinct())
        return rows.map { r ->
            DeviceSignals.calendarEvent("${r.eventId}|${r.begin}", r.title, r.begin, r.end, attendees[r.eventId] ?: 0, nowMs)
        }
    }

    /** One Attendees query for all events (counts only; names / emails are never read). */
    private fun attendeeCounts(eventIds: List<Long>): Map<Long, Int> {
        if (eventIds.isEmpty()) return emptyMap()
        val out = HashMap<Long, Int>()
        eventIds.chunked(200).forEach { chunk ->
            val sel = CalendarContract.Attendees.EVENT_ID + " IN (" + chunk.joinToString(",") { "?" } + ")"
            context.contentResolver.query(
                CalendarContract.Attendees.CONTENT_URI, arrayOf(CalendarContract.Attendees.EVENT_ID), sel,
                chunk.map { it.toString() }.toTypedArray(), null,
            )?.use { c -> while (c.moveToNext()) out.merge(c.getLong(0), 1, Int::plus) }
        }
        return out
    }

    private companion object {
        const val MAX_INSTANCES = 500
    }
}
