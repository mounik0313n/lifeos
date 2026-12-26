package com.vaultflow.shared

import androidx.compose.ui.graphics.Color
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.tone
import com.vaultflow.shared.ui.theme.VfColors
import com.vaultflow.shared.ui.theme.VfPalette
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Saathi lime theme guard (owner 2026-12-26): WCAG AA contrast for the main text / surface pairs in dark and light, opaque
 * surfaces, and one accent hue (accent shades, INFO and AI tones share it). Pure maths, no UI.
 */
class VfContrastTest {
    private val palettes = listOf("dark" to VfPalette.Dark, "light" to VfPalette.Light)

    private fun lin(ch: Float): Double {
        val c = ch.toDouble()
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(c: Color): Double = 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)

    private fun ratio(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    /** HSV hue in degrees (0..360). */
    private fun hue(c: Color): Double {
        val r = c.red.toDouble()
        val g = c.green.toDouble()
        val b = c.blue.toDouble()
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        if (d == 0.0) return 0.0
        val h = when (mx) {
            r -> ((g - b) / d).mod(6.0)
            g -> (b - r) / d + 2
            else -> (r - g) / d + 4
        }
        return h * 60
    }

    private fun hueDistance(a: Double, b: Double): Double = abs(a - b).let { min(it, 360 - it) }

    private fun assertAa(name: String, fg: Color, bg: Color, minRatio: Double = 4.5) {
        val r = ratio(fg, bg)
        assertTrue(r >= minRatio, "$name contrast ${(r * 100).toInt() / 100.0} < $minRatio")
    }

    private fun surfaces(c: VfColors) = listOf(
        "bg" to c.bg, "chrome" to c.chrome, "surface" to c.surface, "raised" to c.raised,
        "sunken" to c.sunken, "solid" to c.solid, "accentSoft" to c.accentSoft,
    )

    @Test
    fun textOnEverySurfaceMeetsAa() {
        for ((theme, c) in palettes) {
            for ((sName, s) in surfaces(c)) {
                // textFaint (captions, hints) sits on neutral surfaces only, never on the lime-tinted accentSoft.
                val fgs = listOf("text" to c.text, "textMuted" to c.textMuted, "accent" to c.accent) +
                    if (sName == "accentSoft") emptyList() else listOf("textFaint" to c.textFaint)
                for ((fName, f) in fgs) {
                    assertAa("$theme $fName on $sName", f, s)
                }
            }
        }
    }

    @Test
    fun onAccentAndStatusPairsMeetAa() {
        for ((theme, c) in palettes) {
            assertAa("$theme onAccent on accent", c.onAccent, c.accent)
            assertAa("$theme onAccent on accentStrong", c.onAccent, c.accentStrong)
            for ((name, fg, soft) in listOf(Triple("success", c.success, c.successSoft), Triple("warning", c.warning, c.warningSoft), Triple("danger", c.danger, c.dangerSoft))) {
                assertAa("$theme $name on its soft", fg, soft)
                assertAa("$theme $name on surface", fg, c.surface)
                assertAa("$theme $name on raised", fg, c.raised)
                assertAa("$theme text on $name soft", c.text, soft)
                assertAa("$theme onAccent on $name (selected chip)", c.onAccent, fg)
            }
            for (t in Tone.entries) {
                val tc = c.tone(t)
                assertAa("$theme tone $t fg on bg", tc.fg, tc.bg)
            }
            // Non-text UI (focus ring, primary fill edge) needs 3:1 against the background.
            assertAa("$theme focus ring on bg", c.focusRing, c.bg, 3.0)
            assertAa("$theme accent fill on surface", c.accent, c.surface, 3.0)
        }
    }

    @Test
    fun saathiLimeOnNearBlack() {
        val d = VfPalette.Dark
        assertEquals(Color(0xFFC8F031), d.accent, "dark accent is the Saathi electric lime")
        assertEquals(Color(0xFF0B0B0C), d.bg, "dark background is near-black")
        // Text on lime is BLACK, with a lot of headroom over AA.
        assertAa("dark onAccent on accent", d.onAccent, d.accent, 7.0)
        assertTrue(luminance(d.onAccent) < 0.01, "dark onAccent must be near-black")
        // Light: the dark lime keeps white text and body contrast on white.
        val l = VfPalette.Light
        assertAa("light white on accent", Color.White, l.accent)
        assertAa("light accent on white", l.accent, Color.White)
    }

    @Test
    fun surfacesAreOpaqueAndThereIsOneAccentHue() {
        for ((theme, c) in palettes) {
            for ((sName, s) in surfaces(c)) assertEquals(1f, s.alpha, "$theme $sName must be opaque")
            val h = hue(c.accent)
            for ((name, shade) in listOf("accentStrong" to c.accentStrong, "accentSoft" to c.accentSoft, "accentFaint" to c.accentFaint, "focusRing" to c.focusRing)) {
                assertTrue(hueDistance(h, hue(shade)) < 15.0, "$theme $name is not a shade of the accent")
            }
            // INFO and AI are accent shades, not a second hue.
            assertEquals(c.tone(Tone.ACCENT), c.tone(Tone.INFO), "$theme INFO tone")
            assertEquals(c.tone(Tone.ACCENT), c.tone(Tone.AI), "$theme AI tone")
        }
    }
}
