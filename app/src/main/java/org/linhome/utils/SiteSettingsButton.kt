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
package org.linhome.utils

import android.app.Activity
import android.content.res.ColorStateList
import android.widget.LinearLayout
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import org.linhome.MainActivity
import org.linhome.claim.Claims
import org.linhome.customisation.Texts
import org.linhome.customisation.Theme
import org.linhome.sites.Site
import org.linhome.webhooks.ConfigRequest
import org.linhome.webhooks.Webhooks

/**
 * "Get the latest settings": the site answers a link (`config_request`), which opens the import screen like any
 * other. Offered where someone looks when something is off: a door's details, the Account screen, the site's card
 * in Settings.
 */
object SiteSettingsButton {

    /** The sites that can be asked: those the phone has a connection to. */
    fun sites(): List<Site> = Webhooks.siteList().filter { Webhooks.config(it.id) != null }

    fun create(fragment: Fragment, site: Site, label: String = Texts.get("settings_site_get_config")): MaterialButton {
        val button = MaterialButton(fragment.requireContext()).apply {
            text = label
            isAllCaps = false
            // The shape of the app's own buttons, which this one sits among.
            letterSpacing = 0f
            textSize = 16f
            minimumHeight = (52 * resources.displayMetrics.density).toInt()
            cornerRadius = (26 * resources.displayMetrics.density).toInt()
            backgroundTintList = ColorStateList.valueOf(Theme.getColor("color_a"))
            setTextColor(Theme.getColor("color_c"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        button.setOnClickListener {
            button.isEnabled = false
            Webhooks.launchOnMain {
                val answer = Webhooks.requestConfig(site.id)
                button.isEnabled = true
                // Left the screen meanwhile: nothing to show it on.
                val main = fragment.activity as? MainActivity ?: return@launchOnMain
                if (fragment.view == null) return@launchOnMain
                when (answer) {
                    is ConfigRequest.Link -> Claims.start(main, answer.claimUrl, ImportSource.SITE_UPDATE, site.displayName)
                    ConfigRequest.Unsupported -> say(main, Texts.get("settings_site_get_config_unsupported", site.displayName))
                    ConfigRequest.Failed -> say(main, Texts.get("settings_site_get_config_failed", site.displayName))
                }
            }
        }
        return button
    }

    private fun say(activity: Activity, message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
