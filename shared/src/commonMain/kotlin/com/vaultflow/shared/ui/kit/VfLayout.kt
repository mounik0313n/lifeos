package com.vaultflow.shared.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace

/** One destination in the sidebar. [hint] is the keyboard shortcut label (Ctrl+N is wired for the first nine). */
data class NavItem(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val count: Int? = null,
    val hint: String? = null,
    /** Items with the same non-null group are drawn under a small group label. */
    val group: String? = null,
)

private val DIGIT_KEYS = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine)

/**
 * App shell. Desk: left sidebar (icons, labels, counts, keyboard hints) + content.
 * Ctrl/Cmd+1..9 selects the n-th item of [items] + [footer].
 */
@Composable
fun AppScaffold(
    brand: String,
    brandCaption: String,
    items: List<NavItem>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    footer: List<NavItem> = emptyList(),
    statusLine: String? = null,
    statusOk: Boolean = true,
    overlay: @Composable () -> Unit = {},
    /** Phone layout: bottom nav (first [BOTTOM_SLOTS] items + More) instead of the sidebar. */
    compact: Boolean = false,
    content: @Composable () -> Unit,
) {
    if (compact) {
        CompactScaffold(items + footer, selectedId, onSelect, modifier, overlay, content)
        return
    }
    val c = Vf.colors
    val all = items + footer
    Box(
        modifier
            .fillMaxSize()
            .background(c.bg)
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown || !(e.isCtrlPressed || e.isMetaPressed)) return@onPreviewKeyEvent false
                val idx = DIGIT_KEYS.indexOf(e.key)
                if (idx in all.indices) {
                    onSelect(all[idx].id)
                    true
                } else {
                    false
                }
            },
    ) {
        // Narrow Desk windows (< ~1100 px): the sidebar collapses to an icon rail so content keeps its width.
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
            val rail = maxWidth < VfSize.sidebarCollapseBelow
            Row(Modifier.fillMaxSize()) {
                Sidebar(brand, brandCaption, items, footer, selectedId, onSelect, statusLine, statusOk, rail)
                Box(Modifier.width(VfSize.hairline).fillMaxHeight().background(c.border))
                Box(Modifier.weight(1f).fillMaxHeight().aurora()) { content() }
            }
        }
        overlay()
    }
}

@Composable
private fun Sidebar(
    brand: String,
    caption: String,
    items: List<NavItem>,
    footer: List<NavItem>,
    selectedId: String,
    onSelect: (String) -> Unit,
    statusLine: String?,
    statusOk: Boolean,
    rail: Boolean = false,
) {
    val c = Vf.colors
    if (rail) {
        Column(
            Modifier.width(VfSize.sidebarRail).fillMaxHeight().background(c.chrome).padding(horizontal = VfSpace.s, vertical = VfSpace.l),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(VfSpace.xs),
        ) {
            BrandMark(Modifier.padding(bottom = VfSpace.l))
            for (item in items) RailRow(item, item.id == selectedId) { onSelect(item.id) }
            Spacer(Modifier.weight(1f))
            for (item in footer) RailRow(item, item.id == selectedId) { onSelect(item.id) }
            if (statusLine != null) GlowDot(if (statusOk) c.success else c.warning, Modifier.padding(top = VfSpace.m).semantics { contentDescription = statusLine })
        }
        return
    }
    Column(
        Modifier.width(VfSize.sidebar).fillMaxHeight().background(c.chrome).padding(horizontal = VfSpace.m, vertical = VfSpace.l),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = VfSpace.xs, bottom = VfSpace.xl)) {
            BrandMark()
            Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
            Column {
                Text(brand, style = Vf.type.headline.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), color = c.text)
                Text(caption, style = Vf.type.caption, color = c.textFaint)
            }
        }
        var lastGroup: String? = null
        items.forEachIndexed { i, item ->
            if (item.group != null && item.group != lastGroup) {
                Text(
                    item.group.uppercase(),
                    style = Vf.type.overline,
                    color = c.textFaint,
                    modifier = Modifier.padding(start = VfSpace.s, top = VfSpace.l, bottom = VfSpace.xs),
                )
            }
            lastGroup = item.group
            SidebarRow(item, item.id == selectedId, item.hint ?: if (i < 9) "Ctrl ${i + 1}" else null) { onSelect(item.id) }
        }
        Spacer(Modifier.weight(1f))
        footer.forEachIndexed { i, item ->
            val n = items.size + i
            SidebarRow(item, item.id == selectedId, item.hint ?: if (n < 9) "Ctrl ${n + 1}" else null) { onSelect(item.id) }
        }
        if (statusLine != null) {
            Row(
                Modifier.padding(start = VfSpace.s, top = VfSpace.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlowDot(if (statusOk) c.success else c.warning)
                Spacer(Modifier.width(VfSpace.s))
                Text(statusLine, style = Vf.type.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * Background treatment behind the content. The SOLID theme has none (the old aurora glows are gone);
 * kept as a no-op so the screens that call it need no change.
 */
fun Modifier.aurora(): Modifier = this

/** Logo: the Saathi two-ring mark in the accent (see [com.vaultflow.shared.ui.theme.SaathiLogo]). */
@Composable
fun BrandMark(modifier: Modifier = Modifier) {
    com.vaultflow.shared.ui.theme.SaathiMark(VfSize.avatar + VfSpace.xs, modifier)
}

/** Collapsed sidebar entry: icon only (label in semantics + tooltip-free), accent pill when selected, count dot. */
@Composable
private fun RailRow(item: NavItem, selected: Boolean, onClick: () -> Unit) {
    val c = Vf.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier.size(VfSize.touch).vfFocusRing(VfRadius.m).clip(VfRadius.m)
            .background(
                when {
                    selected -> c.accent
                    hovered -> c.hover
                    else -> Color.Transparent
                },
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected; contentDescription = item.label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(item.icon, contentDescription = null, tint = if (selected) c.onAccent else c.textMuted, modifier = Modifier.size(VfSize.iconL))
        if (item.count != null && item.count > 0 && !selected) {
            Box(Modifier.align(Alignment.TopEnd).padding(VfSpace.s).size(VfSpace.s).clip(VfRadius.pill).background(c.accent))
        }
    }
}

/** Small status dot with a flat soft ring (live / health lights). */
@Composable
fun GlowDot(color: Color, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = VfSize.dot) {
    Box(
        modifier.size(size * 2.4f).drawBehind {
            drawCircle(color.copy(alpha = 0.18f), radius = this.size.minDimension / 2)
        },
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.size(size).clip(VfRadius.pill).background(color)) }
}

@Composable
private fun SidebarRow(item: NavItem, selected: Boolean, hint: String?, onClick: () -> Unit) {
    val c = Vf.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = VfRadius.m
    val bar = c.accent
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = VfSize.control + VfSpace.xxs)
            .vfFocusRing(shape)
            .clip(shape)
            .background(
                when {
                    // Active: a solid lime pill with black text (Saathi theme), no second indicator.
                    selected -> bar
                    hovered -> c.hover
                    else -> Color.Transparent
                },
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected; contentDescription = item.label }
            .padding(horizontal = VfSpace.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(item.icon, contentDescription = null, tint = if (selected) c.onAccent else c.textMuted, modifier = Modifier.padding(start = VfSpace.xxs).size(VfSize.iconM))
        Spacer(Modifier.width(VfSpace.s + VfSpace.xxs))
        // Text starts with the label so harnesses can find "Now", "Inbox", ... by prefix.
        Text(item.label, style = Vf.type.bodyStrong, color = if (selected) c.onAccent else c.textMuted, modifier = Modifier.weight(1f), maxLines = 1)
        if (hovered && hint != null) {
            KeyHint(hint)
        } else if (item.count != null && item.count > 0) {
            Box(
                Modifier.clip(VfRadius.pill).background(if (selected) c.onAccent else c.sunken).padding(horizontal = VfSpace.xs + VfSpace.xxs),
            ) { Text(item.count.toString(), style = Vf.type.time.copy(fontSize = Vf.type.caption.fontSize), color = if (selected) c.accent else c.textMuted) }
        }
    }
}

/** Screen header: title + subtitle on the left, actions on the right. */
@Composable
fun VfTopBar(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val c = Vf.colors
    Row(
        modifier.fillMaxWidth().padding(top = VfSpace.xxxl, bottom = VfSpace.l),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = Vf.type.display, color = c.text)
            if (subtitle != null) Text(subtitle, style = Vf.type.bodySmall, color = c.textMuted, modifier = Modifier.padding(top = VfSpace.xs))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

/** Search / command entry pill for the top bar. */
@Composable
fun CommandEntry(label: String, hint: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = Vf.colors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = VfRadius.m
    Row(
        modifier
            .heightIn(min = VfSize.control)
            .vfFocusRing(shape)
            .clip(shape)
            .background(if (hovered) c.raised else c.surface)
            .glassBorder(shape)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = VfSpace.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(VfIcons.Search, contentDescription = null, tint = c.textFaint, modifier = Modifier.size(VfSize.iconS))
        Spacer(Modifier.width(VfSpace.s))
        Text(label, style = Vf.type.bodySmall, color = c.textFaint)
        Spacer(Modifier.width(VfSpace.xxl))
        KeyHint(hint)
    }
}

/** True inside [VfCard] content (SectionHeader trims its top gap there). */
private val LocalInVfCard = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Section title with optional count and trailing action. */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    count: Int? = null,
    caption: String? = null,
    action: @Composable RowScope.() -> Unit = {},
) {
    val c = Vf.colors
    // Inside a VfCard the card padding already spaces the header; the full top gap would double it.
    val top = if (LocalInVfCard.current) VfSpace.xs else VfSpace.l
    Row(modifier.fillMaxWidth().padding(top = top, bottom = VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
        // Device pass 2026-12-26: the caption sits under the title (up to 2 lines). Beside the title it was cut to
        // "nothing ..." on a real 360 dp phone, so the hint was lost exactly where it was needed.
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Visual revamp 2026-12-26: readable title-case headers (owner: "tiny grey uppercase headers"), count in a quiet pill.
                Text(title, style = Vf.type.title.copy(fontSize = 15.sp, lineHeight = 20.sp), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (count != null) {
                    Spacer(Modifier.width(VfSpace.s))
                    Box(Modifier.clip(VfRadius.pill).background(c.sunken).padding(horizontal = VfSpace.s - VfSpace.xxs, vertical = VfSpace.xxs / 2)) {
                        Text(count.toString(), style = Vf.type.label, color = c.textMuted)
                    }
                }
            }
            if (caption != null) {
                Text(caption, style = Vf.type.caption, color = c.textFaint, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xxs / 2))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalAlignment = Alignment.CenterVertically, content = action)
    }
}

/** Card with an optional header row; the standard grouping container. */
@Composable
fun VfCard(
    modifier: Modifier = Modifier,
    raised: Boolean = false,
    padding: androidx.compose.ui.unit.Dp = VfSpace.l,
    content: @Composable ColumnScope.() -> Unit,
) {
    VfSurface(modifier.fillMaxWidth(), raised = raised) {
        androidx.compose.runtime.CompositionLocalProvider(LocalInVfCard provides true) {
            Column(Modifier.fillMaxWidth().padding(padding), content = content)
        }
    }
}

/** Vertical gap helper using the spacing scale. */
@Composable
fun Gap(size: androidx.compose.ui.unit.Dp) = Spacer(Modifier.height(size))

private const val BOTTOM_SLOTS = 4
private const val MORE_ID = "__more"

/**
 * Phone shell: content above a glass bottom bar with four destinations + "More" (thumb reach).
 * "More" opens a sheet listing the remaining destinations; it is highlighted when one of them is open.
 */
@Composable
private fun CompactScaffold(
    all: List<NavItem>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier,
    overlay: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val c = Vf.colors
    // Five or fewer destinations (the phone's 5 places) are all drawn; more → four + a "More" sheet.
    val primary = if (all.size <= BOTTOM_SLOTS + 1) all else all.take(BOTTOM_SLOTS)
    val rest = all.drop(primary.size)
    var moreOpen by remember { mutableStateOf(false) }
    Box(modifier.fillMaxSize().background(c.bg).aurora().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
            Row(
                Modifier.fillMaxWidth().background(c.chrome).drawBehind {
                    drawLine(c.border, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
                }.padding(horizontal = VfSpace.xs, vertical = VfSpace.xs),
                horizontalArrangement = Arrangement.SpaceAround,
            ) {
                for (item in primary) {
                    // Badge dot only where it means "needs you" (Inbox, Ask approvals), not on every tab.
                    BottomItem(item.label, item.icon, item.count.takeIf { item.id == "INBOX" || item.id == "ASK" }, selected = !moreOpen && item.id == selectedId) {
                        moreOpen = false
                        onSelect(item.id)
                    }
                }
                if (rest.isNotEmpty()) {
                    BottomItem(com.vaultflow.shared.ui.i18n.tr(com.vaultflow.shared.ui.i18n.S.NAV_MORE), VfIcons.Command, null, selected = moreOpen || rest.any { it.id == selectedId }) { moreOpen = !moreOpen }
                }
            }
        }
        if (moreOpen) {
            Box(
                Modifier.fillMaxSize().background(c.scrim).clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { moreOpen = false },
                contentAlignment = Alignment.BottomCenter,
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(bottom = VfSize.touch + VfSpace.l)
                        .padding(horizontal = VfSpace.m)
                        .clip(VfRadius.xl).background(c.solid).glassBorder(VfRadius.xl)
                        .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { }
                        .padding(VfSpace.s),
                ) {
                    Text("MORE", style = Vf.type.overline, color = c.textFaint, modifier = Modifier.padding(start = VfSpace.m, top = VfSpace.s, bottom = VfSpace.xs))
                    for (item in rest) {
                        val on = item.id == selectedId
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = VfSize.touch).clip(VfRadius.m)
                                .background(if (on) c.raised else Color.Transparent)
                                .clickable(role = Role.Tab) {
                                    moreOpen = false
                                    onSelect(item.id)
                                }
                                .semantics { this.selected = on; contentDescription = item.label }
                                .padding(horizontal = VfSpace.m),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(item.icon, null, tint = if (on) c.text else c.textMuted, modifier = Modifier.size(VfSize.iconM))
                            Spacer(Modifier.width(VfSpace.m))
                            Text(item.label, style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.weight(1f))
                            if (item.count != null && item.count > 0) Text(item.count.toString(), style = Vf.type.time, color = c.textMuted)
                        }
                    }
                }
            }
        }
        overlay()
    }
}

@Composable
private fun RowScope.BottomItem(label: String, icon: ImageVector, count: Int?, selected: Boolean, onClick: () -> Unit) {
    val c = Vf.colors
    Column(
        Modifier.weight(1f).heightIn(min = VfSize.touch + VfSpace.s).clip(VfRadius.l)
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected; contentDescription = label }
            .padding(vertical = VfSpace.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.clip(VfRadius.pill)
                .then(if (selected) Modifier.background(c.accent) else Modifier)
                .padding(horizontal = VfSpace.l, vertical = VfSpace.xs),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = if (selected) c.onAccent else c.textMuted, modifier = Modifier.size(VfSize.iconL))
            if (count != null && count > 0) {
                Box(Modifier.align(Alignment.TopEnd).offset(x = VfSpace.s, y = -VfSpace.xxs).size(VfSpace.xs + VfSpace.xxs).clip(VfRadius.pill).background(if (selected) c.onAccent else c.accent))
            }
        }
        // Text starts with the label so phone harnesses find "Now", "Inbox", ... by prefix.
        Text(label, style = Vf.type.caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), color = if (selected) c.text else c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = VfSpace.xxs))
    }
}

/**
 * Phone: a place's segmented tabs (Plan: Day plan · Goals & habits; Life: Areas · 7 days · Health · Skills).
 * Each tab is a 48 dp touch target around a solid pill.
 */
@Composable
fun SegmentTabs(options: List<Pair<String, String>>, selectedId: String, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = Vf.colors
    // Equal cells across the full width: nothing scrolls off-screen at large text (labels ellipsize instead).
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        for ((id, label) in options) {
            val on = id == selectedId
            Box(
                Modifier.weight(1f).heightIn(min = VfSize.touch).clip(VfRadius.pill)
                    .clickable(role = Role.Tab) { onSelect(id) }
                    .semantics { this.selected = on; contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.fillMaxWidth().clip(VfRadius.pill)
                        .background(if (on) c.accent else c.surface)
                        .border(VfSize.hairline, if (on) c.accent else c.border, VfRadius.pill)
                        .padding(horizontal = VfSpace.xs, vertical = VfSpace.s),
                    contentAlignment = Alignment.Center,
                ) { Text(label, style = Vf.type.label, color = if (on) c.onAccent else c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}

/**
 * Main + side rail. Desk: a Row (main gets weight 1, rail sits right). Phone ([compact]): a Column so the
 * rail can stack under the main pane. [content] receives the weight modifier for the main pane.
 */
@Composable
fun SplitPane(compact: Boolean, content: @Composable (mainModifier: Modifier) -> Unit) {
    if (compact) {
        Column(Modifier.fillMaxSize()) { content(Modifier.weight(1f)) }
    } else {
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(VfSpace.xxl)) { content(Modifier.weight(1f)) }
    }
}
