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
package org.linhome.ui.devices

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.linhome.GenericFragment
import org.linhome.customisation.Texts
import org.linhome.customisation.Theme
import org.linhome.utils.HomeAssistantApp
import org.linhome.webhooks.DoorRouting
import org.linhome.webhooks.DoorRoutings
import org.linhome.webhooks.RoutingIcons
import org.linhome.webhooks.RoutingSetResult

/**
 * The bottom sheet behind a door's "Rings at" line: its options (the current one checked, "none" when the site
 * allows it), a tap changes it through `routing_set` with progress on the row, and "Open in Home Assistant" at the
 * bottom when the site gave the door page and the Home Assistant app is installed.
 */
class RoutingSheet private constructor(
    private val context: Context,
    private val siteId: String,
    private var routing: DoorRouting
) {
    companion object {
        /** Shows [door]'s sheet (its name as the site spells it); nothing when [siteId] gives no routing for it. */
        fun show(fragment: GenericFragment, siteId: String, door: String) {
            val routing = DoorRoutings.get(siteId, door) ?: return
            RoutingSheet(fragment.requireContext(), siteId, routing).show()
        }

        /** Requests outlive the sheet: a change the person made still lands in the Doors list after a dismiss. */
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        /** How long the new check shows before the sheet closes by itself. */
        private const val CLOSE_AFTER_MS = 450L
    }

    private val dialog = BottomSheetDialog(context)
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val error = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(Theme.getColor("color_e"))
        setPadding(dp(24), 0, dp(24), dp(8))
        visibility = View.GONE
    }

    /** The target being changed to (its row shows progress); [busy] while a change runs. */
    private var pending: String? = null
    private var busy = false

    private fun show() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(20), 0, dp(24))
            background = GradientDrawable().apply {
                setColor(Theme.getColor("color_d"))
                val r = 20f * density
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }
        root.addView(TextView(context).apply {
            text = routing.titleOr(Texts.get("door_routing_title"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Theme.getColor("color_b"))
            setPadding(dp(24), 0, dp(24), 0)
        })
        root.addView(TextView(context).apply {
            text = routing.door
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Theme.getColor("color_g"))
            setPadding(dp(24), dp(2), dp(24), dp(12))
        })
        root.addView(error)
        root.addView(rows)
        alsoRows()?.let { root.addView(it) }
        homeAssistantRow()?.let { row ->
            root.addView(View(context).apply { setBackgroundColor(Theme.getColor("color_h")) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(8); bottomMargin = dp(4) })
            root.addView(row)
        }
        buildRows()
        dialog.setContentView(root)
        dialog.setOnShowListener {
            // The sheet's own surface would show around the rounded corners.
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.setBackgroundColor(Color.TRANSPARENT)
        }
        dialog.show()
    }

    /** "Also in the apps of" and every name (the door row shows only the first few); null when there is nobody. */
    private fun alsoRows(): View? {
        if (routing.alsoRinging.isEmpty()) return null
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(4))
            addView(TextView(context).apply {
                text = Texts.get("door_routing_also_title")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(Theme.getColor("color_g"))
            })
            addView(TextView(context).apply {
                text = routing.alsoRinging.joinToString(", ")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(Theme.getColor("color_b"))
                setPadding(0, dp(2), 0, 0)
            })
        }
    }

    /** One row per option, then "none" when allowed. */
    private fun buildRows() {
        rows.removeAllViews()
        routing.options.forEach { option ->
            rows.addView(row(option.target, option.label, option.icon))
        }
        if (routing.allowNone) {
            rows.addView(row(null, routing.noneLabel ?: Texts.get("door_routing_none"), routing.noneIcon ?: "bell-off"))
        }
        // A current target the options don't list still shows, checked, so the person sees where it rings.
        val current = routing.current
        if (current != null && routing.options.none { it.target == current }) {
            rows.addView(row(current, routing.label(Texts.get("door_routing_none")), null), 0)
        }
    }

    private fun row(target: String?, label: String, icon: String?): View {
        val isCurrent = target == routing.current
        val isPending = busy && target == pending
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(24), dp(6), dp(20), dp(6))
            val ripple = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            setBackgroundResource(ripple.resourceId)
            alpha = if (busy && !isPending) 0.5f else 1f
            addView(ImageView(context).apply {
                Theme.setIcon(if (target == null) RoutingIcons.themeIcon(icon ?: "bell-off") else RoutingIcons.themeIcon(icon), this)
                imageTintList = Theme.buildSingleColorStateList("color_a")
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(18) })
            addView(TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(Theme.getColor("color_b"))
                if (isCurrent) typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            when {
                isPending -> addView(ProgressBar(context).apply {
                    isIndeterminate = true
                    contentDescription = Texts.get("door_routing_changing")
                }, LinearLayout.LayoutParams(dp(22), dp(22)))
                isCurrent -> addView(ImageView(context).apply {
                    Theme.setIcon("icons/check", this)
                    imageTintList = Theme.buildSingleColorStateList("color_a")
                }, LinearLayout.LayoutParams(dp(22), dp(22)))
            }
            contentDescription = if (isCurrent) "$label ✓" else label
            isSelected = isCurrent
            setOnClickListener { choose(target) }
        }
    }

    private fun choose(target: String?) {
        if (busy || target == routing.current) return
        busy = true
        pending = target
        error.visibility = View.GONE
        buildRows()
        scope.launch {
            val result = DoorRoutings.set(siteId, routing.door, target)
            busy = false
            pending = null
            when (result) {
                is RoutingSetResult.Done -> {
                    routing = result.routing ?: routing.withCurrent(target, null)
                    buildRows()
                    delay(CLOSE_AFTER_MS)
                    if (dialog.isShowing) dialog.dismiss()
                }
                is RoutingSetResult.Failed -> {
                    error.text = result.message?.let { Texts.get("door_routing_failed_because", it) } ?: Texts.get("door_routing_failed")
                    error.visibility = View.VISIBLE
                    buildRows()
                }
            }
        }
    }

    /** "Open in Home Assistant": only when the site gave the door page and the Home Assistant app is installed. */
    private fun homeAssistantRow(): View? {
        val path = routing.haPath ?: return null
        val pkg = HomeAssistantApp.installedPackage(context) ?: return null
        return TextView(context).apply {
            text = Texts.get("door_routing_open_home_assistant")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Theme.getColor("color_a"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(24), 0, dp(24), 0)
            val ripple = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            setBackgroundResource(ripple.resourceId)
            setOnClickListener {
                dialog.dismiss()
                HomeAssistantApp.open(context, pkg, path)
            }
        }
    }
}
