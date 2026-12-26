package com.vaultflow.core

import android.app.Activity
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import com.vaultflow.shared.sync.FoundDesk
import com.vaultflow.shared.sync.PhoneSyncUiState

/**
 * Plain views of the pairing screen (no UI-module dependency). 6-digit pairing first (owner decision
 * 2026-12-26): "Pair with laptop" -> found laptops by name, or an address field -> the digits with Match /
 * Don't match. The QR scan / pasted code sits under "Other ways to pair". All updates run on the main thread.
 */
internal class PairViews(private val a: Activity, private val on: Actions) {
    interface Actions {
        fun findLaptops()
        fun pairAddress(address: String)
        fun confirm(match: Boolean)
        fun pairCode(code: String)
        fun showOtherWays()
        fun saveLaptopAddress(text: String)
        fun syncNow()
        fun unpairAll()

        /** B1: open Saathi Link so it can ask for local network access. */
        fun allowLink()
    }

    private val dp = a.resources.displayMetrics.density
    val status = TextView(a).apply { setText(R.string.sync_starting) }
    private val linkNote = TextView(a).apply { setText(R.string.pair_link_local_network); visibility = View.GONE }
    private val linkButton = button(R.string.pair_link_allow) { on.allowLink() }.apply { visibility = View.GONE }
    private val digits = TextView(a).apply { textSize = 56f; gravity = Gravity.CENTER; visibility = View.GONE }
    private val question = TextView(a).apply { setText(R.string.pair_sas_question); textSize = 18f; visibility = View.GONE }
    private val matchRow = row(button(R.string.pair_match) { on.confirm(true) }, button(R.string.pair_no_match) { on.confirm(false) }).apply { visibility = View.GONE }
    private val found = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val address = EditText(a).apply { setHint(R.string.pair_address_hint); isSingleLine = true }
    private val addressRow = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(address)
        addView(button(R.string.pair_with_address) { on.pairAddress(address.text.toString()) })
    }
    private val findButton = button(R.string.pair_with_laptop) { on.findLaptops() }
    val preview = TextureView(a)
    private val code = EditText(a).apply { setHint(R.string.pair_paste_hint); minLines = 2 }
    private val other = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (280 * dp).toInt()))
        addView(code)
        addView(button(R.string.pair_with_code) { on.pairCode(code.text.toString()).also { code.setText("") } })
    }
    private val laptopAddress = EditText(a).apply { setHint(R.string.laptop_address_hint); isSingleLine = true }
    private val laptopAddressRow = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(laptopAddress)
        addView(button(R.string.pair_save_address) { on.saveLaptopAddress(laptopAddress.text.toString()) })
    }

    private val syncNowButton = button(R.string.pair_sync_now) { on.syncNow() }
    private val unpairButton = button(R.string.pair_unpair_all) { on.unpairAll() }

    val root: View = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (16 * dp).toInt()
        setPadding(pad, pad, pad, pad)
        addView(TextView(a).apply { setText(R.string.pair_label); textSize = 22f })
        addView(status)
        addView(linkNote)
        addView(linkButton)
        addView(digits)
        addView(question)
        addView(matchRow)
        addView(findButton)
        addView(found)
        addView(addressRow)
        addView(button(R.string.pair_other_ways) { other.visibility = View.VISIBLE; on.showOtherWays() })
        addView(other)
        addView(laptopAddressRow)
        addView(syncNowButton)
        addView(unpairButton)
    }

    /** Main thread only. [extra] = LINK hints that need the composition; [needsLinkPermission] = bug B1 banner. */
    fun render(s: PhoneSyncUiState, extra: String, needsLinkPermission: Boolean = false) {
        for (v in listOf(linkNote, linkButton)) v.visibility = if (needsLinkPermission) View.VISIBLE else View.GONE
        // Screens audit 2026-12-26: readable status, no node ids or counters ("Linked to your laptop · last sync 14:10").
        status.text = buildString {
            append(if (s.peers.isEmpty()) "Not paired yet" else if (s.peers.size == 1) "Linked to your laptop" else "Linked to ${s.peers.size} devices")
            s.lastSession?.let { append(if (it.ok) " · last sync ${com.vaultflow.shared.ui.IstFormatter.formatTime(it.startedAtMs)}" else " · last sync failed") }
            s.message?.takeUnless { needsLinkPermission && s.linkNeedsLocalNetwork }?.let { append(if (s.warning) "\nWarning: $it" else "\n$it") }
            append(extra)
            if (s.peers.any { (it.tailnetHint ?: it.manualAddress) != null }) append("\nAlso syncs when you are away (Tailscale).")
        }
        syncNowButton.visibility = if (s.peers.isEmpty()) View.GONE else View.VISIBLE
        unpairButton.visibility = if (s.peers.isEmpty()) View.GONE else View.VISIBLE
        val sas = s.sas
        digits.text = sas?.digits.orEmpty()
        for (v in listOf(digits, question, matchRow)) v.visibility = if (sas != null) View.VISIBLE else View.GONE
        if (sas != null) question.text = a.getString(R.string.pair_sas_question_named, sas.peerName)
        findButton.isEnabled = !s.pairing
        renderFound(s.found, s.searched && !s.pairing)
        val needs = s.peers.firstOrNull { it.needsLaptopAddress }
        laptopAddressRow.visibility = if (needs != null) View.VISIBLE else View.GONE
        if (needs != null && laptopAddress.text.isEmpty()) needs.manualAddress?.let(laptopAddress::setText)
    }

    private fun renderFound(list: List<FoundDesk>, show: Boolean) {
        found.removeAllViews()
        if (!show) return
        for (d in list) found.addView(labelButton(a.getString(R.string.pair_found_desk, d.name, d.address)) { on.pairAddress(d.address) })
        addressRow.visibility = View.VISIBLE // none found -> type it; several -> still allowed
        if (list.isEmpty()) found.addView(TextView(a).apply { setText(R.string.pair_none_found) })
    }

    fun appendStatus(line: String) {
        status.append("\n$line")
    }

    private fun button(@StringRes label: Int, onClick: () -> Unit) = labelButton(a.getString(label), onClick)

    private fun labelButton(label: String, onClick: () -> Unit) = Button(a).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: View) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it) }
    }
}
