package org.linhome.ui.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linhome.entities.HistoryEvent
import org.linhome.ui.history.CallResultBadges.Badge

/** Who the gallery caption and History's line name, and the badges beside them. */
class CallWhoTest {

    private fun event(
        result: String? = null,
        answeredBy: String? = null,
        doorOpenedBy: String? = null,
        actionIcons: List<String> = emptyList(),
        openedHere: Boolean = false
    ) = HistoryEvent(
        id = "e1", callId = "c1", mediaFileName = "m.mkv", mediaThumbnailFileName = "m.jpg",
        result = result, answeredBy = answeredBy, doorOpenedBy = doorOpenedBy, actionIcons = actionIcons,
        openedHere = openedHere
    )

    @Test
    fun nobodyKnown() {
        assertEquals(emptyList<CallWho>(), CallWho.of(null))
        assertEquals(emptyList<CallWho>(), CallWho.of(event(result = "missed")))
        assertEquals(emptyList<CallWho>(), CallWho.of(event(result = "answered_elsewhere", answeredBy = "  ")))
    }

    @Test
    fun openedOnThisPhoneReadsOpenedByYou() {
        val who = CallWho.of(event(result = "previewed", actionIcons = listOf("icons/door"), openedHere = true))
        assertEquals(listOf(CallWho.OpenedHere), who)
        assertNull(who[0].labelKey)
        assertEquals("door_opened_by_self", who[0].nameKey)
        assertEquals("door_opened_by_self", who[0].lineKey)
    }

    @Test
    fun ownOpeningWinsOverTheSitesName() {
        assertEquals(listOf(CallWho.OpenedHere), CallWho.of(event(result = "previewed", doorOpenedBy = "Pedro", openedHere = true)))
    }

    @Test
    fun openedByNameHasALabelAndTheName() {
        val who = CallWho.of(event(result = "missed", doorOpenedBy = " Maria "))
        assertEquals(listOf(CallWho.OpenedBy("Maria")), who)
        assertEquals("door_opened_by_label", who[0].labelKey)
        assertEquals("door_opened_by_banner", who[0].lineKey)
    }

    @Test
    fun answeredAndOpenedByDifferentPeopleAreTwoBlocks() {
        val who = CallWho.of(event(result = "declined", answeredBy = "João", doorOpenedBy = "Maria"))
        assertEquals(listOf(CallWho.AnsweredBy("João"), CallWho.OpenedBy("Maria")), who)
        assertEquals("call_answered_by_label", who[0].labelKey)
        assertEquals("history_answered_by", who[0].lineKey)
    }

    @Test
    fun answeredAndOpenedBySamePersonIsOneBlock() {
        assertEquals(listOf(CallWho.OpenedBy("Maria")), CallWho.of(event(result = "answered_elsewhere", answeredBy = "maria", doorOpenedBy = "Maria")))
    }

    @Test
    fun answeredElsewhereAndOpenedHere() {
        assertEquals(
            listOf(CallWho.AnsweredBy("João"), CallWho.OpenedHere),
            CallWho.of(event(result = "answered_elsewhere", answeredBy = "João", openedHere = true))
        )
    }

    @Test
    fun badgesForAnOpenHere() {
        assertEquals(listOf(Badge.Pressed("icons/door")), CallResultBadges.badgesFor(event(result = "previewed", actionIcons = listOf("icons/door"), openedHere = true)))
        // From the ring check: no button pressed during the call, the door mark still shows.
        assertEquals(listOf(Badge.Pressed("icons/door")), CallResultBadges.badgesFor(event(result = "declined", openedHere = true)))
    }

    @Test
    fun badgesForNamesAndResults() {
        assertEquals(listOf(Badge.Elsewhere("Maria", openedDoor = true)), CallResultBadges.badgesFor(event(result = "missed", doorOpenedBy = "Maria")))
        assertEquals(listOf(Badge.Elsewhere(null)), CallResultBadges.badgesFor(event(result = "answered_elsewhere")))
        assertEquals(listOf(Badge.Elsewhere("João")), CallResultBadges.badgesFor(event(result = "declined_elsewhere", answeredBy = "João")))
        assertEquals(
            listOf(Badge.Elsewhere("João"), Badge.Elsewhere("Maria", openedDoor = true)),
            CallResultBadges.badgesFor(event(result = "declined", answeredBy = "João", doorOpenedBy = "Maria"))
        )
        val missed = CallResultBadges.badgesFor(event(result = "missed"))
        assertTrue(missed.single() is Badge.Plain)
        assertEquals("call_result_missed", (missed.single() as Badge.Plain).descriptionKey)
        assertEquals("call_result_declined", (CallResultBadges.badgesFor(event(result = "declined")).single() as Badge.Plain).descriptionKey)
        assertEquals(listOf(Badge.Pressed("icons/light")), CallResultBadges.badgesFor(event(result = "missed", actionIcons = listOf("icons/light"))))
        assertEquals(emptyList<Badge>(), CallResultBadges.badgesFor(event()))
    }
}
