package com.vaultflow.shared.ui.onboarding

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.vaultflow.shared.onboarding.RescheduleOptions
import com.vaultflow.shared.onboarding.UserProfile
import com.vaultflow.shared.ui.HumanFormat
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.plus

/**
 * First-week fix (§7): the reminder notification's "Reschedule" sheet. In 1 hour / Tonight / Tomorrow morning, or
 * Pick a day (next 7) and a time (30-min steps). [onPick] gets the new UTC epoch ms; the caller moves the reminder
 * (and the task's due) through `ReminderEngine.rescheduleWithItem`.
 */
@Composable
fun RescheduleSheet(title: String?, nowMs: Long, profile: UserProfile, onPick: (Long) -> Unit, onCancel: () -> Unit) {
    var picking by remember { mutableStateOf(false) }
    var dayOffset by remember { mutableStateOf(1) }
    var minute by remember { mutableStateOf((profile.wakeMin + 30).coerceAtMost(12 * 60) / 30 * 30) }
    VfCard(Modifier.padding(VfSpace.l), raised = true) {
        Text("Reschedule", style = Vf.type.title, color = Vf.colors.text)
        if (title != null) Text(title, style = Vf.type.body, color = Vf.colors.textMuted, maxLines = 2)
        Spacer(Modifier.size(VfSpace.m))
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            for (o in RescheduleOptions.quick(nowMs, profile)) {
                VfButton(o.label, { onPick(o.atMs) }, Modifier.fillMaxWidth(), icon = VfIcons.Clock, touch = true)
            }
            VfButton("Pick a day and time", { picking = !picking }, Modifier.fillMaxWidth(), kind = ButtonKind.GHOST, icon = VfIcons.Plan, touch = true)
        }
        if (picking) {
            Spacer(Modifier.size(VfSpace.m))
            val today = com.vaultflow.shared.model.IstTime.toLocalDateTime(nowMs).date
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                for (d in 0..6) {
                    VfChip(HumanFormat.friendlyDay(today.plus(DatePeriod(days = d)).toString(), nowMs), selected = d == dayOffset, tone = Tone.ACCENT, onClick = { dayOffset = d })
                }
            }
            Spacer(Modifier.size(VfSpace.s))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                for (m in (6 * 60)..(23 * 60) step 30) {
                    VfChip(RescheduleOptions.clock12(m), selected = m == minute, tone = Tone.ACCENT, onClick = { minute = m })
                }
            }
            Spacer(Modifier.size(VfSpace.s))
            val at = RescheduleOptions.pick(nowMs, dayOffset, minute)
            VfButton(if (at == null) "That time has passed" else "Set", { at?.let(onPick) }, Modifier.fillMaxWidth(), kind = ButtonKind.PRIMARY, enabled = at != null, touch = true)
        }
        Spacer(Modifier.size(VfSpace.s))
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.weight(1f))
            VfButton("Cancel", onCancel, kind = ButtonKind.GHOST, touch = true)
            Spacer(Modifier.width(VfSpace.xs))
        }
    }
}
