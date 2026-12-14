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

/**
 * A camera door: a live view (WebRTC through the site), never a SIP call. Its address is `camera:<adonis device id>`,
 * exactly as the site's link sends it; it is what pairs, the `door_action` webhook and the site mapping use.
 *
 * Linphone's contact card needs a SIP address, so a camera's card carries [placeholderSip] (an address in the
 * reserved `.invalid` domain, which nothing can call from or to) and keeps the real one in its own property.
 */
object CameraAddress {

    const val PREFIX = "camera:"

    /** The app's device type of a camera door (a section of the theme's device_types.xml). */
    const val DEVICE_TYPE = "device_camera_stream"

    /** The type the site's link sends for a camera door. */
    const val LINK_TYPE = "device_type_camera_stream"

    private const val PLACEHOLDER_DOMAIN = "camera.invalid"

    /** True for `camera:<id>` (any case, surrounding spaces ignored). */
    fun isCamera(address: String?): Boolean {
        val value = address?.trim() ?: return false
        return value.length > PREFIX.length && value.startsWith(PREFIX, ignoreCase = true)
    }

    /** True for the app's camera device type (and the link's spelling of it). */
    fun isCameraType(type: String?): Boolean = type == DEVICE_TYPE || type == LINK_TYPE

    /** The stored form: `camera:` in lower case, the id as sent. Null when [address] is no camera address. */
    fun normalize(address: String?): String? =
        if (isCamera(address)) PREFIX + address!!.trim().substring(PREFIX.length).trim() else null

    /**
     * The SIP address a camera's contact card carries in place of a real one: `sip:camera-<id>@camera.invalid`, the
     * id reduced to characters a SIP user part takes as they are.
     */
    fun placeholderSip(address: String): String {
        val id = address.trim().substring(PREFIX.length.coerceAtMost(address.trim().length))
            .replace(Regex("[^A-Za-z0-9_.!~*'()-]"), "_")
        return "sip:camera-$id@$PLACEHOLDER_DOMAIN"
    }

    /**
     * The SIP doors of [doors] (camera doors left out): the only ones a call can come from, and the only ones the
     * SIP logic (incoming matching, ring check, routing, calls off) deals with.
     */
    fun <T> sipDoors(doors: List<T>, address: (T) -> String?, type: (T) -> String?): List<T> =
        doors.filterNot { isCamera(address(it)) || isCameraType(type(it)) }

    /** True for an address made by [placeholderSip]. */
    fun isPlaceholder(sipAddress: String?): Boolean =
        sipAddress?.trim()?.lowercase()?.let { it.endsWith("@$PLACEHOLDER_DOMAIN") || it.contains("@$PLACEHOLDER_DOMAIN;") } == true
}
