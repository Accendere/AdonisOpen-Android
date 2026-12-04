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

package org.linhome.ui.history

import org.linhome.entities.HistoryEvent

/**
 * Who answered a call or opened its door, as far as this phone knows (best effort: often nobody): the gallery's
 * caption and History's "who" line. Text keys only, so it is decided without the theme.
 */
sealed class CallWho {
    /** The gallery's small line above the name; null: the [nameKey] line alone. */
    abstract val labelKey: String?

    /** The name, as the site said it; null when the line is a text of its own ([nameKey]). */
    abstract val name: String?

    /** The gallery's large line when there is no [name]. */
    open val nameKey: String? = null

    /** History's line: a text with `{0}` for the [name], or the whole text. */
    abstract val lineKey: String

    /** This phone opened the door: "Opened by you". */
    object OpenedHere : CallWho() {
        override val labelKey: String? = null
        override val name: String? = null
        override val nameKey = "door_opened_by_self"
        override val lineKey = "door_opened_by_self"
    }

    /** [name] opened the door from Adonis (HA's button, another phone), as the site said. */
    data class OpenedBy(override val name: String) : CallWho() {
        override val labelKey = "door_opened_by_label"
        override val lineKey = "door_opened_by_banner"
    }

    /** [name] answered it on another phone, as the site said. */
    data class AnsweredBy(override val name: String) : CallWho() {
        override val labelKey = "call_answered_by_label"
        override val lineKey = "history_answered_by"
    }

    companion object {
        /**
         * What [event] says, in the order it happened: who answered, then who opened. One opening at most: this
         * phone's own wins over a name. Someone who both answered and opened is said once, as the opening.
         */
        fun of(event: HistoryEvent?): List<CallWho> {
            if (event == null) return emptyList()
            val answered = event.answeredBy?.trim()?.ifEmpty { null }
            val opener = event.doorOpenedBy?.trim()?.ifEmpty { null }
            val opening: CallWho? = when {
                event.openedHere -> OpenedHere
                opener != null -> OpenedBy(opener)
                else -> null
            }
            val result = mutableListOf<CallWho>()
            if (answered != null && !(opening is OpenedBy && opening.name.equals(answered, ignoreCase = true))) {
                result += AnsweredBy(answered)
            }
            opening?.let { result += it }
            return result
        }
    }
}
