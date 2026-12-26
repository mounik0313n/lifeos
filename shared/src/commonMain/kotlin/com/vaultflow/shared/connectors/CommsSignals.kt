package com.vaultflow.shared.connectors

import com.vaultflow.shared.jobs.sha256Hex
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Call-log metadata (owner decision 2026-12-26: read the call log on the phone, metadata only). Pure mapper used by
 * the Android `CallLogConnector`: direction, start time and duration, plus a contact key =
 * SHA-256(device salt | normalised number). The raw number is hashed in memory and never stored, logged or synced;
 * no name is read (CallLog's cached name comes from contacts and is ignored).
 */
object CallLogMapper {
    const val INCOMING = "incoming"
    const val OUTGOING = "outgoing"
    const val MISSED = "missed"
    const val REJECTED = "rejected"
    val DIRECTIONS = setOf(INCOMING, OUTGOING, MISSED, REJECTED)

    /** Hot-tier TTL: long enough for the 28-day patterns window. */
    const val RETENTION_MS = 30L * 86_400_000L

    /** Digits only; numbers longer than 10 digits keep the last 10 (drops +91 / 0 / 00 prefixes). Hidden numbers → "". */
    fun normalizeNumber(raw: String?): String {
        val digits = raw.orEmpty().filter { it in '0'..'9' }
        return if (digits.length > 10) digits.takeLast(10) else digits
    }

    /** 32 hex chars. The [salt] is device-local and random, so the key cannot be reversed by trying numbers off-device. */
    fun contactKey(salt: String, number: String?): String = sha256Hex("call|$salt|${normalizeNumber(number)}").take(32)

    fun signal(direction: String, startAtMs: Long, durationSec: Long, number: String?, salt: String): Signal {
        val key = contactKey(salt, number)
        return Signal(
            SignalIds.of(SignalKinds.CALL_LOG, "$startAtMs|$key|$direction"), ConnectorIds.CALL_LOG, SignalKinds.CALL_LOG, startAtMs,
            buildJsonObject {
                put("direction", direction)
                put("start_at", startAtMs)
                put("duration_sec", durationSec.coerceAtLeast(0L))
                put("contact_key", key)
            },
        )
    }
}

/**
 * Email metadata from the notification listener (owner decision 2026-12-26: no Gmail API). A notification from a
 * mail app counts as one `email.received{hour_bucket, app, count}`; its title and text are never read here, so the
 * subject, sender and body can never reach storage, sync or any planner context. Group summaries are skipped.
 */
object MailNotificationMeta {
    /** Package → short app label. Anything else is not a mail app. */
    val APPS: Map<String, String> = mapOf(
        "com.google.android.gm" to "gmail",
        "com.google.android.gm.lite" to "gmail",
        "com.microsoft.office.outlook" to "outlook",
        "com.yahoo.mobile.client.android.mail" to "yahoo",
        "ch.protonmail.android" to "proton",
        "com.samsung.android.email.provider" to "samsung",
        "com.android.email" to "email",
        "com.zoho.mail" to "zoho",
        "me.bluemail.mail" to "bluemail",
        "com.fsck.k9" to "k9",
        "net.thunderbird.android" to "thunderbird",
        "com.readdle.spark" to "spark",
    )

    private const val HOUR_MS = 3_600_000L
    private const val IST_OFFSET_MS = 19_800_000L // +05:30, no DST

    /** Start of the IST clock hour containing [ms] (UTC epoch ms). */
    fun istHourBucket(ms: Long): Long = (ms + IST_OFFSET_MS).floorDiv(HOUR_MS) * HOUR_MS - IST_OFFSET_MS

    fun isIstHourBucket(ms: Long): Boolean = (ms + IST_OFFSET_MS).mod(HOUR_MS) == 0L

    fun isMailApp(pkg: String): Boolean = pkg in APPS

    /** The metadata signal for [n], or null when it is not from a mail app (or is a group summary). Reads pkg + time only. */
    fun signal(n: RawNotification): Signal? {
        val app = APPS[n.pkg] ?: return null
        if (n.isGroupSummary) return null
        val bucket = istHourBucket(n.postedAt)
        return Signal(
            SignalIds.of(SignalKinds.EMAIL_RECEIVED, "${n.pkg}|${n.key}|${n.postedAt}"), ConnectorIds.NOTIFICATIONS, SignalKinds.EMAIL_RECEIVED, n.postedAt,
            buildJsonObject {
                put("hour_bucket", bucket)
                put("app", app)
                put("count", 1)
            },
        )
    }
}
