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

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A door's `zoom_area` and `start_zoomed`: reading them, storing them, and where they put the picture. */
class ZoomAreaTest {

    @Test
    fun theAreaIsReadAsTextOrAsAList() {
        assertEquals(ZoomArea(25f, 10f, 50f, 50f), ZoomArea.parse("25,10,50,50"))
        assertEquals(ZoomArea(25f, 10f, 50f, 50f), ZoomArea.parse(" 25, 10 , 50,50 "))
        assertEquals(ZoomArea(25f, 10f, 50f, 50f), ZoomArea.parse(JSONArray("[25, 10, 50, 50]")))
        assertEquals(ZoomArea(12.5f, 0f, 40f, 33.33f), ZoomArea.parse("12.5,0,40,33.333"))
    }

    @Test
    fun anAreaThatCannotBeReadIsNone() {
        assertNull(ZoomArea.parse(null))
        assertNull(ZoomArea.parse(""))
        assertNull(ZoomArea.parse("25,10,50"))
        assertNull(ZoomArea.parse("a,b,c,d"))
        assertNull(ZoomArea.parse("10,10,0,50"))
    }

    @Test
    fun anAreaIsCutToFitThePicture() {
        // Running past the right and bottom edges: moved back inside.
        assertEquals(ZoomArea(50f, 70f, 50f, 30f), ZoomArea.parse("80,90,50,30"))
        // Too small to be useful: grown to the smallest side.
        assertEquals(16.67f, ZoomArea.parse("10,10,1,1")!!.width, 0.001f)
        // Larger than the picture: the whole picture.
        assertEquals(ZoomArea(0f, 0f, 100f, 100f), ZoomArea.parse("-5,-5,200,200"))
    }

    @Test
    fun itIsStoredAsShortText() {
        assertEquals("25,10,50,50", ZoomArea(25f, 10f, 50f, 50f).toString())
        assertEquals("12.5,0,40,33.33", ZoomArea(12.5f, 0f, 40f, 33.33f).toString())
        assertEquals(ZoomArea.parse("12.5,0,40,33.33"), ZoomArea.parse(ZoomArea.parse("12.5,0,40,33.33").toString()))
    }

    @Test
    fun startZoomedIsTrueOnlyWhenSaidSo() {
        assertTrue(ZoomArea.parseStartZoomed(true))
        assertTrue(ZoomArea.parseStartZoomed(1))
        assertTrue(ZoomArea.parseStartZoomed("true"))
        assertFalse(ZoomArea.parseStartZoomed(false))
        assertFalse(ZoomArea.parseStartZoomed(null))
        assertFalse(ZoomArea.parseStartZoomed("no"))
    }

    @Test
    fun theAreaFillsTheViewCentred() {
        // The middle half of a 400x300 view: twice as large, its top left corner at the view's.
        val t = ZoomArea(25f, 25f, 50f, 50f).transform(400f, 300f)
        assertEquals(2f, t.scale, 0.001f)
        assertEquals(-200f, t.translateX, 0.001f)
        assertEquals(-150f, t.translateY, 0.001f)
    }

    @Test
    fun aNarrowAreaIsShownWholeWithPictureAroundIt() {
        // 25% wide, 50% high: the height decides (x2); centred on the area, kept inside the picture.
        val t = ZoomArea(0f, 0f, 25f, 50f).transform(400f, 300f)
        assertEquals(2f, t.scale, 0.001f)
        assertEquals(0f, t.translateX, 0.001f) // would be +100: no gap at the left edge
        assertEquals(0f, t.translateY, 0.001f)
    }

    @Test
    fun theVisibleAreaRoundTrips() {
        val t = ZoomArea(25f, 25f, 50f, 50f).transform(400f, 300f)
        assertEquals(ZoomArea(25f, 25f, 50f, 50f), ZoomArea.visible(400f, 300f, t.scale, t.translateX, t.translateY))
    }

    @Test
    fun theCardKeepsTheArea() {
        val properties = DeviceCardFields.properties("sip:door@sip.example", null, null, "25,10,50,50", true).toMap()
        assertEquals("25,10,50,50", properties[DeviceCardFields.ZOOM_AREA])
        assertEquals("1", properties[DeviceCardFields.ZOOM_START])
        // A vCard writer may escape the commas.
        val read = DeviceCardFields.read { name -> properties[name]?.let { listOf(it.replace(",", "\\,")) } }
        assertEquals("25,10,50,50", read.zoomArea)
        assertTrue(read.startZoomed)
        // No area: start_zoomed means nothing.
        val none = DeviceCardFields.properties("sip:door@sip.example", null, null, null, true).toMap()
        assertFalse(none.containsKey(DeviceCardFields.ZOOM_START))
    }

    @Test
    fun theLinkCarriesItForDoorsAndCameras() {
        val config = AdonisProvisioner.parseJson(
            """{"devices": [{"name": "Street", "address": "sip:street@sip.example", "zoom_area": "25,10,50,50", "start_zoomed": true},
                            {"name": "Garden", "address": "sip:garden@sip.example"}],
                "cameras": [{"name": "Patio", "address": "camera:7", "webrtc": "https://site.example/w", "zoom_area": [0, 50, 50, 50]}]}"""
        )!!
        assertEquals("25,10,50,50", config.devices[0].zoomArea)
        assertTrue(config.devices[0].startZoomed)
        assertNull(config.devices[1].zoomArea)
        assertFalse(config.devices[1].startZoomed)
        assertEquals("0,50,50,50", config.devices[2].zoomArea)
        assertFalse(config.devices[2].startZoomed)
    }

    @Test
    fun aNewAreaIsAChangeOnImport() {
        val incoming = AdonisDeviceConfig(name = "Street", address = "sip:street@sip.example", zoomArea = "25,10,50,50")
        val current = CurrentDevice("Street", "sip:street@sip.example", null, "m", emptyList())
        val plan = ImportPlan.compareDevice(0, incoming, current, { it }, "m", emptyList())
        assertEquals(listOf("zoom"), plan.differences)
        val same = ImportPlan.compareDevice(0, incoming, current.copy(zoomArea = "25,10,50,50"), { it }, "m", emptyList())
        assertEquals(emptyList<String>(), same.differences)
    }
    @Test
    fun aBoxInTheAreasShapeShowsExactlyTheAreaAcrossTheWholeWidth() {
        // A tall area (25% wide, 50% high) of a 4:3 picture 400 px wide: its box is 400 x 600.
        val area = ZoomArea(50f, 10f, 25f, 50f)
        assertEquals(1f, area.ratio(4f / 3f) * 1.5f, 0.001f)
        val t = area.transform(400f, 300f, 400f, 600f)
        assertEquals(4f, t.scale, 0.001f)
        assertEquals(-800f, t.translateX, 0.01f)
        assertEquals(-120f, t.translateY, 0.01f)
        assertEquals(area, ZoomArea.visible(400f, 300f, 400f, 600f, t.scale, t.translateX, t.translateY))
    }

    @Test
    fun aBoxShorterThanTheAreaNeedsShowsItSmallerAndCentred() {
        // The same area with only 450 px of height: it fits by its height, with picture at its sides.
        val t = ZoomArea(50f, 10f, 25f, 50f).transform(400f, 300f, 400f, 450f)
        assertEquals(3f, t.scale, 0.001f)
        assertEquals(400f / 2f - 0.625f * 400f * 3f, t.translateX, 0.01f)
        assertEquals(-90f + 0f, t.translateY + 0f, 0.01f)
    }

    @Test
    fun aPictureSmallerThanItsBoxIsCentred() {
        assertEquals(50f, ZoomArea.clampTranslation(-300f, 400f, 300f, 1f), 0.001f)
        assertEquals(-200f, ZoomArea.clampTranslation(-300f, 400f, 300f, 2f), 0.001f)
    }
}
