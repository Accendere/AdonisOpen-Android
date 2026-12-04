package org.linhome.entities

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which buttons make a call read "opened by you". */
class ActionOpensDoorTest {

    @Test
    fun doorGateAndLockOpen() {
        assertTrue(Action("action_open_door", "#").opensDoor())
        assertTrue(Action("action_open_gate", "*1").opensDoor())
        assertTrue(Action("action_unlock", "1").opensDoor())
        assertTrue(Action("action_open_door", "#", icon = "door").opensDoor())
    }

    @Test
    fun lightsGaragesAndSiteButtonsDoNot() {
        assertFalse(Action("action_lightup", "2").opensDoor())
        assertFalse(Action("action_open_garage", "3").opensDoor())
        assertFalse(Action("action_open_door", "garage", method = Action.METHOD_SITE).opensDoor())
        // A site's button with an unknown type falls back to the door type, but its icon says what it is.
        assertFalse(Action("action_open_door", "9", icon = "light").opensDoor())
        // Nothing sent.
        assertFalse(Action("action_open_door", null).opensDoor())
    }
}
