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

/** The configure payload's `pair` and `cameras`, and how an import compares them. */
class PairCameraImportTest {

    private val webrtc = "https://site.example:8443/api/public/adonis-open/camera/7/webrtc"

    private val payload = """
        {"devices": [
            {"name": "Street", "address": "sip:street@sip.example", "pair": "camera:7",
             "actions": [{"type": "action_type_open_door", "code": "#"}, {"type": "action_type_switch_door", "code": "pair"}]},
            {"name": "Garden", "address": "sip:garden@sip.example", "pair": null}
         ],
         "cameras": [
            {"name": "Patio", "address": "camera:7", "type": "device_type_camera_stream", "pair": "sip:street@sip.example",
             "webrtc": "$webrtc",
             "actions": [{"type": "action_type_unlock", "code": "lock_patio", "method": "site"},
                         {"type": "action_type_switch_door", "code": "pair"}]}
         ]}
    """.trimIndent()

    @Test
    fun aDoorsPairIsRead() {
        val config = AdonisProvisioner.parseJson(payload)!!
        assertEquals("camera:7", config.devices[0].pair)
        assertNull("JSON null is no pair", config.devices[1].pair)
    }

    @Test
    fun camerasComeAfterTheDoorsAsCameraDoors() {
        val config = AdonisProvisioner.parseJson(payload)!!
        assertTrue(config.camerasListed)
        assertEquals(listOf("Street", "Garden", "Patio"), config.devices.map { it.name })
        val camera = config.devices[2]
        assertTrue(camera.isCamera)
        assertFalse(config.devices[0].isCamera)
        assertEquals("camera:7", camera.address)
        assertEquals(CameraAddress.LINK_TYPE, camera.type)
        assertEquals("sip:street@sip.example", camera.pair)
        assertEquals(webrtc, camera.webrtc)
        assertEquals(listOf("site", null), camera.actions.map { it.method })
    }

    @Test
    fun aCameraGetsOnlyTheButtonsItLists() {
        val config = AdonisProvisioner.parseJson(
            """{"cameras": [{"name": "Patio", "address": "camera:7", "webrtc": "$webrtc"}]}"""
        )!!
        val camera = config.devices.single()
        assertEquals(emptyList<AdonisActionConfig>(), camera.actions)
        assertEquals(emptyList<org.linhome.entities.Action>(), AdonisProvisioner.mapActions(camera.actions, camera = true))
        // A SIP door without buttons still gets the open-door one.
        assertEquals(listOf("action_open_door"), AdonisProvisioner.mapActions(emptyList()).map { it.type })
    }

    @Test
    fun aDoorsPreviewCameraIsReadAsItsSignallingUrl() {
        val config = AdonisProvisioner.parseJson(
            """{"devices": [{"name": "Portao", "address": "sip:lj.entrada@sip.example", "preview_webrtc": "$webrtc"},
                            {"name": "Garden", "address": "sip:garden@sip.example"}]}"""
        )!!
        assertEquals(webrtc, config.devices[0].webrtc)
        assertFalse(config.devices[0].isCamera)
        assertNull("none: no preview", config.devices[1].webrtc)
    }

    @Test
    fun anOldPayloadHasNoCameras() {
        val config = AdonisProvisioner.parseJson("""{"devices": [{"name": "Street", "address": "sip:street@sip.example"}]}""")!!
        assertFalse(config.camerasListed)
        assertEquals(1, config.devices.size)
        assertNull(config.devices[0].pair)
        assertNull(config.devices[0].webrtc)
    }

    @Test
    fun anEmptyCameraListIsStillAList() {
        val config = AdonisProvisioner.parseJson("""{"devices": [], "cameras": []}""")!!
        assertTrue(config.camerasListed)
        assertTrue(config.devices.isEmpty())
    }

    @Test
    fun theSwitchButtonIsTheAppsOwn() {
        val actions = AdonisProvisioner.mapActions(AdonisProvisioner.parseJson(payload)!!.devices[0].actions)
        assertEquals(listOf("action_open_door", PairDoors.SWITCH_TYPE), actions.map { it.type })
        assertNull(actions[1].method)
        assertEquals(PairDoors.SWITCH_CODE, actions[1].code)
        assertEquals(PairDoors.SWITCH_TYPE, AdonisProvisioner.mapActionType("switch_door"))
        assertEquals(CameraAddress.DEVICE_TYPE, AdonisProvisioner.mapDeviceType(CameraAddress.LINK_TYPE))
    }

    @Test
    fun aPairIsStoredLikeTheAddressItNames() {
        assertEquals("sip:street@sip.example", AdonisProvisioner.formatPairAddress("street", "sip.example"))
        assertEquals("camera:7", AdonisProvisioner.formatPairAddress("Camera:7", "sip.example"))
        assertNull(AdonisProvisioner.formatPairAddress("  ", "sip.example"))
        assertEquals("camera:7", AdonisProvisioner.formatDoorAddress("camera:7", "sip.example"))
    }

    // ---------- comparison ----------

    private val format: (String) -> String = { AdonisProvisioner.formatDoorAddress(it, "sip.example") }
    private val actions = listOf("action_open_door" to "action_open_door~#")

    private fun current(pair: String?, webrtc: String? = null, address: String = "sip:street@sip.example", name: String = "Street") =
        CurrentDevice(name, address, null, "method_dtmf_sip_info", actions, "device_video_intercom", pair, webrtc)

    private fun compare(incoming: AdonisDeviceConfig, match: CurrentDevice?, mappedActions: List<Pair<String, String?>> = actions) =
        ImportPlan.compareDevice(
            0, incoming, match, format, "method_dtmf_sip_info", mappedActions,
            AdonisProvisioner.mapDeviceType(incoming.type),
            AdonisProvisioner.formatPairAddress(incoming.pair, "sip.example")
        )

    private val door = AdonisDeviceConfig("Street", "sip:street@sip.example", pair = "camera:7")

    @Test
    fun aNewPairIsAChange() {
        val d = compare(door, current(pair = null))
        assertEquals(ImportChange.CHANGED, d.change)
        assertEquals(listOf("pair"), d.differences)
    }

    @Test
    fun aPairGoneIsAChange() {
        val d = compare(door.copy(pair = null), current(pair = "camera:7"))
        assertEquals(listOf("pair"), d.differences)
    }

    @Test
    fun theSamePairSpelledOtherwiseIsNoChange() {
        assertEquals(ImportChange.UNCHANGED, compare(door, current(pair = "Camera:7")).change)
        val sipPair = door.copy(pair = "garden")
        assertEquals(ImportChange.UNCHANGED, compare(sipPair, current(pair = "sip:GARDEN@sip.example")).change)
        assertEquals(ImportChange.UNCHANGED, compare(door.copy(pair = null), current(pair = null)).change)
    }

    private val camera = AdonisDeviceConfig(
        "Patio", "camera:7", type = CameraAddress.LINK_TYPE, actions = emptyList(), pair = "sip:street@sip.example", webrtc = webrtc
    )

    private fun currentCamera(webrtc: String? = this.webrtc, name: String = "Patio") =
        CurrentDevice(name, "camera:7", null, "method_dtmf_sip_info", emptyList(), CameraAddress.DEVICE_TYPE, "sip:street@sip.example", webrtc)

    @Test
    fun aNewCameraIsNew() {
        assertEquals(ImportChange.NEW, compare(camera, null, emptyList()).change)
    }

    @Test
    fun anUnchangedCameraIsUnchanged() {
        val d = compare(camera, currentCamera(), emptyList())
        assertEquals(ImportChange.UNCHANGED, d.change)
        assertEquals(emptyList<String>(), d.differences)
    }

    @Test
    fun aCamerasNewVideoLinkAndNameAreChanges() {
        val d = compare(camera, currentCamera(webrtc = "https://old.example/x", name = "Old"), emptyList())
        assertEquals(ImportChange.CHANGED, d.change)
        assertEquals(listOf("name", "webrtc"), d.differences)
    }

    @Test
    fun aCameraTheSiteNoLongerListsIsRemoved() {
        val removed = ImportPlan.removedCamera(3, currentCamera())
        assertEquals(ImportChange.REMOVED, removed.change)
        assertEquals(3, removed.index)
        assertTrue(removed.incoming.isCamera)
        assertEquals("Patio", removed.matchesName)
        // Selected by default, like every change.
        val plan = ImportPlan(null, listOf(removed), null)
        assertEquals(setOf(3), plan.defaultSelection().devices)
        assertFalse(plan.nothingChanges)
    }
}
