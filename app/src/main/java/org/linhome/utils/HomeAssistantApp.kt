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

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.linphone.core.tools.Log

/** The Home Assistant companion app: whether it is installed, and opening one of its pages. */
object HomeAssistantApp {
    private val PACKAGES = listOf("io.homeassistant.companion.android", "io.homeassistant.companion.android.minimal")

    /** The installed Home Assistant app's package (full or minimal build), or null. */
    fun installedPackage(context: Context): String? =
        PACKAGES.firstOrNull { pkg ->
            runCatching { context.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
        }

    /** Opens [path] (`/dashboard/view`) in [pkg] (`homeassistant://navigate<path>`), else just the app. */
    fun open(context: Context, pkg: String, path: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("homeassistant://navigate$path")).setPackage(pkg)
        if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w("[HomeAssistantApp] Couldn't open Home Assistant: ${e.javaClass.simpleName}")
            context.packageManager.getLaunchIntentForPackage(pkg)?.let { runCatching { context.startActivity(it) } }
        }
    }
}
