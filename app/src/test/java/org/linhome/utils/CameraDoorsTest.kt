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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Camera doors: their address, the SIP logic leaving them out, their contact-card fields. */
class CameraDoorsTest {

    @Test
    fun cameraAddresses() {
        assertTrue(CameraAddress.isCamera("camera:42"))
        assertTrue(CameraAddress.isCamera(" Camera:42 "))
        assertFalse(CameraAddress.isCamera("camera:"))
        assertFalse(CameraAddress.isCamera("sip:camera@sip.example"))
        assertFalse(CameraAddress.isCamera(null))
        assertEquals("camera:42", CameraAddress.normalize(" CAMERA:42 "))
        assertNull(CameraAddress.normalize("sip:42@x"))
    }

    @Test
    fun aCamerasCardCarriesAPlaceholderNothingCanCall() {
        val placeholder = CameraAddress.placeholderSip("camera:42")
        assertEquals("sip:camera-42@camera.invalid", placeholder)
        assertTrue(CameraAddress.isPlaceholder(placeholder))
        assertEquals("sip:camera-a_b@camera.invalid", CameraAddress.placeholderSip("camera:a b"))
        assertFalse(CameraAddress.isPlaceholder("sip:door@sip.example"))
    }

    private data class Door(val address: String, val type: String?)

    @Test
    fun incomingCallsAndTheSipLogicSkipCameraDoors() {
        val door = Door("sip:door@sip.example", "device_video_intercom")
        val camera = Door("camera:42", CameraAddress.DEVICE_TYPE)
        // A camera door whose type was lost still has its camera address; a camera type alone is enough too.
        val typeless = Door("camera:43", null)
        val oddAddress = Door("sip:camera-44@camera.invalid", CameraAddress.DEVICE_TYPE)
        assertEquals(listOf(door), CameraAddress.sipDoors(listOf(door, camera, typeless, oddAddress), { it.address }, { it.type }))
    }

    @Test
    fun theCardFieldsComeBackAsWritten() {
        val written = DeviceCardFields.properties(
            "camera:42", "sip:street@sip.example", "https://site.example:8443/api/public/adonis-open/camera/42/webrtc"
        )
        assertEquals(
            listOf(DeviceCardFields.CAMERA_ADDRESS, DeviceCardFields.PAIR, DeviceCardFields.CAMERA_WEBRTC),
            written.map { it.first }
        )
        val card = written.groupBy({ it.first }, { it.second })
        val read = DeviceCardFields.read { card[it] }
        assertEquals("camera:42", read.cameraAddress)
        assertEquals("sip:street@sip.example", read.pair)
        assertEquals("https://site.example:8443/api/public/adonis-open/camera/42/webrtc", read.webrtc)
    }

    @Test
    fun aPlainDoorsCardGetsOnlyItsPair() {
        assertEquals(emptyList<Pair<String, String>>(), DeviceCardFields.properties("sip:door@sip.example", null, null))
        val written = DeviceCardFields.properties("sip:door@sip.example", "camera:42", null)
        assertEquals(listOf(DeviceCardFields.PAIR to "camera:42"), written)
        val read = DeviceCardFields.read { name -> written.filter { it.first == name }.map { it.second } }
        assertNull(read.cameraAddress)
        assertEquals("camera:42", read.pair)
        assertNull(read.webrtc)
    }

    @Test
    fun aCardFromBeforeHasNone() {
        val read = DeviceCardFields.read { null }
        assertNull(read.cameraAddress)
        assertNull(read.pair)
        assertNull(read.webrtc)
    }

    @Test
    fun escapedValuesAreReadBack() {
        val read = DeviceCardFields.read { if (it == DeviceCardFields.CAMERA_WEBRTC) listOf("https\\://site.example/x") else null }
        assertEquals("https://site.example/x", read.webrtc)
    }
}
