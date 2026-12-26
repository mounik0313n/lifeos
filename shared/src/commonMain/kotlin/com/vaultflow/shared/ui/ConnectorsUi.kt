package com.vaultflow.shared.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.SectionHeader
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfSpace

/** One connector row on Settings → Connectors (content-free: state, counters, last pull). */
data class ConnectorRowUi(
    val id: String,
    val name: String,
    val purpose: String,
    /** READY | NEEDS_PERMISSION | UNAVAILABLE | OFF */
    val state: String,
    val enabled: Boolean,
    val lastPullAt: Long? = null,
    val detail: String = "",
)

data class ConnectorsUiState(val rows: List<ConnectorRowUi> = emptyList())

/** Settings → Connectors intents. Handled by the platform (permissions / OS settings are platform-only). */
sealed interface ConnectorsIntent : VaultFlowIntent {
    data class SetEnabled(val connectorId: String, val enabled: Boolean) : ConnectorsIntent
    data class Grant(val connectorId: String) : ConnectorsIntent
    data object PullNow : ConnectorsIntent
}

/** Minimal Connectors section; hidden where no platform connector exists (Desk gets the data via sync). */
@Composable
internal fun ConnectorsSection(state: ConnectorsUiState, onIntent: (VaultFlowIntent) -> Unit, extra: List<PlatformSettingRow> = emptyList()) {
    if (state.rows.isEmpty() && extra.isEmpty()) return
    SectionHeader("Phone data", caption = "Read on this phone only. Nothing leaves it.")
    VfCard {
        Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            state.rows.forEachIndexed { i, r ->
                if (i > 0) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name, style = Vf.type.bodyStrong, color = Vf.colors.text)
                        val last = r.lastPullAt?.let { "updated " + IstFormatter.formatShort(it) } ?: if (r.enabled) "not updated yet" else ""
                        Text(listOf(r.purpose, last, r.detail).filter { it.isNotBlank() }.joinToString(" · "), style = Vf.type.bodySmall, color = Vf.colors.textMuted)
                    }
                    Spacer(Modifier.width(VfSpace.s))
                    when {
                        !r.enabled -> VfButton("Turn on", { onIntent(ConnectorsIntent.SetEnabled(r.id, true)) }, kind = ButtonKind.GHOST, compact = true)
                        r.state == "NEEDS_PERMISSION" -> VfButton("Allow", { onIntent(ConnectorsIntent.Grant(r.id)) }, compact = true)
                        r.state == "UNAVAILABLE" -> VfChip("Unavailable", tone = Tone.WARNING)
                        else -> VfButton("Turn off", { onIntent(ConnectorsIntent.SetEnabled(r.id, false)) }, kind = ButtonKind.GHOST, compact = true)
                    }
                    if (r.enabled && r.state == "READY") {
                        Spacer(Modifier.width(VfSpace.xs))
                        VfChip("On", tone = Tone.SUCCESS)
                    }
                }
            }
            // Platform rows (phone: notification access for UPI) sit in the same card.
            extra.forEachIndexed { i, r ->
                if (i > 0 || state.rows.isNotEmpty()) VfDivider(Modifier.padding(vertical = VfSpace.xs))
                PlatformRow(r)
            }
            if (state.rows.isNotEmpty()) VfButton("Update now", { onIntent(ConnectorsIntent.PullNow) }, kind = ButtonKind.GHOST, icon = VfIcons.Refresh, compact = true)
        }
    }
}
