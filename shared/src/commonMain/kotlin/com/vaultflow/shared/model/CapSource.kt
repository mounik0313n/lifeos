package com.vaultflow.shared.model

import kotlinx.serialization.Serializable

/**
 * Provenance tags carried in the event envelope (`events.caps`).
 * `items.caps` is derived as the sorted union of all contributing events' caps.
 */
@Serializable
data class CapSource(val tag: String) : Comparable<CapSource> {
    init {
        require(tag.isNotBlank()) { "CapSource tag must not be blank" }
    }

    override fun compareTo(other: CapSource): Int = tag.compareTo(other.tag)

    val isUser: Boolean get() = tag == USER_TAG

    companion object {
        const val USER_TAG = "USER"
        val USER = CapSource(USER_TAG)
        val OCR = CapSource("OCR")
        /** Android share sheet ("Share to Saathi"): text from another app, untrusted like a note (never planner context). */
        val SHARE = CapSource("SHARE")

        fun notif(pkg: String): CapSource = CapSource("NOTIF:$pkg")
        fun note(id: String): CapSource = CapSource("NOTE:$id")
        fun reader(schema: String): CapSource = CapSource("READER:$schema")

        fun merge(a: Collection<CapSource>, b: Collection<CapSource>): List<CapSource> =
            (a + b).distinct().sorted()

        fun isTrustedOnly(caps: Collection<CapSource>): Boolean =
            caps.isNotEmpty() && caps.all { it.isUser }
    }
}
