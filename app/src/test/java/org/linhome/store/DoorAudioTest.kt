package org.linhome.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DoorAudioTest {
    @Test
    fun aChoiceReadsBackAsItWasSaved() {
        for (choice in listOf(DoorAudio.Choice(true, false), DoorAudio.Choice(false, true), DoorAudio.Choice(true, null), DoorAudio.Choice(null, false))) {
            assertEquals(choice, DoorAudio.Choice.decode(choice.encode()))
        }
    }

    @Test
    fun nothingSavedIsNoChoice() {
        assertNull(DoorAudio.Choice.decode(null))
        assertNull(DoorAudio.Choice.decode(""))
        assertNull(DoorAudio.Choice.decode(DoorAudio.Choice().encode()))
    }
}
