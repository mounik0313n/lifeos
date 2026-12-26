package com.vaultflow.shared.ui.theme

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/**
 * VaultFlow design tokens. Every screen reads colour / type / spacing / shape / motion from here
 * (via [VfTheme]); screens use no ad-hoc hex colours or dp values.
 *
 * SOLID theme (owner, 2026-12-26: "dont use multicolor use solid use shades if needed"): one violet
 * accent per theme plus its shades, greys with a faint violet tint, opaque surfaces, no gradients.
 * Status colours (success / warning / danger) are muted and appear only where they mean something;
 * "info" and "AI" content use the accent (see `Tone`), never a second hue.
 * Contrast pairs are checked by `VfContrastTest` (WCAG AA).
 */
data class VfColors(
    val isDark: Boolean,
    /** App background (behind content). */
    val bg: Color,
    /** Sidebar / window chrome. */
    val chrome: Color,
    /** Default content surface (cards, rows). */
    val surface: Color,
    /** Raised surface (hero card, popovers, command bar). */
    val raised: Color,
    /** Sunken surface (inputs, tracks, skeletons). */
    val sunken: Color,
    /** Hover / pressed overlay. */
    val hover: Color,
    val border: Color,
    val borderStrong: Color,
    val text: Color,
    val textMuted: Color,
    val textFaint: Color,
    /** The one accent colour (links, selected states, primary fill). */
    val accent: Color,
    /** Pressed / hovered primary fill. */
    val accentStrong: Color,
    /** Accent-tinted surface (selected chips, soft buttons, active nav). */
    val accentSoft: Color,
    /** Accent hairline / border. */
    val accentFaint: Color,
    val onAccent: Color,
    val success: Color,
    val successSoft: Color,
    val warning: Color,
    val warningSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val focusRing: Color,
    val scrim: Color,
    val shadow: Color,
    /** Opaque popover surface (menus, toasts, command bar). */
    val solid: Color,
)

object VfPalette {
    val Light = VfColors(
        isDark = false,
        bg = Color(0xFFF6F6F9),
        chrome = Color(0xFFEFEFF4),
        surface = Color(0xFFFFFFFF),
        raised = Color(0xFFFFFFFF),
        sunken = Color(0xFFF1F1F6),
        hover = Color(0x0B1B1F2A),
        border = Color(0xFFE3E3EC),
        borderStrong = Color(0xFFCDCDD9),
        text = Color(0xFF14141B),
        textMuted = Color(0xFF545466),
        textFaint = Color(0xFF686879),
        accent = Color(0xFF6D3FE0),
        accentStrong = Color(0xFF5A2EC8),
        accentSoft = Color(0xFFEFEAFD),
        accentFaint = Color(0xFFD8CCFA),
        onAccent = Color(0xFFFFFFFF),
        success = Color(0xFF277051),
        successSoft = Color(0xFFE5F2EB),
        warning = Color(0xFF8C5E0E),
        warningSoft = Color(0xFFF8EFDD),
        danger = Color(0xFFB53B46),
        dangerSoft = Color(0xFFFBEAEB),
        focusRing = Color(0xFF6D3FE0),
        scrim = Color(0x66101218),
        shadow = Color(0x140E1018),
        solid = Color(0xFFFFFFFF),
    )

    /** Dark (default): near-black greys with a faint violet tint, opaque surfaces, one violet accent. */
    val Dark = VfColors(
        isDark = true,
        bg = Color(0xFF0E0E13),
        chrome = Color(0xFF111117),
        surface = Color(0xFF16161D),
        raised = Color(0xFF1C1C25),
        sunken = Color(0xFF121218),
        hover = Color(0x0FFFFFFF),
        border = Color(0xFF272732),
        borderStrong = Color(0xFF363644),
        text = Color(0xFFECECF3),
        textMuted = Color(0xFFA7A7B8),
        textFaint = Color(0xFF8A8A9E),
        accent = Color(0xFFA78BFA),
        accentStrong = Color(0xFF8D6FF0),
        accentSoft = Color(0xFF262037),
        accentFaint = Color(0xFF3D3466),
        onAccent = Color(0xFF140F26),
        success = Color(0xFF7CC4A4),
        successSoft = Color(0xFF182722),
        warning = Color(0xFFDDB66E),
        warningSoft = Color(0xFF2B2519),
        danger = Color(0xFFEC8F8F),
        dangerSoft = Color(0xFF2F1C1F),
        focusRing = Color(0xFFA78BFA),
        scrim = Color(0xB3000000),
        shadow = Color(0x66000000),
        solid = Color(0xFF1E1E28),
    )
}
/** 4-pt spacing scale. */
object VfSpace {
    val xxs: Dp = 2.dp
    val xs: Dp = 4.dp
    val s: Dp = 8.dp
    val m: Dp = 12.dp
    val l: Dp = 16.dp
    val xl: Dp = 20.dp
    val xxl: Dp = 24.dp
    val xxxl: Dp = 32.dp
    val huge: Dp = 48.dp
}

/** Fixed sizes used by the kit (touch targets, rails, gutters). */
object VfSize {
    val hairline: Dp = 1.dp
    val focusRing: Dp = 2.dp
    val iconXs: Dp = 14.dp
    val iconS: Dp = 16.dp
    val iconM: Dp = 18.dp
    val iconL: Dp = 22.dp
    /** Minimum touch target on phone. */
    val touch: Dp = 48.dp
    /** Control height on Desk. */
    val control: Dp = 34.dp
    val controlS: Dp = 28.dp
    val rowMin: Dp = 44.dp
    val sidebar: Dp = 208.dp
    val inspector: Dp = 320.dp
    val timeGutter: Dp = 56.dp
    val contentMax: Dp = 920.dp
    val dot: Dp = 6.dp
    val avatar: Dp = 28.dp
    val ring: Dp = 44.dp
    val ringL: Dp = 64.dp
    val accentBar: Dp = 3.dp
}

object VfRadius {
    val xs = RoundedCornerShape(4.dp)
    val s = RoundedCornerShape(6.dp)
    val m = RoundedCornerShape(8.dp)
    val l = RoundedCornerShape(14.dp)
    val xl = RoundedCornerShape(20.dp)
    val pill = RoundedCornerShape(percent = 50)
}

/** Motion: short tweens / springs, 120–220 ms. */
object VfMotion {
    const val FAST_MS = 120
    const val BASE_MS = 180
    const val SLOW_MS = 220

    fun <T> fast(): FiniteAnimationSpec<T> = tween(FAST_MS, easing = FastOutSlowInEasing)
    fun <T> base(): FiniteAnimationSpec<T> = tween(BASE_MS, easing = FastOutSlowInEasing)
    fun <T> slow(): FiniteAnimationSpec<T> = tween(SLOW_MS, easing = FastOutSlowInEasing)

    /** List insert / remove placement (LazyColumn `animateItem`). */
    val listPlacement: FiniteAnimationSpec<IntOffset> =
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)

    /** Card expand / collapse (`animateContentSize`). */
    val expand: FiniteAnimationSpec<IntSize> =
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
}
