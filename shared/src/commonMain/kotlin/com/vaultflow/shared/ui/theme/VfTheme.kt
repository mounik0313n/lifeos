package com.vaultflow.shared.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** Theme override chosen in Settings. */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Typographic scale: display / title / body / label / mono, tight line heights, tabular numbers for times. */
data class VfType(
    val display: TextStyle,
    val headline: TextStyle,
    val title: TextStyle,
    val subtitle: TextStyle,
    val body: TextStyle,
    val bodyStrong: TextStyle,
    val bodySmall: TextStyle,
    val label: TextStyle,
    val overline: TextStyle,
    val caption: TextStyle,
    val mono: TextStyle,
    /** Times / counts: tabular figures so columns line up. */
    val time: TextStyle,
    /** Big bold dashboard numbers (stat tiles, rings). */
    val number: TextStyle = TextStyle(),
)

private const val TNUM = "tnum"

fun vfType(): VfType {
    val base = TextStyle(fontFamily = FontFamily.Default, letterSpacing = 0.sp)
    val mono = FontFamily.Monospace
    return VfType(
        display = base.copy(fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.035).em),
        headline = base.copy(fontSize = 21.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.02).em),
        title = base.copy(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.01).em),
        subtitle = base.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
        body = base.copy(fontSize = 14.sp, lineHeight = 20.sp),
        bodyStrong = base.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
        bodySmall = base.copy(fontSize = 13.sp, lineHeight = 18.sp),
        label = base.copy(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM),
        overline = base.copy(fontSize = 10.5.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.16.em),
        caption = base.copy(fontSize = 11.sp, lineHeight = 14.sp, fontFeatureSettings = TNUM),
        mono = base.copy(fontFamily = mono, fontSize = 12.sp, lineHeight = 16.sp, fontFeatureSettings = TNUM),
        time = base.copy(fontFamily = mono, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = TNUM, letterSpacing = (-0.01).em),
        number = base.copy(fontSize = 34.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = TNUM, letterSpacing = (-0.03).em),
    )
}
val LocalVfColors = staticCompositionLocalOf { VfPalette.Light }
val LocalVfType = staticCompositionLocalOf { vfType() }

/** Clock for "now" lines and greetings; null = unknown (no current-time line drawn). */
val LocalVfNowMs = staticCompositionLocalOf<Long?> { null }

/** True on narrow windows (phone, < 600 dp): bottom nav, single column, docked capture. Set by VaultFlowApp. */
val LocalVfCompact = androidx.compose.runtime.compositionLocalOf { false }

/** Accessors: `Vf.colors.accent`, `Vf.type.title`. */
object Vf {
    val compact: Boolean
        @Composable get() = LocalVfCompact.current

    val colors: VfColors
        @Composable get() = LocalVfColors.current
    val type: VfType
        @Composable get() = LocalVfType.current

    /** Solid accent brush. The name is kept from the old gradient so call sites compile; it is flat now. */
    val gradient: Brush
        @Composable get() = SolidColor(LocalVfColors.current.accent)

    /** Solid accent brush (see [gradient]). */
    val gradientH: Brush
        @Composable get() = SolidColor(LocalVfColors.current.accent)
}

private fun materialScheme(c: VfColors): ColorScheme {
    val scheme = if (c.isDark) darkColorScheme() else lightColorScheme()
    return scheme.copy(
        primary = c.accent,
        onPrimary = c.onAccent,
        primaryContainer = c.accentSoft,
        onPrimaryContainer = c.text,
        secondary = c.accent,
        onSecondary = c.onAccent,
        secondaryContainer = c.accentSoft,
        onSecondaryContainer = c.text,
        tertiary = c.accent,
        onTertiary = c.onAccent,
        background = c.bg,
        onBackground = c.text,
        surface = c.solid,
        onSurface = c.text,
        surfaceVariant = c.solid,
        onSurfaceVariant = c.textMuted,
        surfaceContainer = c.solid,
        surfaceContainerLow = c.solid,
        surfaceContainerHigh = c.solid,
        surfaceContainerHighest = c.solid,
        surfaceContainerLowest = c.solid,
        inverseSurface = c.text,
        inverseOnSurface = c.bg,
        outline = c.borderStrong,
        outlineVariant = c.border,
        error = c.danger,
        onError = c.onAccent,
        errorContainer = c.dangerSoft,
        onErrorContainer = c.text,
        scrim = c.scrim,
    )
}

private fun materialTypography(t: VfType): Typography = Typography(
    headlineLarge = t.display,
    headlineMedium = t.headline,
    headlineSmall = t.headline,
    titleLarge = t.headline,
    titleMedium = t.title,
    titleSmall = t.subtitle,
    bodyLarge = t.body,
    bodyMedium = t.body,
    bodySmall = t.bodySmall,
    labelLarge = t.bodyStrong,
    labelMedium = t.label,
    labelSmall = t.caption,
)

/**
 * Root theme. Follows the system light/dark setting unless [mode] overrides it. Also maps the tokens
 * onto MaterialTheme so any remaining Material component (menus, snackbars, checkboxes) matches.
 */
@Composable
fun VfTheme(mode: ThemeMode = ThemeMode.DARK, nowMs: Long? = null, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = if (dark) VfPalette.Dark else VfPalette.Light
    val type = vfType()
    CompositionLocalProvider(
        LocalVfColors provides colors,
        LocalVfType provides type,
        LocalVfNowMs provides nowMs,
    ) {
        MaterialTheme(colorScheme = materialScheme(colors), typography = materialTypography(type)) {
            CompositionLocalProvider(LocalContentColor provides colors.text, content = content)
        }
    }
}
