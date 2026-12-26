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
 * SOLID theme (owner, 2026-12-26): Saathi electric lime (#C8F031) on near-black, one accent per theme
 * plus its shades, neutral greys, opaque surfaces, no gradients; big rounded cards and bold numbers.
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
    /** Light: warm off-white, white cards, a dark lime accent (white text on it meets AA). */
    val Light = VfColors(
        isDark = false,
        bg = Color(0xFFF4F5F0),
        chrome = Color(0xFFEEEFE9),
        surface = Color(0xFFFFFFFF),
        raised = Color(0xFFFFFFFF),
        sunken = Color(0xFFEFF0EA),
        hover = Color(0x0B111111),
        border = Color(0xFFE2E3DC),
        borderStrong = Color(0xFFCBCDC3),
        text = Color(0xFF111111),
        textMuted = Color(0xFF50524A),
        textFaint = Color(0xFF5F6158),
        accent = Color(0xFF536E00),
        accentStrong = Color(0xFF445A00),
        accentSoft = Color(0xFFECEFE0),
        accentFaint = Color(0xFFCFD7B2),
        onAccent = Color(0xFFFFFFFF),
        success = Color(0xFF536E00),
        successSoft = Color(0xFFECEFE0),
        warning = Color(0xFF8A5A00),
        warningSoft = Color(0xFFF1EBE0),
        danger = Color(0xFFB4412F),
        dangerSoft = Color(0xFFF6E8E6),
        focusRing = Color(0xFF536E00),
        scrim = Color(0x66101010),
        shadow = Color(0x14101010),
        solid = Color(0xFFFFFFFF),
    )

    /** Dark (default): near-black, opaque greys, one electric-lime accent; text on lime is black. */
    val Dark = VfColors(
        isDark = true,
        bg = Color(0xFF0B0B0C),
        chrome = Color(0xFF0F0F11),
        surface = Color(0xFF141416),
        raised = Color(0xFF1C1C1F),
        sunken = Color(0xFF101012),
        hover = Color(0x0FFFFFFF),
        border = Color(0xFF26262A),
        borderStrong = Color(0xFF34343A),
        text = Color(0xFFF2F2F2),
        textMuted = Color(0xFF9A9AA0),
        textFaint = Color(0xFF8A8A91),
        accent = Color(0xFFC8F031),
        accentStrong = Color(0xFFB5DC1F),
        accentSoft = Color(0xFF2D331A), // lime at ~14 % over surface
        accentFaint = Color(0xFF4A561E), // lime at ~30 % over surface
        onAccent = Color(0xFF0B0B0C),
        success = Color(0xFFC8F031),
        successSoft = Color(0xFF2D331A),
        warning = Color(0xFFE8B860),
        warningSoft = Color(0xFF322B20),
        danger = Color(0xFFF08A7A),
        dangerSoft = Color(0xFF332524),
        focusRing = Color(0xFFC8F031),
        scrim = Color(0xB3000000),
        shadow = Color(0x66000000),
        solid = Color(0xFF1E1E21),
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
    val contentMax: Dp = 1080.dp
    /** Sidebar collapsed to icons (Desk windows narrower than [sidebarCollapseBelow]). */
    val sidebarRail: Dp = 72.dp
    val sidebarCollapseBelow: Dp = 1100.dp
    val dot: Dp = 6.dp
    val avatar: Dp = 28.dp
    val ring: Dp = 44.dp
    val ringL: Dp = 64.dp
    val accentBar: Dp = 3.dp
}

object VfRadius {
    val xs = RoundedCornerShape(4.dp)
    val s = RoundedCornerShape(8.dp)
    val m = RoundedCornerShape(12.dp)
    val l = RoundedCornerShape(20.dp)
    val xl = RoundedCornerShape(24.dp)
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
