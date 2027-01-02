/*
 * Copyright (c) 2026 Adonis Open Contributors.
 *
 * This file is part of Adonis Open (fork of linhome-android,
 * see https://www.linhome.org).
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

package org.linhome.store

import android.content.Context
import org.linhome.LinhomeApplication
import org.linhome.entities.Device
import org.linhome.sites.SiteRegistry

/**
 * The microphone and loudspeaker as the person last left them in a call with each door, so the next call with that
 * door starts the same way. Kept by door address ([SiteRegistry.doorKey]), apart from the doors, so a site's config
 * import (which removes and adds its doors again) keeps it. Nothing saved for a door: the call screen's defaults.
 */
object DoorAudio {
    private const val PREFS = "adonis_door_audio"

    /** What is remembered for one door; null: never changed, the default applies. */
    data class Choice(val micOff: Boolean? = null, val speakerOn: Boolean? = null) {
        fun encode(): String = flag("m", micOff) + flag("s", speakerOn)

        companion object {
            private fun flag(name: String, value: Boolean?) = if (value == null) "" else name + (if (value) "1" else "0")

            fun decode(text: String?): Choice? {
                if (text.isNullOrEmpty()) return null
                fun read(name: String): Boolean? =
                    Regex("$name([01])").find(text)?.groupValues?.get(1)?.let { it == "1" }
                return Choice(read("m"), read("s")).takeIf { it.micOff != null || it.speakerOn != null }
            }
        }
    }

    private val prefs by lazy {
        LinhomeApplication.instance.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun get(device: Device?): Choice? =
        device?.let { SiteRegistry.doorKey(it.address) }?.let { Choice.decode(prefs.getString(it, null)) }

    fun rememberMic(device: Device?, off: Boolean) = update(device) { it.copy(micOff = off) }

    fun rememberSpeaker(device: Device?, on: Boolean) = update(device) { it.copy(speakerOn = on) }

    /** The door at [from] is at [to] now: the choice goes with it. */
    fun move(from: String?, to: String?) {
        val (old, new) = (SiteRegistry.doorKey(from) ?: return) to (SiteRegistry.doorKey(to) ?: return)
        if (old == new) return
        val choice = prefs.getString(old, null) ?: return
        prefs.edit().remove(old).putString(new, choice).apply()
    }

    private fun update(device: Device?, change: (Choice) -> Choice) {
        val key = device?.let { SiteRegistry.doorKey(it.address) } ?: return
        prefs.edit().putString(key, change(get(device) ?: Choice()).encode()).apply()
    }
}
