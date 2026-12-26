package com.vaultflow.shared.ui.kit

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfColors
import com.vaultflow.shared.ui.theme.VfMotion
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/** Semantic tone used by chips, banners, blocks and buttons. */
enum class Tone { NEUTRAL, ACCENT, SUCCESS, WARNING, DANGER, INFO, AI }

data class ToneColors(val fg: Color, val bg: Color)

fun VfColors.tone(t: Tone): ToneColors = when (t) {
    Tone.NEUTRAL -> ToneColors(textMuted, sunken)
    Tone.ACCENT -> ToneColors(accent, accentSoft)
    Tone.SUCCESS -> ToneColors(success, successSoft)
    Tone.WARNING -> ToneColors(warning, warningSoft)
    Tone.DANGER -> ToneColors(danger, dangerSoft)
    // INFO and AI are accent shades: one hue in the whole app.
    Tone.INFO -> ToneColors(accent, accentSoft)
    Tone.AI -> ToneColors(accent, accentSoft)
}

/** Visible 2 dp focus ring (keyboard focus on Desk). Put it before `clickable` / text fields. */
@Composable
fun Modifier.vfFocusRing(shape: Shape = VfRadius.m): Modifier {
    var focused by remember { mutableStateOf(false) }
    val ring = Vf.colors.focusRing
    return this
        .onFocusChanged { focused = it.isFocused || it.hasFocus }
        .border(VfSize.focusRing, if (focused) ring else Color.Transparent, shape)
}

/** Plain 1 dp hairline in the neutral border colour (the name is kept from the old glass look). */
@Composable
fun Modifier.glassBorder(shape: Shape = VfRadius.l): Modifier = border(VfSize.hairline, Vf.colors.border, shape)

/** Accent hairline (hero card, "now" block). Solid: the name is kept from the old gradient border. */
@Composable
fun Modifier.gradientBorder(shape: Shape = VfRadius.l, width: Dp = VfSize.hairline): Modifier =
    border(width, Vf.colors.accentFaint, shape)

/** Flat surface with a neutral hairline. `raised` = the slightly lighter raised fill. */
@Composable
fun VfSurface(
    modifier: Modifier = Modifier,
    raised: Boolean = false,
    shape: Shape = VfRadius.l,
    color: Color? = null,
    borderColor: Color? = null,
    content: @Composable () -> Unit,
) {
    val c = Vf.colors
    val base = if (raised && !c.isDark) modifier.shadow(6.dp, shape, ambientColor = c.shadow, spotColor = c.shadow) else modifier
    Box(
        base
            .clip(shape)
            .background(color ?: if (raised) c.raised else c.surface)
            .then(if (borderColor != null) Modifier.border(VfSize.hairline, borderColor, shape) else Modifier.glassBorder(shape)),
    ) { content() }
}

enum class ButtonKind { PRIMARY, SECONDARY, GHOST, DANGER, AI }

/** Text button with optional leading icon. Height 34 dp (Desk); pass [touch] = true for 48 dp phone targets. */
@Composable
fun VfButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.SECONDARY,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    compact: Boolean = false,
    touch: Boolean = false,
) {
    val c = Vf.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val (bg, fg, border) = when (kind) {
        ButtonKind.PRIMARY -> Triple(if (pressed || hovered) c.accentStrong else c.accent, c.onAccent, Color.Transparent)
        ButtonKind.SECONDARY -> Triple(c.surface, c.text, c.borderStrong)
        ButtonKind.GHOST -> Triple(Color.Transparent, c.textMuted, Color.Transparent)
        ButtonKind.DANGER -> Triple(c.dangerSoft, c.danger, c.dangerSoft)
        // Same accent as PRIMARY, but soft: tinted fill + accent hairline.
        ButtonKind.AI -> Triple(c.accentSoft, c.accent, c.accentFaint)
    }
    val overlay = when {
        !enabled -> Color.Transparent
        pressed -> c.hover.copy(alpha = c.hover.alpha * 2.2f)
        hovered -> c.hover
        else -> Color.Transparent
    }
    val animatedOverlay by animateColorAsState(overlay, VfMotion.fast())
    val shape = VfRadius.m
    val height = when {
        touch -> VfSize.touch
        compact -> VfSize.controlS
        else -> VfSize.control
    }
    val primary = kind == ButtonKind.PRIMARY && enabled
    Row(
        modifier
            .phoneTouchTarget()
            .heightIn(min = height)
            .vfFocusRing(shape)
            .clip(shape)
            .background(if (enabled) bg else c.sunken)
            .then(if (primary) Modifier else Modifier.background(animatedOverlay))
            .border(VfSize.hairline, if (enabled) border else c.border, shape)
            .hoverable(interaction, enabled)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (compact) VfSpace.s else VfSpace.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(VfSpace.xs + VfSpace.xxs, Alignment.CenterHorizontally),
    ) {
        val tint = if (enabled) fg else c.textFaint
        if (icon != null) Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(VfSize.iconS))
        Text(text, style = Vf.type.bodyStrong, color = tint, maxLines = 1)
    }
}

/** Square icon-only button; [description] is the accessibility label. */
@Composable
fun VfIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    enabled: Boolean = true,
    size: Dp = VfSize.control,
) {
    val c = Vf.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = VfRadius.m
    Box(
        modifier
            .phoneTouchTarget()
            .size(size)
            .vfFocusRing(shape)
            .clip(shape)
            .background(if (hovered && enabled) c.hover else Color.Transparent)
            .hoverable(interaction, enabled)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = if (enabled) tint ?: c.textMuted else c.textFaint, modifier = Modifier.size(VfSize.iconM))
    }
}

/** Chip / tag (area, priority, due, provenance). Clickable when [onClick] is set; [selected] fills it. */
@Composable
fun VfChip(
    text: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.NEUTRAL,
    icon: ImageVector? = null,
    selected: Boolean = false,
    outlined: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val c = Vf.colors
    val t = c.tone(tone)
    val shape = VfRadius.pill
    // A selected NEUTRAL chip (choice / toggle chips) uses the accent-soft "selected" surface, not a bright grey pill.
    val softSelected = selected && tone == Tone.NEUTRAL
    val bg = when {
        softSelected -> c.accentSoft
        selected -> t.fg
        outlined -> Color.Transparent
        else -> t.bg
    }
    val fg = when {
        softSelected -> c.accent
        selected -> c.onAccent
        else -> t.fg
    }
    var m = modifier.clip(shape).background(bg)
    if (softSelected) m = m.border(VfSize.hairline, c.accentFaint, shape)
    else if (outlined && !selected) m = m.border(VfSize.hairline, c.borderStrong, shape)
    if (onClick != null) m = m.vfFocusRing(shape).clickable(role = Role.Button, onClick = onClick)
    Row(
        m.heightIn(min = 22.dp).padding(horizontal = VfSpace.s, vertical = VfSpace.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(VfSpace.xs),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(VfSize.iconXs - VfSpace.xxs))
        Text(text, style = Vf.type.label, color = fg, maxLines = 1)
    }
}

/** Small keyboard-hint keycap, e.g. `Ctrl K`. */
@Composable
fun KeyHint(text: String, modifier: Modifier = Modifier) {
    val c = Vf.colors
    Box(
        modifier
            .clip(VfRadius.xs)
            .background(c.sunken)
            .border(VfSize.hairline, c.border, VfRadius.xs)
            .padding(horizontal = VfSpace.xs + VfSpace.xxs, vertical = 1.dp),
    ) { Text(text, style = Vf.type.caption, color = c.textFaint) }
}

/**
 * Text input with optional leading icon and trailing slot; Enter calls [onSubmit] when set.
 * Uses the value-based BasicTextField (deprecated in favour of TextFieldState) because every screen
 * state in VaultFlow is a plain String in an immutable UI state; migrate together with the state model.
 */
@Suppress("DEPRECATION")
@Composable
fun VfTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    singleLine: Boolean = true,
    focusRequester: FocusRequester? = null,
    label: String? = null,
    onSubmit: (() -> Unit)? = null,
    large: Boolean = false,
    textStyle: TextStyle? = null,
    trailing: @Composable (RowScope.() -> Unit)? = null,
) {
    val c = Vf.colors
    var focused by remember { mutableStateOf(false) }
    val shape = if (large) VfRadius.l else VfRadius.m
    val style = (textStyle ?: if (large) Vf.type.subtitle else Vf.type.body).copy(color = c.text)
    // [modifier] (size / weight from the caller's Row or Column) goes on the outer column; the field fills it.
    var m: Modifier = Modifier.fillMaxWidth()
    if (focusRequester != null) m = m.focusRequester(focusRequester)
    androidx.compose.foundation.layout.Column(modifier) {
        if (label != null) {
            Text(label, style = Vf.type.label, color = c.textMuted, modifier = Modifier.padding(bottom = VfSpace.xs))
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            textStyle = style,
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = KeyboardOptions(imeAction = if (onSubmit != null) ImeAction.Done else ImeAction.Default),
            keyboardActions = KeyboardActions(onDone = { onSubmit?.invoke() }),
            modifier = m.onFocusChanged { focused = it.isFocused }.semantics { contentDescription = label ?: placeholder },
            decorationBox = { inner ->
                Row(
                    Modifier
                        .heightIn(min = if (large) VfSize.touch else VfSize.control + VfSpace.xs)
                        .clip(shape)
                        .background(if (large) c.raised else c.sunken)
                        .then(if (focused) Modifier.border(VfSize.hairline + VfSize.hairline / 2, c.accent, shape) else Modifier.glassBorder(shape))
                        .padding(horizontal = VfSpace.m),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(VfSpace.s + VfSpace.xxs),
                ) {
                    if (leadingIcon != null) {
                        Icon(leadingIcon, contentDescription = null, tint = if (focused) c.accent else c.textFaint, modifier = Modifier.size(VfSize.iconM))
                    }
                    Box(Modifier.weight(1f).padding(vertical = VfSpace.s)) {
                        if (value.isEmpty()) {
                            Text(placeholder, style = style.copy(color = c.textFaint), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        inner()
                    }
                    if (trailing != null) trailing()
                }
            },
        )
    }
}

/** Phone ([Vf.compact]): reserve a 48 dp touch target around a smaller control (Material minimum); Desk unchanged. */
@Composable
fun Modifier.phoneTouchTarget(): Modifier = if (Vf.compact) this.minimumInteractiveComponentSize() else this

/** Segmented choice (energy 1–5, priority 1–3, theme). */
@Composable
fun <T> Segmented(
    options: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    description: String = "",
) {
    val c = Vf.colors
    Row(
        modifier
            .clip(VfRadius.m)
            .background(c.sunken)
            .border(VfSize.hairline, c.border, VfRadius.m)
            .padding(VfSpace.xxs)
            .semantics { if (description.isNotEmpty()) contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(VfSpace.xxs),
    ) {
        for ((value, label) in options) {
            val on = value == selected
            val shape = RoundedCornerShape(6.dp)
            Box(
                Modifier
                    // Phone: 48 dp tall row (with its 2 dp padding) without widening the options.
                    .defaultMinSize(minWidth = VfSize.controlS, minHeight = if (Vf.compact) VfSize.touch - VfSpace.xs else VfSize.controlS - VfSpace.xs)
                    .vfFocusRing(shape)
                    .clip(shape)
                    .background(if (on) c.raised else Color.Transparent)
                    .border(VfSize.hairline, if (on) c.borderStrong else Color.Transparent, shape)
                    .clickable(role = Role.Tab) { onSelect(value) }
                    .padding(horizontal = VfSpace.s),
                contentAlignment = Alignment.Center,
            ) { Text(label, style = Vf.type.label, color = if (on) c.text else c.textMuted) }
        }
    }
}

/** Round checkbox used for tasks and habits. */
@Composable
fun VfCheck(checked: Boolean, onToggle: () -> Unit, description: String, modifier: Modifier = Modifier, tone: Tone = Tone.ACCENT, enabled: Boolean = true) {
    val c = Vf.colors
    val t = c.tone(tone)
    val fill by animateColorAsState(if (checked) t.fg else Color.Transparent, VfMotion.fast())
    Box(
        modifier
            .phoneTouchTarget()
            .size(VfSize.control)
            .vfFocusRing(VfRadius.pill)
            .clip(VfRadius.pill)
            .clickable(enabled = enabled, role = Role.Checkbox, onClick = onToggle)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(VfSize.iconM + VfSpace.xxs).clip(VfRadius.pill).background(fill)
                .border(1.5.dp, if (checked) t.fg else c.borderStrong, VfRadius.pill),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) Icon(com.vaultflow.shared.ui.theme.VfIcons.Check, null, tint = c.onAccent, modifier = Modifier.size(VfSize.iconXs - VfSpace.xxs))
        }
    }
}

/** Thin horizontal rule. */
@Composable
fun VfDivider(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().heightIn(min = VfSize.hairline, max = VfSize.hairline).background(Vf.colors.border))
}

/** Constrains content to a readable width on very wide windows. */
@Composable
fun Modifier.readableWidth(): Modifier = this.widthIn(max = VfSize.contentMax)
