package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.patterns.PatternsUi
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.tr
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Gap
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfSpace

/** Patterns section actions; each ends in an EXISTING command (habit / slot created, card dismissed). */
data class PatternActions(
    val accept: (insightId: String) -> Unit = {},
    val hide: (insightId: String) -> Unit = {},
)

/**
 * Dashboard "Patterns" (owner decision 2026-12-26): up to 3 insights from [com.vaultflow.shared.patterns.PatternsEngine],
 * or one "Learning your patterns · N of 14 days" line. Kit + theme only (solid accent, no gradients).
 */
@Composable
fun PatternsSection(model: PatternsUi?, actions: PatternActions, message: String? = null, modifier: Modifier = Modifier) {
    if (model == null) return
    val c = Vf.colors
    VfCard(modifier) {
        Text(tr(S.PAT_TITLE), style = Vf.type.label, color = c.textMuted)
        Gap(VfSpace.xs)
        when {
            model.learning -> Text(tr(S.PAT_LEARNING, model.dataDays, model.minDays), style = Vf.type.body, color = c.text)
            model.insights.isEmpty() -> Text(tr(S.PAT_NONE), style = Vf.type.body, color = c.textMuted)
            else -> model.insights.forEachIndexed { i, ins ->
                if (i > 0) Gap(VfSpace.m)
                Text(ins.sentence, style = Vf.type.bodyStrong, color = c.text)
                Gap(VfSpace.xs)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    VfChip(tr(if (ins.strong) S.PAT_STRONG else S.PAT_POSSIBLE), tone = if (ins.strong) Tone.ACCENT else Tone.NEUTRAL)
                    Text(ins.evidence, style = Vf.type.caption, color = c.textMuted, modifier = Modifier.weight(1f))
                    // Hide sits on the evidence row so a long action label never pushes it off a phone screen.
                    VfButton(tr(S.PAT_HIDE), { actions.hide(ins.id) }, kind = ButtonKind.GHOST, compact = true)
                }
                ins.suggestedAction?.let { a ->
                    Gap(VfSpace.xs)
                    VfButton(a.label, { actions.accept(ins.id) }, kind = ButtonKind.AI, compact = true) // soft: up to 3 per card, so none is a solid primary
                }
            }
        }
        if (!message.isNullOrBlank()) {
            Gap(VfSpace.xs)
            Text(message, style = Vf.type.caption, color = c.textMuted)
        }
        Gap(VfSpace.s)
        Text(tr(S.PAT_FOOTER), style = Vf.type.caption, color = c.textFaint)
    }
}
