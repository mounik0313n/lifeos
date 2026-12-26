package com.vaultflow.shared

/**
 * User-visible product name (owner decision 2026-12-26: both apps are "Saathi", meaning companion).
 * Only what people read changes: application ids, Kotlin packages, DB names, profile folders, signing and
 * sync protocol strings (`_vaultflow._tcp`, Noise prologue) keep the old internal name so an in-place
 * upgrade and pairing keep working.
 */
object AppBrand {
    const val NAME = "Saathi"

    /** The phone's encrypted byte-pipe app (the old "LINK"). */
    const val LINK_NAME = "Saathi Link"

    /** Short line under the name (sidebar header, splash, About). */
    const val TAGLINE = "Your private companion"
}
