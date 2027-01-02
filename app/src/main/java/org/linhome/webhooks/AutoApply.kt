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
package org.linhome.webhooks

import android.app.Activity
import org.linhome.LinhomeApplication
import org.linhome.LinhomeApplication.Companion.coreContext
import org.linhome.MainActivity
import org.linhome.claim.Claims
import org.linhome.ui.camera.CameraActivity
import org.linhome.ui.ringcheck.RingCheckActivity

/**
 * "Accept new settings from my sites automatically" (on by default): when a pushed `config_update` is applied without
 * asking, when it waits, and when the person is asked ([step]). What it then changes is
 * [org.linhome.utils.SettingsMerge]'s decision; [PollMessages] runs it.
 */
object AutoApply {
    enum class Step {
        /** Tell the person, as before this setting existed. */
        ASK,
        /** A call, or a screen that is editing what the update would change: apply it when that ends. */
        WAIT,
        APPLY,
        /** Already told; it is the person's turn. */
        NOTHING
    }

    /** What the person was already told about a pushed setup. */
    enum class Told {
        NO,
        /** Only because the setting was off: turning it on applies the setup after all. */
        SETTING_OFF,
        /** The setup itself needs them (another account, another webhook host) or could not be applied. */
        NEEDS_THEM
    }

    /** [fresh]: the message just came, else it is a pending one looked at again. */
    fun step(enabled: Boolean, busy: Boolean, told: Told, fresh: Boolean): Step = when {
        !enabled -> if (fresh || told == Told.NO) Step.ASK else Step.NOTHING
        !fresh && told == Told.NEEDS_THEM -> Step.NOTHING
        busy -> Step.WAIT
        else -> Step.APPLY
    }

    val enabled: Boolean get() = LinhomeApplication.corePreferences.autoApplySettings

    /** The app's open screens (between created and destroyed). Main thread. */
    private val screens = mutableSetOf<Activity>()

    fun onScreenCreated(activity: Activity) {
        screens += activity
    }

    fun onScreenDestroyed(activity: Activity) {
        screens -= activity
        if (isCallLike(activity)) PollMessages.resumeSoon(activity.applicationContext)
    }

    /** No change now: a call rings or is active, a door is being watched, or the settings are being edited. Main thread. */
    fun busy(): Boolean =
        coreContext.core.callsNb > 0 || Claims.inProgress ||
            screens.any { isCallLike(it) || (it is MainActivity && it.isEditingSettings) }

    private fun isCallLike(activity: Activity) = activity is CameraActivity || activity is RingCheckActivity
}
