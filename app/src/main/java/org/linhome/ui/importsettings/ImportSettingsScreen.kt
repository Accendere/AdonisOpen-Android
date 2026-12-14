/*
 * Copyright (c) 2026 Adonis Open Contributors.
 *
 * This file is part of Adonis Open (fork of linhome-android).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linhome.ui.importsettings

import android.app.Dialog
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import org.linhome.MainActivity
import org.linhome.R
import org.linhome.utils.SipAddressList
import org.linhome.claim.ClaimContract
import org.linhome.customisation.Texts
import org.linhome.utils.AdonisConfig
import org.linhome.utils.DeviceImport
import org.linhome.utils.ImportChange
import org.linhome.utils.ImportPlan
import org.linhome.utils.ImportSelection
import org.linhome.utils.ImportSource
import org.linhome.webhooks.PollMode

/**
 * The full-screen "import settings" page: a summary with Apply on top, and "Show details" for people who
 * want to check every part and pick only some. Everything that changes something is pre-selected; what is
 * unchanged is listed, unselected. The setup (with the SIP password) stays in memory: never in an Intent.
 *
 * [siteMessage] is what the site said changed, in its own words, when it pushed these settings (`config_update`'s
 * summary, e.g. "Novo botão para abrir a garagem durante as chamadas"). It is the one part written for the people
 * using the app rather than for whoever checks the details, so it comes first, set apart, before anything technical.
 */
class ImportSettingsScreen(
    private val activity: MainActivity,
    private val config: AdonisConfig,
    private val plan: ImportPlan,
    private val onApply: (ImportSelection) -> Unit,
    private val onCancel: () -> Unit,
    private val siteMessage: String? = null
) {
    private var sip = plan.defaultSelection().sip
    private val devices = plan.defaultSelection().devices.toMutableSet()
    private var webhook = plan.defaultSelection().webhook

    private lateinit var dialog: Dialog
    private lateinit var applyButton: Button
    private lateinit var summary: LinearLayout

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(activity, id)

    private fun selection() = ImportSelection(sip, devices.toSet(), webhook)

    fun show(): Dialog {
        dialog = Dialog(activity, R.style.LinhomeTheme)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.color_c))
            fitsSystemWindows = true
        }
        root.addView(header())
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(20))
        }
        siteMessage?.trim()?.takeIf { it.isNotEmpty() }?.let { content.addView(siteMessageCard(it)) }
        content.addView(context())
        summary = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(summary)
        fillSummary()
        content.addView(details())
        root.addView(ScrollView(activity).apply { addView(content) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buttons())
        dialog.setContentView(root)
        dialog.setCancelable(true)
        dialog.setOnCancelListener { onCancel() }
        dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        updateApply()
        dialog.show()
        return dialog
    }

    private fun header(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(12))
        addView(ImageView(activity).apply { setImageResource(R.drawable.ic_linhome_icon) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            val site = ImportSource.siteLabel(
                config.siteName,
                config.claimUrl?.let { ClaimContract.hostOf(it) },
                config.webhook?.displayHost,
                config.sip?.domain
            )
            addView(text(site?.let { Texts.get("import_title_from_site", it) } ?: Texts.get("import_title"), 20f, bold = true))
            val from = config.claimUrl?.let { Texts.get("adonis_claim_from", ClaimContract.hostOf(it)) }
            from?.takeIf { config.siteName != null }?.let { addView(text(it, 13f, secondary = true)) }
        })
    }

    /**
     * The site's own words about what changed: a card tinted with the accent colour, with an accent bar on its start
     * edge and larger text than anything below it, so it reads first.
     */
    private fun siteMessageCard(message: String): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        val radius = dp(12).toFloat()
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = radius
            setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(color(R.color.color_a), 0x26))
        }
        clipToOutline = true
        addView(View(activity).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadii = floatArrayOf(radius, radius, 0f, 0f, 0f, 0f, radius, radius)
                setColor(color(R.color.color_a))
            }
        }, LinearLayout.LayoutParams(dp(5), ViewGroup.LayoutParams.MATCH_PARENT))
        addView(text(message, 18f, bold = true).apply {
            setPadding(dp(14), dp(14), dp(16), dp(14))
            setLineSpacing(0f, 1.15f)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(12)
        }
    }

    /** Why this screen opened, and that nothing changes until Apply (people opening a link from another app may not expect it). */
    private fun context(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(color(R.color.color_f))
        }
        val why = config.source?.let { Texts.get(it.textKey) }
        val line = listOfNotNull(why, Texts.get("import_nothing_until_apply")).joinToString(" ")
        addView(text(line, 14f))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
    }

    // ---------- summary ----------

    private fun fillSummary() {
        summary.removeAllViews()
        if (plan.nothingChanges) {
            summary.addView(text(Texts.get("import_nothing_changes"), 15f).withMargins(top = 8))
        } else {
            summary.addView(text(Texts.get("import_summary_intro"), 15f).withMargins(top = 4, bottom = 8))
        }
        plan.siteLabel(config.siteName)?.let { name ->
            summary.addView(bullet(Texts.get(if (plan.site?.isNew == true) "import_site_new" else "import_site_known", name)))
        }
        plan.sip?.let { s ->
            val line = when (s.change) {
                ImportChange.NEW -> Texts.get("import_sip_new", s.incoming.username + "@" + s.incoming.domain)
                ImportChange.UNCHANGED -> Texts.get("import_sip_unchanged", s.incoming.username + "@" + s.incoming.domain)
                else -> when {
                    // Another account while sites use the current one: kept unless the person ticks the account below.
                    plan.keepsCurrentAccountByDefault && !sip -> Texts.get("import_sip_kept", s.replaces!!)
                    s.replaces != null -> Texts.get("import_sip_replaces", s.incoming.username + "@" + s.incoming.domain, s.replaces)
                    s.differences == listOf("password") -> Texts.get("import_sip_password_changed", s.incoming.username + "@" + s.incoming.domain)
                    else -> Texts.get("import_sip_changed", s.incoming.username + "@" + s.incoming.domain, s.differences.joinToString(", ") { label(it) })
                }
            }
            summary.addView(bullet(line, warn = s.replaces != null && sip))
        }
        if (plan.devices.isNotEmpty()) {
            val new = plan.devices.count { it.change == ImportChange.NEW }
            val changed = plan.devices.count { it.change == ImportChange.CHANGED }
            val same = plan.devices.count { it.change == ImportChange.UNCHANGED }
            val removed = plan.devices.count { it.change == ImportChange.REMOVED }
            // Only the counts that aren't zero: "Doors: 2 new", "Doors: 1 updated, 3 unchanged".
            val parts = listOfNotNull(
                new.takeIf { it > 0 }?.let { Texts.get("import_doors_new", it.toString()) },
                changed.takeIf { it > 0 }?.let { Texts.get("import_doors_updated", it.toString()) },
                same.takeIf { it > 0 }?.let { Texts.get("import_doors_unchanged", it.toString()) },
                removed.takeIf { it > 0 }?.let { Texts.get("import_doors_removed", it.toString()) }
            )
            summary.addView(bullet(Texts.get("import_doors_summary", parts.joinToString(", "))))
        }
        plan.webhook?.let { w ->
            val line = when (w.change) {
                ImportChange.REMOVED -> Texts.get("import_webhook_removed")
                ImportChange.UNCHANGED -> Texts.get("import_webhook_unchanged", w.incoming!!.displayHost)
                else -> Texts.get("import_webhook_summary", w.incoming!!.displayHost, eventCount(w.incoming).toString())
            }
            summary.addView(bullet(line))
        }
    }

    private fun eventCount(w: org.linhome.webhooks.WebhookConfig): Int = w.events?.size ?: 1

    // ---------- details ----------

    private fun details(): View {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val toggle = text("▸ " + Texts.get("import_show_details"), 15f, accent = true).apply {
            setPadding(0, dp(18), 0, dp(6))
            isClickable = true
            isFocusable = true
        }
        toggle.setOnClickListener {
            val open = container.visibility != View.VISIBLE
            container.visibility = if (open) View.VISIBLE else View.GONE
            toggle.text = (if (open) "▾ " else "▸ ") + Texts.get(if (open) "import_hide_details" else "import_show_details")
        }
        plan.sip?.let { s ->
            container.addView(sectionTitle(Texts.get("import_section_account")))
            container.addView(check(
                "${s.incoming.username}@${s.incoming.domain}",
                listOfNotNull(
                    Texts.get("import_transport", (s.incoming.transport ?: "udp").uppercase()),
                    s.incoming.proxy?.let { Texts.get("import_proxy", it) },
                    changeNote(s.change, s.differences),
                    s.replaces?.let { Texts.get("import_replaces_account", it) },
                    if (plan.keepsCurrentAccountByDefault) Texts.get("import_sip_one_account") else null
                ),
                checked = sip, enabled = s.change != ImportChange.UNCHANGED
            ) {
                sip = it
                fillSummary()
                updateApply()
            })
        }
        if (plan.devices.isNotEmpty()) {
            container.addView(sectionTitle(Texts.get("import_section_doors")))
            plan.devices.forEach { d -> container.addView(deviceRow(d)) }
        }
        plan.webhook?.let { w ->
            container.addView(sectionTitle(Texts.get("import_section_webhook")))
            if (w.change == ImportChange.REMOVED || w.incoming == null) {
                container.addView(check(Texts.get("import_webhook_removed"), emptyList(), webhook, true) { webhook = it; updateApply() })
            } else {
                val cfg = w.incoming
                val lines = mutableListOf(
                    Texts.get("import_webhook_domain", cfg.displayHost),
                    Texts.get(if (cfg.auth == org.linhome.webhooks.WebhookAuth.BEARER) "import_webhook_auth_token" else "import_webhook_auth_none")
                )
                lines += when (cfg.pollMode) {
                    PollMode.ALWAYS -> Texts.get("import_webhook_poll_always", cfg.pollingIntervalSeconds.toString())
                    PollMode.FOREGROUND_ONLY -> Texts.get("import_webhook_poll_foreground", cfg.pollingIntervalSeconds.toString())
                    PollMode.NEVER -> Texts.get("import_webhook_poll_never")
                }
                changeNote(w.change, w.differences)?.let { lines += it }
                if (w.replacesLocalEdits) lines += Texts.get("import_webhook_replaces_edits")
                val row = check(cfg.displayHost, lines, webhook, w.change != ImportChange.UNCHANGED) { webhook = it; updateApply() }
                container.addView(row)
                container.addView(ChipGroup(activity).apply {
                    setPadding(dp(36), 0, 0, dp(8))
                    val names = cfg.events?.sorted() ?: listOf("state")
                    names.forEach { name ->
                        addView(Chip(activity).apply {
                            text = name
                            isClickable = false
                            isCheckable = false
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        })
                    }
                })
            }
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(toggle)
            addView(container)
        }
    }

    private fun deviceRow(d: DeviceImport): View {
        val dev = d.incoming
        val actions = dev.actions.joinToString(", ") { "${Texts.get(org.linhome.utils.AdonisProvisioner.mapActionType(it.type))} (${it.code})" }
        // The pair door by its name in this link (or on the phone), else its address.
        val pairName = dev.pair?.let { pair ->
            plan.devices.firstOrNull { other -> other !== d && org.linhome.utils.PairDoors.sameAddress(
                org.linhome.utils.AdonisProvisioner.formatDoorAddress(other.incoming.address, plan.sip?.incoming?.domain),
                org.linhome.utils.AdonisProvisioner.formatDoorAddress(pair, plan.sip?.incoming?.domain)
            ) }?.incoming?.name
                ?: org.linhome.store.DeviceStore.findByDoorAddress(org.linhome.utils.AdonisProvisioner.formatDoorAddress(pair, plan.sip?.incoming?.domain))?.name
                ?: pair
        }
        val lines = listOfNotNull(
            if (dev.isCamera) Texts.get(org.linhome.utils.CameraAddress.DEVICE_TYPE) else dev.address,
            pairName?.let { Texts.get("import_door_pair", it) },
            SipAddressList.split(dev.alternativeAddress).takeIf { it.isNotEmpty() }?.let { alternatives ->
                // Several addresses: one per line under a plural label.
                if (alternatives.size == 1) Texts.get("import_door_alternative", alternatives[0])
                else (listOf(Texts.get("import_door_alternatives")) + alternatives).joinToString("\n")
            },
            actions.takeIf { it.isNotBlank() },
            if (d.change == ImportChange.CHANGED && d.matchesName != null && d.matchesName != dev.name) Texts.get("import_door_replaces", d.matchesName) else null,
            changeNote(d.change, d.differences)
        )
        return check(dev.name, lines, d.index in devices, d.change != ImportChange.UNCHANGED) { on ->
            if (on) devices += d.index else devices -= d.index
            updateApply()
        }
    }

    private fun changeNote(change: ImportChange, differences: List<String>): String? = when (change) {
        ImportChange.NEW -> Texts.get("import_badge_new")
        ImportChange.UNCHANGED -> Texts.get("import_badge_unchanged")
        ImportChange.REMOVED -> Texts.get("import_badge_removed")
        ImportChange.CHANGED -> Texts.get("import_badge_changed", differences.joinToString(", ") { label(it) })
    }

    private fun label(difference: String): String = Texts.get("import_field_$difference")

    // ---------- building blocks ----------

    private fun buttons(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        setPadding(dp(16), dp(8), dp(16), dp(16))
        setBackgroundColor(color(R.color.color_f))
        addView(Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
            text = activity.getString(android.R.string.cancel)
            setOnClickListener {
                dialog.setOnCancelListener(null)
                dialog.dismiss()
                onCancel()
            }
        })
        applyButton = Button(activity).apply {
            text = Texts.get("import_apply")
            setOnClickListener {
                val chosen = selection()
                dialog.setOnCancelListener(null)
                dialog.dismiss()
                onApply(chosen)
            }
        }
        addView(applyButton)
    }

    private fun updateApply() {
        val enabled = !selection().isEmpty
        applyButton.isEnabled = enabled
        applyButton.alpha = if (enabled) 1f else 0.5f
    }

    private fun sectionTitle(title: String) = text(title.uppercase(), 12f, bold = true, secondary = true).withMargins(top = 16, bottom = 4)

    private fun check(title: String, lines: List<String>, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(6))
            val box = CheckBox(activity).apply {
                text = title
                isChecked = checked
                isEnabled = enabled
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.color_b))
                setOnCheckedChangeListener { _, on -> onChange(on) }
            }
            addView(box)
            lines.forEach { addView(text(it, 13f, secondary = true).apply { setPadding(dp(36), 0, 0, 0) }) }
        }

    private fun bullet(line: String, warn: Boolean = false) = text("•  $line", 15f).apply {
        if (warn) setTextColor(android.graphics.Color.parseColor("#D97706"))
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun text(value: String, sizeSp: Float, bold: Boolean = false, secondary: Boolean = false, accent: Boolean = false) =
        TextView(activity).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color(if (accent) R.color.color_a else if (secondary) R.color.color_g else R.color.color_b))
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun <T : View> T.withMargins(top: Int = 0, bottom: Int = 0): T {
        setPadding(paddingLeft, dp(top), paddingRight, dp(bottom))
        return this
    }
}
