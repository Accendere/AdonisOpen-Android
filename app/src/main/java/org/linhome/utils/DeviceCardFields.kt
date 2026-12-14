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
 * The Adonis fields of a door's contact card (Linphone stores doors as vCards), beside Linhome's own:
 * - [PAIR]: the pair door's address (see [PairDoors]);
 * - [CAMERA_ADDRESS]: a camera door's `camera:<id>` (its card's SIP address is only a placeholder, see [CameraAddress]);
 * - [CAMERA_WEBRTC]: a camera door's signalling URL (the site's `webrtc`).
 * Each is written only when set, so the cards of doors without them stay as they were.
 */
object DeviceCardFields {

    const val PAIR = "X-ADONIS-PAIR"
    const val CAMERA_ADDRESS = "X-ADONIS-ADDRESS"
    const val CAMERA_WEBRTC = "X-ADONIS-CAMERA-WEBRTC"

    /** What a card carries besides Linhome's fields. */
    data class Values(val cameraAddress: String?, val pair: String?, val webrtc: String?)

    /** The extended properties to add to a door's card, in order. */
    fun properties(address: String, pair: String?, webrtc: String?): List<Pair<String, String>> = listOfNotNull(
        CameraAddress.normalize(address)?.let { CAMERA_ADDRESS to it },
        pair?.trim()?.takeIf { it.isNotEmpty() }?.let { PAIR to it },
        webrtc?.trim()?.takeIf { it.isNotEmpty() }?.let { CAMERA_WEBRTC to it }
    )

    /** Reads them back; [values] gives a property's values by name (null or empty when the card has none). */
    fun read(values: (String) -> List<String>?): Values {
        fun first(name: String) = values(name)?.firstOrNull()?.let(::unescape)?.trim()?.takeIf { it.isNotEmpty() }
        return Values(CameraAddress.normalize(first(CAMERA_ADDRESS)), first(PAIR), first(CAMERA_WEBRTC))
    }

    /** A vCard writer may escape `,`, `;` and `:` in a value. */
    private fun unescape(value: String): String =
        value.replace("\\,", ",").replace("\\;", ";").replace("\\:", ":")
}
