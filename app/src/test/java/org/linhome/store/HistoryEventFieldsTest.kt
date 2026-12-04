package org.linhome.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linhome.entities.HistoryEvent

/** A history event written to its history_events.xml section and read back. */
class HistoryEventFieldsTest {

    /** A section as Linphone's Config keeps it: strings, booleans as 1/0. */
    private class MapSection(val values: MutableMap<String, String> = mutableMapOf()) : HistoryEventSection {
        override fun getString(key: String): String? = values[key]
        override fun getBool(key: String, default: Boolean): Boolean = values[key]?.let { it == "1" } ?: default
        override fun setString(key: String, value: String) { values[key] = value }
        override fun setBool(key: String, value: Boolean) { values[key] = if (value) "1" else "0" }
    }

    private fun event(openedHere: Boolean) = HistoryEvent(
        id = "e1", callId = "c1", viewedByUser = true, mediaFileName = "/x/e1.mkv", mediaThumbnailFileName = "/x/e1.jpg",
        hasVideo = true, result = "previewed", answeredBy = "João", doorOpenedBy = "Maria",
        actionIcons = listOf("icons/door", "icons/light"), openedHere = openedHere
    )

    @Test
    fun openedHereRoundTrip() {
        val section = MapSection()
        HistoryEventFields.write(event(openedHere = true), section)
        assertEquals("1", section.values["opened_here"])
        val back = HistoryEventFields.read("e1", section)!!
        assertEquals(event(openedHere = true), back)
        assertTrue(back.openedHere)
    }

    @Test
    fun openedHereIsOnlyWrittenWhenSet() {
        val section = MapSection()
        HistoryEventFields.write(event(openedHere = false), section)
        assertFalse(section.values.containsKey("opened_here"))
        assertEquals(event(openedHere = false), HistoryEventFields.read("e1", section))
    }

    @Test
    fun anOlderEntryReadsNotOpenedHere() {
        val section = MapSection(mutableMapOf("call_id" to "c9", "media_file_name" to "a", "media_thumbnail_file_name" to "b"))
        val back = HistoryEventFields.read("e9", section)!!
        assertFalse(back.openedHere)
        assertNull(back.result)
        assertEquals(emptyList<String>(), back.actionIcons)
    }

    @Test
    fun aSectionWithoutCallIdIsSkipped() {
        assertNull(HistoryEventFields.read("e9", MapSection(mutableMapOf("media_file_name" to "a", "media_thumbnail_file_name" to "b"))))
    }
}
