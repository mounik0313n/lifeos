package com.vaultflow.shared.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/** Toast with an optional action (Undo). Inverse colours so it floats above content. */
@Composable
fun VfToast(message: String, modifier: Modifier = Modifier, actionLabel: String? = null, onAction: () -> Unit = {}, onDismiss: (() -> Unit)? = null) {
    val c = Vf.colors
    val shape = VfRadius.l
    Row(
        modifier
            .widthIn(min = 280.dp, max = 520.dp)
            .shadow(12.dp, shape, ambientColor = c.shadow, spotColor = c.shadow)
            .clip(shape)
            .background(if (c.isDark) c.solid else c.text)
            .border(VfSize.hairline, if (c.isDark) c.borderStrong else c.text, shape)
            .padding(start = VfSpace.l, end = VfSpace.xs, top = VfSpace.xs, bottom = VfSpace.xs)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(VfIcons.Check, null, tint = c.success, modifier = Modifier.size(VfSize.iconS))
        Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
        Text(
            message,
            style = Vf.type.bodySmall,
            color = if (c.isDark) c.text else c.bg,
            modifier = Modifier.weight(1f, fill = false).padding(vertical = VfSpace.s),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(VfSpace.m))
        if (actionLabel != null) {
            VfButton(actionLabel, onAction, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true)
        }
        if (onDismiss != null) VfIconButton(VfIcons.Close, "Dismiss", onDismiss, size = VfSize.controlS)
    }
}

/** SnackbarHost that renders [VfToast]s. */
@Composable
fun VfSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(state, modifier) { data ->
        VfToast(
            message = data.visuals.message,
            actionLabel = data.visuals.actionLabel,
            onAction = { data.performAction() },
            onDismiss = { data.dismiss() },
        )
    }
}

/** Banner for warnings / info / errors with optional actions. */
@Composable
fun Banner(
    text: String,
    modifier: Modifier = Modifier,
    tone: Tone = Tone.INFO,
    icon: ImageVector? = null,
    title: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val c = Vf.colors
    val t = c.tone(tone)
    val shape = VfRadius.m
    Row(
        modifier.fillMaxWidth().clip(shape).background(t.bg).border(VfSize.hairline, t.fg.copy(alpha = 0.22f), shape)
            .heightIn(min = VfSize.control + VfSpace.s).padding(horizontal = VfSpace.m, vertical = VfSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon ?: if (tone == Tone.DANGER || tone == Tone.WARNING) VfIcons.Warning else VfIcons.Dot, null, tint = t.fg, modifier = Modifier.size(VfSize.iconS))
        Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
        Column(Modifier.weight(1f).padding(vertical = VfSpace.xs)) {
            if (title != null) Text(title, style = Vf.type.bodyStrong, color = c.text)
            Text(text, style = Vf.type.bodySmall, color = if (title != null) c.textMuted else c.text)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

/** Inline confirm strip: a question with confirm + cancel, replacing a modal dialog. */
@Composable
fun ConfirmStrip(
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    cancelLabel: String = "Cancel",
    onCancel: (() -> Unit)? = null,
    tone: Tone = Tone.ACCENT,
) {
    Banner(text, modifier, tone = tone) {
        if (onCancel != null) VfButton(cancelLabel, onCancel, kind = ButtonKind.GHOST, compact = true)
        VfButton(confirmLabel, onConfirm, kind = if (tone == Tone.DANGER) ButtonKind.DANGER else ButtonKind.PRIMARY, compact = true)
    }
}

/** Chat bubble: companion (AI accent avatar, left) or user (right). */
@Composable
fun ChatBubble(
    text: String,
    fromCompanion: Boolean,
    modifier: Modifier = Modifier,
    meta: String? = null,
    footer: @Composable (() -> Unit)? = null,
) {
    val c = Vf.colors
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = if (fromCompanion) Arrangement.Start else Arrangement.End,
        verticalAlignment = Alignment.Top,
    ) {
        if (fromCompanion) {
            Box(
                Modifier.size(VfSize.avatar).clip(VfRadius.pill).background(c.accentSoft).border(VfSize.hairline, c.accent.copy(alpha = 0.3f), VfRadius.pill),
                contentAlignment = Alignment.Center,
            ) { Icon(VfIcons.Sparkle, "Companion", tint = c.accent, modifier = Modifier.size(VfSize.iconS)) }
            Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
        }
        val shape = VfRadius.l
        Column(
            Modifier.widthIn(max = 620.dp)
                .clip(shape)
                .background(if (fromCompanion) c.surface else c.accentSoft)
                .then(if (fromCompanion) Modifier.glassBorder(shape) else Modifier.border(VfSize.hairline, c.accent.copy(alpha = 0.25f), shape))
                .padding(horizontal = VfSpace.l, vertical = VfSpace.m),
        ) {
            if (meta != null) Text(meta, style = Vf.type.caption, color = if (fromCompanion) c.accent else c.textMuted, modifier = Modifier.padding(bottom = VfSpace.xs))
            Text(text, style = Vf.type.body, color = c.text)
            if (footer != null) {
                Spacer(Modifier.width(VfSpace.s))
                footer()
            }
        }
    }
}

/** Before / after diff lines (approval cards). */
@Composable
fun DiffBlock(before: List<String>, after: List<String>, modifier: Modifier = Modifier) {
    val c = Vf.colors
    Column(
        modifier.fillMaxWidth().clip(VfRadius.m).background(c.sunken).glassBorder(VfRadius.m).padding(vertical = VfSpace.xs),
    ) {
        if (before.isEmpty() && after.isEmpty()) {
            Text("No field changes", style = Vf.type.mono, color = c.textFaint, modifier = Modifier.padding(horizontal = VfSpace.m, vertical = VfSpace.xs))
        }
        for (b in before) DiffLine("−", b, c.danger, c.dangerSoft)
        for (a in after) DiffLine("+", a, c.success, c.successSoft)
    }
}

@Composable
private fun DiffLine(sign: String, text: String, fg: androidx.compose.ui.graphics.Color, bg: androidx.compose.ui.graphics.Color) {
    // Mono diff row: faint tint + a 2 dp coloured hairline on the left edge.
    Row(
        Modifier.fillMaxWidth().background(bg).drawBehind {
            drawRect(fg, size = androidx.compose.ui.geometry.Size(2.dp.toPx(), size.height))
        }.padding(horizontal = VfSpace.m, vertical = VfSpace.xs),
    ) {
        Text(sign, style = Vf.type.mono, color = fg, modifier = Modifier.width(VfSpace.l))
        Text(text, style = Vf.type.mono, color = Vf.colors.text)
    }
}

/**
 * Inline capture bar. The submit button is labelled "Add" (the phone harness taps `text="Add"`).
 */
@Composable
fun InlineCapture(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
    placeholder: String = "Capture a task… (e.g. Kal 5 baje call)",
    hint: String? = "Enter",
) {
    VfTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = placeholder,
        leadingIcon = VfIcons.Plus,
        focusRequester = focusRequester,
        onSubmit = onSubmit,
        large = true,
        modifier = modifier.fillMaxWidth(),
    ) {
        if (hint != null && value.isNotEmpty()) KeyHint(hint)
        VfButton(com.vaultflow.shared.ui.i18n.tr(com.vaultflow.shared.ui.i18n.S.C_ADD), onSubmit, kind = if (value.isBlank()) ButtonKind.SECONDARY else ButtonKind.PRIMARY, compact = true)
    }
}
