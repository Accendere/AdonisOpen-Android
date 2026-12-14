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

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.time.ZoneOffset

/** A camera door's signalling: the request (the webhooks' authentication), the answers, the failures. */
class CameraSignallingTest {

    private val config = WebhookConfig("https://site.example:8443/api/public/webhooks/adonis-open", "pedro", "secret-token")
    private val url = "https://site.example:8443/api/public/adonis-open/camera/7/webrtc"
    private val offer = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\n"

    private class Transport(val answer: () -> HttpAnswer) : WebhookTransport {
        val requests = mutableListOf<WebhookRequest>()
        override fun send(request: WebhookRequest): HttpAnswer {
            requests += request
            return answer()
        }
    }

    @Test
    fun theOfferGoesWithTheWebhooksAuthentication() {
        val request = CameraSignalling.request(config, url, offer)!!
        assertEquals("$url?user=pedro", request.url)
        assertEquals(offer, request.body)
        assertEquals("application/sdp", request.headers["Content-Type"])
        assertEquals("Bearer secret-token", request.headers["Authorization"])
        assertEquals("pedro", request.headers[CameraSignalling.USER_HEADER])
        assertFalse("the token stays out of the URL", "secret-token" in request.url)
        assertFalse("and out of the log line", "secret-token" in request.toString())
    }

    @Test
    fun noAuthorizationForASiteWithoutToken() {
        val request = CameraSignalling.request(config.copy(auth = WebhookAuth.NONE, token = ""), url, offer)!!
        assertNull(request.headers["Authorization"])
    }

    @Test
    fun theTokenNeverGoesToAnotherServer() {
        assertNull(CameraSignalling.request(config, "https://elsewhere.example/api/camera/7/webrtc", offer))
        assertNull(CameraSignalling.request(config, "https://site.example:9999/api/camera/7/webrtc", offer))
        assertNull(CameraSignalling.request(config, "http://site.example:8443/api/camera/7/webrtc", offer))
        val result = CameraSignalling.offer(Transport { HttpAnswer(200, "v=0") }, config, "https://elsewhere.example/x", offer)
        assertEquals(CameraFailure.NO_VIDEO_LINK, (result as CameraAnswer.Failed).failure)
    }

    @Test
    fun theAnswerIsTheSitesSdp() {
        val transport = Transport { HttpAnswer(200, "v=0\r\ns=go2rtc\r\n") }
        val result = CameraSignalling.offer(transport, config, url, offer)
        assertTrue(result is CameraAnswer.Sdp)
        assertTrue((result as CameraAnswer.Sdp).sdp.startsWith("v=0\r\ns=go2rtc"))
        assertEquals(1, transport.requests.size)
    }

    private fun failure(status: Int, body: String?) = (CameraSignalling.classify(HttpAnswer(status, body)) as CameraAnswer.Failed)

    @Test
    fun theSitesRefusalsAreTold() {
        assertEquals(CameraFailure.UNAUTHORIZED, failure(401, """{"error":"unauthorized"}""").failure)
        val forbidden = failure(403, """{"error":"forbidden","reason":"not_in_groups"}""")
        assertEquals(CameraFailure.FORBIDDEN, forbidden.failure)
        assertEquals("not_in_groups", forbidden.reason)
        assertEquals(CameraFailure.NOT_FOUND, failure(404, null).failure)
        assertEquals(CameraFailure.UNAVAILABLE, failure(503, """{"error":"unavailable","reason":"go2rtc_unreachable"}""").failure)
        assertEquals(CameraFailure.PORT_BUSY, failure(503, """{"error":"unavailable","reason":"port_busy"}""").failure)
        assertEquals(CameraFailure.BAD_ANSWER, failure(500, "oops").failure)
        assertEquals(CameraFailure.BAD_ANSWER, failure(200, "<html>").failure)
    }

    @Test
    fun noAnswerInTimeIsATimeout() {
        val result = CameraSignalling.offer(Transport { throw SocketTimeoutException("read timed out") }, config, url, offer)
        assertEquals(CameraFailure.TIMEOUT, (result as CameraAnswer.Failed).failure)
        val down = CameraSignalling.offer(Transport { throw java.io.IOException("down") }, config, url, offer)
        assertEquals(CameraFailure.NETWORK, (down as CameraAnswer.Failed).failure)
    }

    @Test
    fun withoutTheSitesConnectionNothingIsSent() {
        val transport = Transport { HttpAnswer(200, "v=0") }
        assertEquals(CameraFailure.NO_CONNECTION, (CameraSignalling.offer(transport, null, url, offer) as CameraAnswer.Failed).failure)
        assertEquals(CameraFailure.NO_VIDEO_LINK, (CameraSignalling.offer(transport, config, null, offer) as CameraAnswer.Failed).failure)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun aCamerasSiteButtonNamesTheCameraAsTheDoor() {
        val sent = mutableListOf<Pair<String, JSONObject>>()
        val reporter = CallReporter({ _, e, f, _ -> sent += e to f }, nowMs = { 1_762_603_200_000L }, zone = ZoneOffset.UTC)
        reporter.onDoorAction(null, "action_unlock", "lock_patio", early = false, sent = true, site = "a", door = "camera:7", phase = "camera")
        val (event, fields) = sent.single()
        assertEquals("door_action", event)
        assertEquals("camera:7", fields.getString("door"))
        assertEquals("camera", fields.getString("phase"))
        assertEquals("lock_patio", fields.getString("code"))
        assertTrue(fields.isNull("call_id"))
    }
}
