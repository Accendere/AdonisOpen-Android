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
package org.linhome.webhooks

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DoorRoutingTest {

    private val answer = """
        { "success": true,
          "doors": [ { "door": "Portão", "source": "400", "resolver": "freepbx_forward", "title": "Toca em",
                       "current": "250", "current_label": "Casa Toda", "current_icon": "home",
                       "default": "250", "destination": "250",
                       "allow_none": true, "none_label": "Só os telemóveis", "none_icon": "cellphone",
                       "options": [ { "target": "250", "label": "Casa Toda", "icon": "home" },
                                    { "target": "211", "label": "Portátil Piso 1", "icon": null } ],
                       "ha_path": "/dashboard-casa/porta" } ] }
    """.trimIndent()

    @Test
    fun parsesTheRoutingAnswer() {
        val door = DoorRouting.parseDoors(JSONObject(answer))!!.single()
        assertEquals("Portão", door.door)
        assertEquals("400", door.source)
        assertEquals("freepbx_forward", door.resolver)
        assertEquals("Toca em", door.title)
        assertEquals("250", door.current)
        assertEquals("Casa Toda", door.label("none"))
        assertEquals("home", door.icon)
        assertEquals("250", door.default)
        assertTrue(door.allowNone)
        assertEquals(listOf(RoutingOption("250", "Casa Toda", "home"), RoutingOption("211", "Portátil Piso 1", null)), door.options)
        assertEquals("/dashboard-casa/porta", door.haPath)
    }

    @Test
    fun emptyDoorsAndNonRoutingAnswers() {
        assertEquals(emptyList<DoorRouting>(), DoorRouting.parseDoors(JSONObject("""{"success":true,"doors":[]}""")))
        assertNull(DoorRouting.parseDoors(JSONObject("""{"success":true}""")))
        assertNull(DoorRouting.parseDoors(null))
        // An entry without a door name is dropped, the others kept.
        assertEquals(1, DoorRouting.parseDoors(JSONObject("""{"doors":[{"current":"1"},{"door":"A","current":"1"}]}"""))!!.size)
    }

    @Test
    fun nullsAndBlanks() {
        val door = DoorRouting.parse(JSONObject("""{"door":"Porta","title":"","current":null,"current_label":null,
            "current_icon":null,"default":null,"allow_none":true,"none_label":null,"none_icon":null,
            "options":[{"target":250,"label":"Casa","icon":null}],"ha_path":null}"""))!!
        assertEquals("", door.title)
        assertEquals("Rings at", door.titleOr("Rings at"))
        assertNull(door.current)
        assertNull(door.default)
        assertNull(door.haPath)
        // Nowhere without a none_label: the app's own text; no icon.
        assertEquals("Only the phones", door.label("Only the phones"))
        assertNull(door.icon)
        // A number for a target still reads as the extension.
        assertEquals("250", door.options.single().target)
    }

    @Test
    fun aTargetTheOptionsDontListShowsAsItself() {
        val door = DoorRouting.parse(JSONObject("""{"door":"Porta","current":"299","current_label":"299","current_icon":null,
            "options":[{"target":"250","label":"Casa","icon":"home"}]}"""))!!
        assertEquals("299", door.label("none"))
        assertNull(door.icon)
        // And without current_label at all: the target.
        assertEquals("299", door.copy(currentLabel = null).label("none"))
        // A listed target without current_label takes the option's label and icon.
        val listed = door.copy(current = "250", currentLabel = null, currentIcon = null)
        assertEquals("Casa", listed.label("none"))
        assertEquals("home", listed.icon)
    }

    @Test
    fun nowhereUsesNoneLabelAndIcon() {
        val door = DoorRouting.parseDoors(JSONObject(answer))!!.single().withCurrent(null, null)
        assertNull(door.current)
        assertEquals("Só os telemóveis", door.label("fallback"))
        assertEquals("cellphone", door.icon)
    }

    @Test
    fun aHintTakesTheMessageLabelElseTheOption() {
        val door = DoorRouting.parseDoors(JSONObject(answer))!!.single()
        assertEquals("Portátil Piso 1", door.withCurrent("211", null).label("none"))
        assertNull(door.withCurrent("211", null).icon)
        assertEquals("Piso 1", door.withCurrent("211", "Piso 1").label("none"))
        assertEquals("999", door.withCurrent("999", null).label("none"))
    }

    @Test
    fun alsoRingingIsReadAndShortened() {
        val none = DoorRouting.parseDoors(JSONObject(answer))!!.single()
        assertEquals(emptyList<String>(), none.alsoRinging) // an older site doesn't send it
        assertNull(none.alsoShort())
        assertEquals("Casa Toda", none.routedAlso())

        val door = DoorRouting.parse(JSONObject("""{"door":"A","current":"250","current_label":"Casa Toda",
            "also_ringing":["Ana Sousa"," ts ","","Ana Sousa","Rui","Zé"]}"""))!!
        assertEquals(listOf("Ana Sousa", "ts", "Rui", "Zé"), door.alsoRinging)
        assertEquals("Ana Sousa, ts, Rui +1", door.alsoShort())
        assertEquals("Casa Toda, Ana Sousa, ts +2", door.routedAlso())
        assertEquals("Ana Sousa, ts", door.copy(alsoRinging = listOf("Ana Sousa", "ts")).alsoShort())
        // Ringing nowhere ("only the phones"): only the people.
        assertEquals("Ana Sousa, ts, Rui +1", door.withCurrent(null, null).routedAlso())
        assertNull(door.withCurrent(null, null).copy(alsoRinging = emptyList()).routedAlso())
    }

    @Test
    fun aRelativeOrOddHaPathIsNone() {
        assertNull(DoorRouting.parse(JSONObject("""{"door":"A","ha_path":"lovelace/0"}"""))!!.haPath)
        assertNull(DoorRouting.parse(JSONObject("""{"door":"A","ha_path":""}"""))!!.haPath)
    }

    @Test
    fun mdiIconsMapToTheAppsIcons() {
        assertEquals("icons/home", RoutingIcons.themeIcon("home"))
        assertEquals("icons/home", RoutingIcons.themeIcon("mdi:home-outline"))
        assertEquals("icons/cellphone", RoutingIcons.themeIcon("cellphone"))
        assertEquals("icons/phone", RoutingIcons.themeIcon("phone"))
        assertEquals("icons/account", RoutingIcons.themeIcon("account-group"))
        assertEquals("icons/bell_off", RoutingIcons.themeIcon("bell-off"))
        assertEquals("icons/bell_off", RoutingIcons.themeIcon("phone-off"))
        assertEquals(RoutingIcons.FALLBACK, RoutingIcons.themeIcon("laptop"))
        assertEquals(RoutingIcons.FALLBACK, RoutingIcons.themeIcon(null))
        assertEquals(RoutingIcons.FALLBACK, RoutingIcons.themeIcon(" "))
    }

    @Test
    fun theCacheMatchesDoorsIgnoringCase() {
        val cache = RoutingCache()
        val door = DoorRouting.parseDoors(JSONObject(answer))!!.single()
        cache.put("site-a", listOf(door))
        assertEquals(door, cache.get("site-a", "portão"))
        assertEquals(door, cache.get("site-a", " PORTÃO "))
        assertNull(cache.get("site-b", "Portão"))
        assertNull(cache.get("site-a", null))

        assertTrue(cache.hint("site-a", "PORTÃO", "211", "Piso 1"))
        assertEquals("Piso 1", cache.get("site-a", "Portão")!!.label("none"))
        assertFalse(cache.hint("site-a", "Portão", "211", "Piso 1")) // nothing new
        assertFalse(cache.hint("site-a", "Other", "211", null)) // unknown door: waits for the refetch

        cache.put("site-a", emptyList())
        assertNull(cache.get("site-a", "Portão"))
        cache.replace("site-a", door)
        assertEquals(door, cache.get("site-a", "Portão"))
        cache.clear("site-a")
        assertNull(cache.get("site-a", "Portão"))
    }

    @Test
    fun routingChangedPollMessage() {
        val message = PollMessage.parse(JSONObject("""{"id":"m1","type":"routing_changed","door":"Portão","current":"211","current_label":"Portátil Piso 1","at":"2026-12-04T10:00:00+00:00"}"""), "site.example")
        assertEquals(PollMessage.RoutingChanged("m1", "Portão", "211", "Portátil Piso 1", "2026-12-04T10:00:00+00:00"), message)

        val nowhere = PollMessage.parse(JSONObject("""{"id":"m2","type":"routing_changed","door":"Portão","current":null,"current_label":"Só os telemóveis"}"""), null)
        assertEquals(PollMessage.RoutingChanged("m2", "Portão", null, "Só os telemóveis", null), nowhere)

        assertTrue(PollMessage.parse(JSONObject("""{"id":"m3","type":"routing_changed","current":"211"}"""), null) is PollMessage.Ignored)
    }

    // --- the engine: requests, 404 back-off, routing_set failures ---

    private class MemoryStorage(override var config: WebhookConfig?) : WebhookStorage {
        override var status: WebhookStatus = WebhookStatus.ACTIVE
        override val deviceId: String = "device-1"
        override var eventQueue: List<String> = emptyList()
        override var pendingAcks: Set<String> = emptySet()
        override var stateChangedAt: String? = null
    }

    private class FakeTransport : WebhookTransport {
        val requests = mutableListOf<WebhookRequest>()
        val answers = ArrayDeque<HttpAnswer>()
        override fun send(request: WebhookRequest): HttpAnswer {
            requests += request
            return answers.removeFirstOrNull() ?: HttpAnswer(200, """{"success":true,"doors":[]}""")
        }
    }

    private val config = WebhookConfig("https://site.example/hooks", "pedro", "secret-token")
    private var now = 1_000_000L

    private fun TestScope.engine(transport: WebhookTransport, storage: WebhookStorage = MemoryStorage(config)): WebhookEngine {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return WebhookEngine(storage, transport, dispatcher, dispatcher, logger = { _, _ -> }, nowMs = { now })
    }

    @Test
    fun routingAsksForEveryDoorWithTheCommonFields() = runTest {
        val transport = FakeTransport()
        transport.answers.add(HttpAnswer(200, answer))
        val fetched = engine(transport).routing()
        assertEquals("Portão", (fetched as RoutingFetch.Doors).doors.single().door)
        val request = transport.requests.single()
        assertEquals("https://site.example/hooks/routing", request.url)
        val body = JSONObject(request.body)
        assertFalse(body.has("door"))
        assertEquals("pedro", body.getString("user"))
        assertEquals("device-1", body.getString("device_id"))
        assertEquals("Bearer secret-token", request.headers["Authorization"])
    }

    @Test
    fun aSiteWithoutRoutingIsLeftAloneForTenMinutes() = runTest {
        val transport = FakeTransport()
        transport.answers.add(HttpAnswer(404, """{"success":false,"code":"webhook.not_found"}"""))
        val engine = engine(transport)
        assertEquals(RoutingFetch.Unsupported, engine.routing())
        assertTrue(engine.routingUnsupported)

        now += 9 * 60_000L
        assertEquals(RoutingFetch.Unsupported, engine.routing())
        assertEquals(1, transport.requests.size) // not asked during the back-off

        now += 60_000L
        assertFalse(engine.routingUnsupported)
        assertTrue(engine.routing() is RoutingFetch.Doors)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun aFailedFetchKeepsWhatWasShownAndDoesntBackOff() = runTest {
        val transport = FakeTransport()
        transport.answers.add(HttpAnswer(500, null))
        val engine = engine(transport)
        assertEquals(RoutingFetch.Failed, engine.routing())
        assertFalse(engine.routingUnsupported)
        assertTrue(engine.routing() is RoutingFetch.Doors)
    }

    @Test
    fun noConnectionOrAnUnauthorizedSiteIsNoRouting() = runTest {
        val transport = FakeTransport()
        assertEquals(RoutingFetch.Unsupported, engine(transport, MemoryStorage(null)).routing())
        val unauthorized = MemoryStorage(config).apply { status = WebhookStatus.UNAUTHORIZED }
        assertEquals(RoutingFetch.Unsupported, engine(transport, unauthorized).routing())
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun routingSetSendsTheTargetAndReadsTheDoorBack() = runTest {
        val transport = FakeTransport()
        transport.answers.add(HttpAnswer(200, """{"success":true,"door":{"door":"Portão","current":"211","current_label":"Portátil Piso 1","options":[]}}"""))
        val result = engine(transport).routingSet("Portão", "211")
        assertEquals("211", (result as RoutingSetResult.Done).routing!!.current)
        val body = JSONObject(transport.requests.single().body)
        assertTrue(transport.requests.single().url.endsWith("/routing_set"))
        assertEquals("Portão", body.getString("door"))
        assertEquals("211", body.getString("target"))
    }

    @Test
    fun routingSetToNowhereSendsANullTarget() = runTest {
        val transport = FakeTransport()
        transport.answers.add(HttpAnswer(200, """{"success":true,"door":{"door":"Portão","current":null}}"""))
        engine(transport).routingSet("Portão", null)
        val body = JSONObject(transport.requests.single().body)
        assertTrue(body.has("target"))
        assertTrue(body.isNull("target"))
    }

    @Test
    fun routingSetFailuresCarryTheSitesMessage() = runTest {
        val transport = FakeTransport()
        transport.answers.add(HttpAnswer(503, """{"success":false,"code":"webhook.unavailable","message":"FreePBX did not answer."}"""))
        transport.answers.add(HttpAnswer(400, """{"success":false,"code":"webhook.bad_request","message":"'999' is not one of the door's options."}"""))
        transport.answers.add(HttpAnswer(502, null))
        val engine = engine(transport)
        assertEquals(RoutingSetResult.Failed("FreePBX did not answer."), engine.routingSet("Portão", "211"))
        assertEquals(RoutingSetResult.Failed("'999' is not one of the door's options."), engine.routingSet("Portão", "999"))
        assertEquals(RoutingSetResult.Failed(null), engine.routingSet("Portão", "211"))
        assertFalse(engine.routingUnsupported)
    }
}
