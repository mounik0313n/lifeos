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
)

object VfPalette {
    val Light = VfColors(
        isDark = false,
        bg = Color(0xFFF7F7F9),
        chrome = Color(0xFFF0F0F3),
        surface = Color(0xFFFFFFFF),
        raised = Color(0xFFFFFFFF),
        sunken = Color(0xFFF1F2F5),
        hover = Color(0x0B1B1F2A),
        border = Color(0xFFE6E7EC),
        borderStrong = Color(0xFFD3D5DC),
        text = Color(0xFF15171C),
        textMuted = Color(0xFF5C6270),
        textFaint = Color(0xFF969CA8),
        accent = Color(0xFF4F56E8),
        accentSoft = Color(0xFFEDEEFD),
        onAccent = Color(0xFFFFFFFF),
        success = Color(0xFF15A06A),
        successSoft = Color(0xFFE4F5ED),
        warning = Color(0xFFC07A0B),
        warningSoft = Color(0xFFFBF1DE),
        danger = Color(0xFFD93F45),
        dangerSoft = Color(0xFFFCE9E9),
        info = Color(0xFF2B7FD8),
        infoSoft = Color(0xFFE6F0FB),
        ai = Color(0xFF9440DC),
        aiSoft = Color(0xFFF4EBFC),
        focusRing = Color(0xFF7C82F2),
        scrim = Color(0x66101218),
        shadow = Color(0x140E1018),
    )

    val Dark = VfColors(
        isDark = true,
        bg = Color(0xFF0F1013),
        chrome = Color(0xFF0B0C0E),
        surface = Color(0xFF16181C),
        raised = Color(0xFF1C1E24),
        sunken = Color(0xFF121317),
        hover = Color(0x10FFFFFF),
        border = Color(0xFF25282F),
        borderStrong = Color(0xFF353942),
        text = Color(0xFFE9EAEE),
        textMuted = Color(0xFF9DA2AD),
        textFaint = Color(0xFF656B78),
        accent = Color(0xFF8A8FFF),
        accentSoft = Color(0xFF23253F),
        onAccent = Color(0xFF0E0F1A),
        success = Color(0xFF3CC686),
        successSoft = Color(0xFF14291F),
        warning = Color(0xFFE6AA45),
        warningSoft = Color(0xFF2C2314),
        danger = Color(0xFFF06A6E),
        dangerSoft = Color(0xFF2E181A),
        info = Color(0xFF5AAEF7),
        infoSoft = Color(0xFF142330),
        ai = Color(0xFFC58BFF),
        aiSoft = Color(0xFF251B34),
        focusRing = Color(0xFF9BA0FF),
        scrim = Color(0x99000000),
        shadow = Color(0x66000000),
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
    val sidebar: Dp = 228.dp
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
    val l = RoundedCornerShape(12.dp)
    val xl = RoundedCornerShape(16.dp)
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
