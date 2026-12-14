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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linhome.entities.Action
import org.linhome.sites.SiteRegistry

/** Pair doors: resolution both ways, address matching, the switch button. */
class PairDoorsTest {

    private data class Door(val name: String, val address: String, val pair: String? = null, val type: String? = null)

    private fun pairOf(door: Door, doors: List<Door>) = PairDoors.pairOf(door, doors, { it.address }, { it.pair })

    private val street = Door("Street", "sip:street@sip.example", pair = "sip:Garden@sip.example")
    private val garden = Door("Garden", "sip:garden@sip.example")
    private val other = Door("Other", "sip:other@sip.example")

    @Test
    fun aDoorFindsThePairItNames() {
        assertSame(garden, pairOf(street, listOf(street, garden, other)))
    }

    @Test
    fun theLinkWorksBothWays() {
        // Garden names no pair: it is paired with the door that names it.
        assertSame(street, pairOf(garden, listOf(street, garden, other)))
        assertNull(pairOf(other, listOf(street, garden, other)))
    }

    @Test
    fun itsOwnPairWinsOverADoorNamingIt() {
        val gardenOwn = garden.copy(pair = "other@sip.example")
        assertSame(other, pairOf(gardenOwn, listOf(street, gardenOwn, other)))
    }

    @Test
    fun aPairThatIsNotOnThePhoneIsNone() {
        val alone = Door("Alone", "sip:alone@sip.example", pair = "sip:gone@sip.example")
        assertNull(pairOf(alone, listOf(alone, other)))
    }

    @Test
    fun aDoorIsNeverItsOwnPair() {
        val self = Door("Self", "sip:self@sip.example", pair = "sip:SELF@sip.example")
        assertNull(pairOf(self, listOf(self)))
    }

    @Test
    fun aCameraPairsWithASipDoorBothWays() {
        val camera = Door("Camera", "camera:42", pair = "sip:street@sip.example")
        val door = Door("Street", "sip:street@sip.example")
        assertSame(door, pairOf(camera, listOf(door, camera)))
        assertSame(camera, pairOf(door, listOf(door, camera)))
    }

    @Test
    fun addressesCompareWithoutSchemeCasePortOrParameters() {
        assertTrue(PairDoors.sameAddress("sip:Street@SIP.example", "street@sip.example"))
        assertTrue(PairDoors.sameAddress("sips:street@sip.example:5061;transport=tls", "sip:street@sip.example"))
        assertTrue(PairDoors.sameAddress("camera:42", "Camera:42"))
        assertFalse(PairDoors.sameAddress("camera:42", "camera:43"))
        assertFalse(PairDoors.sameAddress(null, null))
        assertFalse(PairDoors.sameAddress("sip:a@x", null))
    }

    @Test
    fun everyCameraHasItsOwnSiteKey() {
        assertEquals("camera:42", SiteRegistry.doorKey("camera:42"))
        assertEquals("camera:43", SiteRegistry.doorKey(" Camera:43 "))
    }

    private val open = Action("action_open_door", "#")
    private val light = Action("action_lightup", "5")
    private val switch = Action(PairDoors.SWITCH_TYPE, PairDoors.SWITCH_CODE)

    @Test
    fun withoutAPairTheSwitchButtonIsHidden() {
        assertEquals(listOf(open), PairDoors.buttons(listOf(open, switch), hasPair = false, pairHasSwitch = true))
    }

    @Test
    fun theDoorsOwnSwitchStaysWhereItIs() {
        assertEquals(listOf(switch, open), PairDoors.buttons(listOf(switch, open), hasPair = true, pairHasSwitch = false))
    }

    @Test
    fun thePairsSwitchButtonAddsASwitchBack() {
        val buttons = PairDoors.buttons(listOf(open), hasPair = true, pairHasSwitch = true)
        assertEquals(listOf(open, switch), buttons)
        assertTrue(PairDoors.isSwitch(buttons.last()))
        assertNull(buttons.last().method)
    }

    @Test
    fun noSwitchBackWhenThePairHasNoSwitchButton() {
        assertEquals(listOf(open), PairDoors.buttons(listOf(open), hasPair = true, pairHasSwitch = false))
    }

    @Test
    fun theSwitchBackTakesTheLastPlaceWhenTheScreenIsFull() {
        val own = listOf(open, light, light.copy(code = "6"), light.copy(code = "7"), light.copy(code = "8"))
        val buttons = PairDoors.buttons(own, hasPair = true, pairHasSwitch = true, limit = 5)
        assertEquals(5, buttons.size)
        assertEquals(own.take(4) + switch, buttons)
    }
}
