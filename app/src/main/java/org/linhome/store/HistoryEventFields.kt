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

import org.linhome.entities.HistoryEvent

/** One history event's section of history_events.xml (a Linphone Config section, or a map in tests). */
interface HistoryEventSection {
    fun getString(key: String): String?
    fun getBool(key: String, default: Boolean): Boolean
    fun setString(key: String, value: String)
    fun setBool(key: String, value: Boolean)
}

/** How a [HistoryEvent] is kept in its section: the keys, and which are written only when set. */
object HistoryEventFields {

    /** The event kept in [section] under [id]; null when the section lacks the call id or the media file names. */
    fun read(id: String, section: HistoryEventSection): HistoryEvent? {
        val callId = section.getString("call_id") ?: return null
        val mediaFile = section.getString("media_file_name") ?: return null
        val thumbFile = section.getString("media_thumbnail_file_name") ?: return null
        return HistoryEvent(
            id,
            callId,
            section.getBool("viewed_by_user", false),
            mediaFile,
            thumbFile,
            section.getBool("has_video", false),
            section.getString("result"),
            section.getString("answered_by"),
            section.getString("door_opened_by"),
            section.getString("action_icons")?.split(",")?.filter { icon -> icon.isNotBlank() } ?: emptyList(),
            section.getBool("opened_here", false)
        )
    }

    fun write(event: HistoryEvent, section: HistoryEventSection) {
        section.setBool("viewed_by_user", event.viewedByUser)
        section.setString("media_file_name", event.mediaFileName)
        section.setString("media_thumbnail_file_name", event.mediaThumbnailFileName)
        event.callId?.let { section.setString("call_id", it) }
        section.setBool("has_video", event.hasVideo)
        event.result?.let { section.setString("result", it) }
        event.answeredBy?.let { section.setString("answered_by", it) }
        event.doorOpenedBy?.let { section.setString("door_opened_by", it) }
        if (event.actionIcons.isNotEmpty()) section.setString("action_icons", event.actionIcons.joinToString(","))
        if (event.openedHere) section.setBool("opened_here", true)
    }
}
