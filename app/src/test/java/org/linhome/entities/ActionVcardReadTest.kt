package org.linhome.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A door's buttons as its contact card stores them, read back the way the card check (VcardExtensions) and the door
 * (Device) read them. Before 2.5.2 the check took only 2 or 3 parts, so a door whose button had an icon or label
 * (5 parts) was dropped from the phone.
 */
class ActionVcardReadTest {

    @Test
    fun aButtonWithIconAndLabelReadsBack() {
        val garage = Action("action_open_garage", "garage", Action.METHOD_SITE, "garage", "Garagem")
        assertEquals("action_open_garage~garage~site~garage~Garagem", garage.vcardValue())
        assertEquals(garage, Action.readVcardValue(garage.vcardValue()))
    }

    @Test
    fun aLabelWithSpacesAndAccentsReadsBack() {
        val light = Action("action_lightup", "#5", null, "light", "Luz da entrada")
        assertEquals(light, Action.readVcardValue(light.vcardValue()))
    }

    @Test
    fun anEscapedSeparatorReadsAsOne() {
        assertEquals(Action("action_open_door", "7*"), Action.readVcardValue("action_open_door\\;7*"))
        assertEquals(Action("action_open_garage", "garage", "site"), Action.readVcardValue("action_open_garage;garage;site"))
    }

    @Test
    fun somethingElseIsNoButton() {
        assertNull(Action.readVcardValue("action_open_door"))
        assertNull(Action.readVcardValue("a~b~c~d~e~f"))
    }
}
