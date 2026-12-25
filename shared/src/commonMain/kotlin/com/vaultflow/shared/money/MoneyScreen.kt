package com.vaultflow.shared.money

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.ui.LocalSensitiveOpenGate
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.EmptyArt
import com.vaultflow.shared.ui.kit.EmptyState
import com.vaultflow.shared.ui.kit.ListRow
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfCheck
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.number

const val MONEY_DESTINATION_ID = "money"

/** Money screen as a sidebar / More destination (Desk: Library group; phone: More → Money). */
fun moneyDestination(controller: MoneyController): ExtraDestination = ExtraDestination(
    nav = NavItem(MONEY_DESTINATION_ID, "Money", VfIcons.Activity, group = "Library"),
    title = "Money",
    subtitle = "UPI payments seen on your phone · stays on your devices",
) { MoneyScreen(controller) }

/**
 * Money (sensitivity = money): today / 7 / 30-day spend and income, category bars, top payees, recent
 * payments with a category picker, monthly budgets and the assistant-consent switch. Opening it goes
 * through the sensitive-open gate (re-auth only when the owner turned that on).
 */
@Composable
fun MoneyScreen(controller: MoneyController) {
    val gate = LocalSensitiveOpenGate.current
    var granted by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { gate.requestOpen(SENSITIVITY_MONEY) { granted = true } }
    if (!granted) {
        EmptyState(EmptyArt.SEARCH, "Money is locked", "Unlock to see your payments.")
        return
    }
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        while (true) {
            runCatching { controller.refresh() }
            delay(REFRESH_MS)
        }
    }
    val s = state.summary
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).readableWidth(), verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        state.undoLabel?.let { label ->
            Banner(label, tone = Tone.SUCCESS, icon = VfIcons.Check) {
                VfButton("Undo", { scope.launch { controller.undoLast() } }, kind = ButtonKind.GHOST, icon = VfIcons.Undo, compact = true)
            }
        }
        state.message?.let { msg ->
            Banner(msg, tone = Tone.INFO) { VfButton("OK", { controller.dismissMessage() }, kind = ButtonKind.GHOST, compact = true) }
        }
        when {
            s == null -> Text("Loading…", style = Vf.type.body, color = Vf.colors.textMuted)
            s.isEmpty -> EmptyState(
                EmptyArt.INBOX,
                "No payments yet",
                "On your phone, allow notification access in Settings → Connectors. UPI payments then show up here (and on this laptop after sync).",
            )
            else -> MoneyContent(s, controller)
        }
        ConsentCard(s?.plannerConsent == true) { scope.launch { controller.setPlannerConsent(it) } }
    }
}

@Composable
private fun MoneyContent(s: MoneySummary, controller: MoneyController) {
    val scope = rememberCoroutineScope()
    for (b in s.overBudget) {
        Banner(
            "You've spent ${IndianRupee.formatWhole(b.spentPaise)} on ${b.category} this month, ${IndianRupee.formatWhole(b.overByPaise)} more than the ${IndianRupee.formatWhole(b.budgetPaise)} you planned. No stress: adjust the budget or keep an eye on it.",
            tone = Tone.WARNING,
            title = "${b.category} is over budget",
            icon = VfIcons.Warning,
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
        StatTile("Today", s.today, Modifier.weight(1f))
        StatTile("Last 7 days", s.last7Days, Modifier.weight(1f))
        StatTile("Last 30 days", s.last30Days, Modifier.weight(1f))
    }
    s.largestDebit?.let { big ->
        Text(
            "Largest payment in 30 days: ${IndianRupee.format(big.amountPaise)} · ${big.category} · ${shortDate(big.at)}",
            style = Vf.type.bodySmall, color = Vf.colors.textMuted,
        )
    }

    SectionHeader("Where it went", caption = "Last 30 days, by category")
    VfCard { CategoryBars(s.categories, s.budgets) }

    if (s.topPayees.isNotEmpty()) {
        SectionHeader("Top payees", caption = "Last 30 days")
        VfCard {
            s.topPayees.forEach { p ->
                Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
                    Text(p.counterparty.ifBlank { "Unknown" }, style = Vf.type.body, color = Vf.colors.text, modifier = Modifier.weight(1f))
                    VfChip("from a notification", tone = Tone.NEUTRAL, outlined = true)
                    Text("  ${p.count}×  ", style = Vf.type.caption, color = Vf.colors.textFaint)
                    Text(IndianRupee.formatWhole(p.spentPaise), style = Vf.type.time, color = Vf.colors.text)
                }
            }
        }
    }

    SectionHeader("Recent", count = s.recent.size, caption = "Tap a category to fix it")
    var open by remember { mutableStateOf<String?>(null) }
    var forPayee by remember { mutableStateOf(true) }
    s.recent.forEach { e ->
        ListRow(
            title = e.counterparty.ifBlank { "Unknown payee" },
            subtitle = shortDate(e.at) + " · " + e.source.removePrefix("upi.") + " · from a notification",
            meta = {
                VfChip(
                    e.category + if (e.categorySource == MoneyService.SOURCE_AUTO) " (auto)" else "",
                    tone = if (e.categorySource == MoneyService.SOURCE_AUTO) Tone.NEUTRAL else Tone.ACCENT,
                    onClick = { open = if (open == e.id) null else e.id },
                )
            },
            trailing = {
                val credit = e.direction == MoneyService.CREDIT
                Text(
                    (if (credit) "+" else "−") + IndianRupee.format(e.amountPaise),
                    style = Vf.type.time,
                    color = if (credit) Vf.colors.success else Vf.colors.text,
                )
            },
            onClick = { open = if (open == e.id) null else e.id },
            expanded = if (open == e.id) {
                {
                    Text("Category", style = Vf.type.caption, color = Vf.colors.textMuted)
                    ChipRows(PayeeCategorizer.ALL) { cat ->
                        VfChip(cat, selected = cat == e.category, tone = Tone.ACCENT, onClick = {
                            scope.launch { controller.categorize(e.id, cat, forPayee) }
                            open = null
                        })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = VfSpace.xs)) {
                        VfCheck(forPayee, { forPayee = !forPayee }, "Use for future payments from this payee")
                        Text("  Use for future payments from this payee", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
                    }
                }
            } else null,
        )
    }

    SectionHeader("Monthly budgets", caption = "Optional · a gentle note when a category goes over")
    BudgetEditor(s.budgets) { cat, text -> scope.launch { controller.setBudget(cat, text) } }
}

/** Wrapping chip rows without the opt-in FlowRow API: fixed [perRow] chips per row. */
@Composable
private fun ChipRows(labels: List<String>, perRow: Int = 6, chip: @Composable (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
        labels.chunked(perRow).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) { row.forEach { chip(it) } }
        }
    }
}

@Composable
private fun StatTile(label: String, w: MoneyWindow, modifier: Modifier = Modifier) {
    VfCard(modifier) {
        Text(label.uppercase(), style = Vf.type.overline, color = Vf.colors.textMuted)
        Text(IndianRupee.formatWhole(w.spentPaise), style = Vf.type.headline, color = Vf.colors.text)
        Text(
            "spent · ${w.debits} payment${if (w.debits == 1) "" else "s"}",
            style = Vf.type.caption, color = Vf.colors.textFaint,
        )
        if (w.receivedPaise > 0) Text("+${IndianRupee.formatWhole(w.receivedPaise)} received", style = Vf.type.bodySmall, color = Vf.colors.success)
    }
}

/** Horizontal bars (Canvas), one per category; a thin tick marks the monthly budget when one is set. */
@Composable
private fun CategoryBars(categories: List<CategoryTotal>, budgets: List<BudgetStatus>) {
    if (categories.isEmpty()) {
        Text("No spending in the last 30 days.", style = Vf.type.bodySmall, color = Vf.colors.textMuted)
        return
    }
    val max = categories.maxOf { it.spentPaise }.coerceAtLeast(1)
    val budgetBy = budgets.associateBy { it.category }
    val accent = Vf.colors.accent
    val track = Vf.colors.sunken
    val warn = Vf.colors.warning
    categories.forEach { c ->
        Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
            Text(c.category, style = Vf.type.bodySmall, color = Vf.colors.text, modifier = Modifier.width(110.dp))
            Box(Modifier.weight(1f).height(14.dp)) {
                val budget = budgetBy[c.category]
                Canvas(Modifier.fillMaxWidth().height(14.dp)) {
                    val r = CornerRadius(size.height / 2, size.height / 2)
                    drawRoundRect(track, size = size, cornerRadius = r)
                    val frac = (c.spentPaise.toFloat() / max.toFloat()).coerceIn(0.02f, 1f)
                    drawRoundRect(if (budget?.over == true) warn else accent, size = Size(size.width * frac, size.height), cornerRadius = r)
                    if (budget != null) {
                        val x = (budget.budgetPaise.toFloat() / max.toFloat()).coerceIn(0f, 1f) * size.width
                        drawLine(warn, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2f)
                    }
                }
            }
            Text("  " + IndianRupee.formatWhole(c.spentPaise), style = Vf.type.time, color = Vf.colors.text, modifier = Modifier.width(110.dp))
        }
    }
}

@Composable
private fun BudgetEditor(budgets: List<BudgetStatus>, onSet: (String, String) -> Unit) {
    VfCard {
        budgets.forEach { b ->
            Row(Modifier.fillMaxWidth().padding(vertical = VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
                Text(b.category, style = Vf.type.body, color = Vf.colors.text, modifier = Modifier.weight(1f))
                Text(
                    "${IndianRupee.formatWhole(b.spentPaise)} of ${IndianRupee.formatWhole(b.budgetPaise)}  ",
                    style = Vf.type.time, color = if (b.over) Vf.colors.warning else Vf.colors.textMuted,
                )
                VfButton("Remove", { onSet(b.category, "") }, kind = ButtonKind.GHOST, compact = true)
            }
        }
        var category by remember { mutableStateOf(PayeeCategorizer.FOOD) }
        var amount by remember { mutableStateOf("") }
        ChipRows(PayeeCategorizer.ALL.filter { it != PayeeCategorizer.INCOME }) { cat ->
            VfChip(cat, selected = cat == category, tone = Tone.ACCENT, onClick = { category = cat })
        }
        Row(Modifier.fillMaxWidth().padding(top = VfSpace.s), verticalAlignment = Alignment.CenterVertically) {
            VfTextField(amount, { amount = it }, placeholder = "Monthly budget for $category, e.g. 5000", modifier = Modifier.weight(1f), onSubmit = {
                onSet(category, amount)
                amount = ""
            })
            VfButton("Set", {
                onSet(category, amount)
                amount = ""
            }, kind = ButtonKind.PRIMARY, compact = true, modifier = Modifier.padding(start = VfSpace.s))
        }
    }
}

@Composable
private fun ConsentCard(consent: Boolean, onChange: (Boolean) -> Unit) {
    SectionHeader("Assistant access", caption = "OFF by default")
    VfCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            VfCheck(consent, { onChange(!consent) }, "Let the assistant see money totals")
            Column(Modifier.padding(start = VfSpace.s)) {
                Text("Let the assistant see money totals", style = Vf.type.bodyStrong, color = Vf.colors.text)
                Text(
                    "Totals and categories only, never payee names or single payments. Stays on your devices.",
                    style = Vf.type.bodySmall, color = Vf.colors.textMuted,
                )
            }
        }
    }
}

private fun shortDate(ms: Long): String {
    val dt = IstTime.toLocalDateTime(ms)
    val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    return "${dt.day} ${months[dt.month.number - 1]}, ${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}"
}

private const val SENSITIVITY_MONEY = "money"
private const val REFRESH_MS = 20_000L
