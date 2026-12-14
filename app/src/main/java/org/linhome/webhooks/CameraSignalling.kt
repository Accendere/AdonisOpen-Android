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
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URLEncoder

/** Why a camera's live view could not start. */
enum class CameraFailure {
    /** The phone has no connection to the camera's site (no webhooks): nothing to authenticate with. */
    NO_CONNECTION,

    /** The camera has no video link, or one on another server than the site's (the site's key never goes there). */
    NO_VIDEO_LINK,

    /** 401: the site doesn't take this phone's key any more. */
    UNAUTHORIZED,

    /** 403: the person is not in the camera's groups. */
    FORBIDDEN,

    /** 404: no such camera at the site. */
    NOT_FOUND,

    /** 503: the site's video relay is not ready (go2rtc unreachable, relay not set up). */
    UNAVAILABLE,

    /** 503 with a busy port: the relay's router port is used by something else at the site. */
    PORT_BUSY,

    /** The site didn't answer in time. */
    TIMEOUT,

    /** No answer at all (no network, the site unreachable). */
    NETWORK,

    /** An answer that is no SDP, or another HTTP status. */
    BAD_ANSWER,

    /** The video never came (ICE failed: the media port unreachable), or the page could not start. */
    NO_VIDEO
}

/** The outcome of one signalling exchange. */
sealed class CameraAnswer {
    /** The site's SDP answer, for the page. */
    data class Sdp(val sdp: String) : CameraAnswer()

    /** It failed: [reason] is the site's own `reason` (or `error`) when it gave one, [status] the HTTP status. */
    data class Failed(val failure: CameraFailure, val reason: String? = null, val status: Int? = null) : CameraAnswer()
}

/**
 * A camera door's signalling: the page's SDP offer (complete, the app waited for ICE gathering) goes to the camera's
 * `webrtc` URL, which answers with the SDP answer (Adonis forwards it to the site's go2rtc). The request carries the
 * same authentication as the app's webhooks to that site: `Authorization: Bearer <token>`, and the person's user name
 * (the webhooks carry it in their JSON body; here the body is the SDP, so it goes in the `X-Adonis-Open-User` header
 * and the `user` query parameter). The token never goes into the page or a URL, and only to the site's own server.
 */
object CameraSignalling {

    const val USER_HEADER = "X-Adonis-Open-User"

    /** Null when [webrtcUrl] is not on the site's server: the site's token is only good there. */
    fun request(config: WebhookConfig, webrtcUrl: String, offerSdp: String): WebhookRequest? {
        val url = WebhookConfig.normalizedHttpsUrl(webrtcUrl) ?: return null
        if (!WebhookConfig.sameServer(url, config.baseUrl)) return null
        val headers = linkedMapOf(
            "Content-Type" to "application/sdp",
            "Accept" to "application/sdp, application/json",
            USER_HEADER to config.user
        )
        if (config.auth == WebhookAuth.BEARER) headers["Authorization"] = "Bearer ${config.token}"
        val withUser = url + "?user=" + URLEncoder.encode(config.user, "UTF-8")
        return WebhookRequest(withUser, offerSdp, headers)
    }

    /** What the site's answer means. */
    fun classify(answer: HttpAnswer): CameraAnswer {
        val json = answer.body?.let { body -> runCatching { JSONObject(body) }.getOrNull() }
        val reason = json?.let { j ->
            listOf("reason", "error", "message").firstNotNullOfOrNull { key ->
                if (j.has(key) && !j.isNull(key)) j.optString(key).trim().ifEmpty { null } else null
            }
        }
        return when (answer.status) {
            200, 201 -> {
                val sdp = answer.body?.trim()
                if (sdp != null && sdp.startsWith("v=0")) CameraAnswer.Sdp(sdp.replace("\r\n", "\n").replace("\n", "\r\n") + "\r\n")
                else CameraAnswer.Failed(CameraFailure.BAD_ANSWER, null, answer.status)
            }
            401 -> CameraAnswer.Failed(CameraFailure.UNAUTHORIZED, reason, 401)
            403 -> CameraAnswer.Failed(CameraFailure.FORBIDDEN, reason, 403)
            404 -> CameraAnswer.Failed(CameraFailure.NOT_FOUND, reason, 404)
            503 -> {
                val all = listOfNotNull(json?.optString("error"), json?.optString("reason")).joinToString(" ").lowercase()
                val busy = "busy" in all
                CameraAnswer.Failed(if (busy) CameraFailure.PORT_BUSY else CameraFailure.UNAVAILABLE, reason, 503)
            }
            else -> CameraAnswer.Failed(CameraFailure.BAD_ANSWER, reason, answer.status)
        }
    }

    /** Sends [request] and classifies the answer; no answer in time is [CameraFailure.TIMEOUT], none at all NETWORK. */
    fun exchange(transport: WebhookTransport, request: WebhookRequest): CameraAnswer = try {
        classify(transport.send(request))
    } catch (e: InterruptedIOException) {
        CameraAnswer.Failed(CameraFailure.TIMEOUT)
    } catch (e: IOException) {
        CameraAnswer.Failed(CameraFailure.NETWORK, e.javaClass.simpleName)
    }

    /** The whole exchange for a camera: [config] null (no connection to its site) or a bad link fail at once. */
    fun offer(transport: WebhookTransport, config: WebhookConfig?, webrtcUrl: String?, offerSdp: String): CameraAnswer {
        if (config == null) return CameraAnswer.Failed(CameraFailure.NO_CONNECTION)
        val url = webrtcUrl ?: return CameraAnswer.Failed(CameraFailure.NO_VIDEO_LINK)
        val request = request(config, url, offerSdp) ?: return CameraAnswer.Failed(CameraFailure.NO_VIDEO_LINK)
        return exchange(transport, request)
    }
}
