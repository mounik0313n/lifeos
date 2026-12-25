package com.vaultflow.shared.ui.i18n

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf

/** The UI language of the current composition (provided by `VaultFlowApp` from the owner's profile). */
val LocalUiLang = staticCompositionLocalOf { UiLang.EN }

/** [key] in the current UI language (English fallback), with `{0}`… replaced by [args]. */
@Composable
@ReadOnlyComposable
fun tr(key: S, vararg args: Any?): String = VfStrings.get(key, LocalUiLang.current, *args)
