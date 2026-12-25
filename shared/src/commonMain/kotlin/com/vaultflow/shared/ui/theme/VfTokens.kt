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
    val accent: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val success: Color,
    val successSoft: Color,
    val warning: Color,
    val warningSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val info: Color,
    val infoSoft: Color,
    /** "AI" accent: brain / companion / Reader content only. */
    val ai: Color,
    val aiSoft: Color,
    val focusRing: Color,
    val scrim: Color,
    val shadow: Color,
    /** Opaque popover surface (menus, toasts, command bar) — [surface] / [raised] may be translucent glass. */
    val solid: Color,
    /** Signature gradient (primary button, active nav, focus glow, now-line, Next-action label). */
    val gradA: Color,
    val gradB: Color,
    /** Glass top-edge highlight and hairline. */
    val highlight: Color,
    /** Aurora glow behind content (static, very low alpha). */
    val auroraA: Color,
    val auroraB: Color,
)

object VfPalette {
    val Light = VfColors(
        isDark = false,
        bg = Color(0xFFF6F6F9),
        chrome = Color(0xFFF1F1F5),
        surface = Color(0xFFFFFFFF),
        raised = Color(0xFFFFFFFF),
        sunken = Color(0xFFF0F1F5),
        hover = Color(0x0B1B1F2A),
        border = Color(0xFFE4E5EC),
        borderStrong = Color(0xFFD0D2DB),
        text = Color(0xFF12141A),
        textMuted = Color(0xFF555B6A),
        textFaint = Color(0xFF6E7483),
        accent = Color(0xFF6D3FE0),
        accentSoft = Color(0xFFF0EBFE),
        onAccent = Color(0xFFFFFFFF),
        success = Color(0xFF0E8F5E),
        successSoft = Color(0xFFE2F5EC),
        warning = Color(0xFFAD6A06),
        warningSoft = Color(0xFFFBF1DE),
        danger = Color(0xFFD12F3C),
        dangerSoft = Color(0xFFFCE8EA),
        info = Color(0xFF0B7FA3),
        infoSoft = Color(0xFFE2F5FA),
        ai = Color(0xFF8B3FD9),
        aiSoft = Color(0xFFF4EBFC),
        focusRing = Color(0xFF8B5CF6),
        scrim = Color(0x66101218),
        shadow = Color(0x140E1018),
        solid = Color(0xFFFFFFFF),
        gradA = Color(0xFF7C3AED),
        gradB = Color(0xFF0891B2),
        highlight = Color(0x00FFFFFF),
        auroraA = Color(0x148B5CF6),
        auroraB = Color(0x1222D3EE),
    )

    /** Dark-first: near-black base, translucent glass surfaces, one violet→cyan gradient. */
    val Dark = VfColors(
        isDark = true,
        bg = Color(0xFF07080C),
        chrome = Color(0xFF090A0F),
        surface = Color(0x0BFFFFFF),
        raised = Color(0x12FFFFFF),
        sunken = Color(0x07FFFFFF),
        hover = Color(0x0FFFFFFF),
        border = Color(0x17FFFFFF),
        borderStrong = Color(0x29FFFFFF),
        text = Color(0xFFEDEEF3),
        textMuted = Color(0xFFA3A8B7),
        textFaint = Color(0xFF7D8393),
        accent = Color(0xFFA78BFA),
        accentSoft = Color(0x268B5CF6),
        onAccent = Color(0xFFFFFFFF),
        success = Color(0xFF34D399),
        successSoft = Color(0x1F34D399),
        warning = Color(0xFFFBBF24),
        warningSoft = Color(0x1FFBBF24),
        danger = Color(0xFFF87171),
        dangerSoft = Color(0x21F87171),
        info = Color(0xFF22D3EE),
        infoSoft = Color(0x1C22D3EE),
        ai = Color(0xFFC4A5FF),
        aiSoft = Color(0x228B5CF6),
        focusRing = Color(0xFFA78BFA),
        scrim = Color(0xB3000000),
        shadow = Color(0x66000000),
        solid = Color(0xFF12131A),
        gradA = Color(0xFF8B5CF6),
        gradB = Color(0xFF22D3EE),
        highlight = Color(0x24FFFFFF),
        auroraA = Color(0x2E8B5CF6),
        auroraB = Color(0x1F22D3EE),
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
