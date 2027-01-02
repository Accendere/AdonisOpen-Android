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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/** Whether the app may call the site's webhooks. */
enum class WebhookStatus(val wireName: String) {
    /** Calling normally (or nothing configured). */
    ACTIVE("active"),

    /** The site answered 401: the person must scan their link again. No calls until a new link. */
    UNAUTHORIZED("unauthorized"),

    /** The site answered 404: webhooks off. No calls until a new link (or one try at the next app start). */
    NOT_FOUND("not_found");

    companion object {
        fun fromWireName(name: String?): WebhookStatus = values().firstOrNull { it.wireName == name } ?: ACTIVE
    }
}

/** Where the webhook settings live between runs. */
interface WebhookStorage {
    var config: WebhookConfig?
    var status: WebhookStatus

    /** A random id made once on first use and kept for good (a new link doesn't reset it). */
    val deviceId: String

    /** Events waiting to be sent, oldest first, each a JSON object `{"event", "fields", "at"}`. Survives a restart. */
    var eventQueue: List<String>

    /** Ids of poll messages handled but not yet acknowledged to the site. */
    var pendingAcks: Set<String>

    /**
     * When this site's door-call switch last really changed (the main switch or the site's own, any cause), ISO 8601;
     * null before the first change. Sent as `at` with every state report that isn't a fresh change (app start, new
     * link, retries), so the site never takes a repeat of an old state for a newer change than its own `receive_calls`.
     */
    var stateChangedAt: String?
}

/** Log sink; messages never contain the token. */
fun interface WebhookLog {
    fun log(level: Level, message: String)

    enum class Level { INFO, WARNING, ERROR }
}

/**
 * Sends `state` and runs the `poll` timer, following the contract in Adonis's
 * `docs/features/adonis-open-webhooks.md`.
 *
 * Every public method must be called from the same thread (the main thread in the app);
 * [mainDispatcher] runs the logic, [ioDispatcher] the HTTP calls.
 */
class WebhookEngine(
    private val storage: WebhookStorage,
    private val transport: WebhookTransport,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val logger: WebhookLog,
    private val onStatusChanged: (WebhookStatus) -> Unit = {},
    private val onPollMessages: (List<JSONObject>) -> Unit = {},
    private val appVersion: String? = null,
    private val clock: () -> String = { OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) },
    /** Epoch milliseconds, for the `routing` back-off (a test clock in the tests). */
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** The phone's SIP instance id (see [WebhookMeta.sipInstance]); null when there is none yet. */
    private val sipInstance: () -> String? = { null }
) {
    companion object {
        private const val TAG = "[Webhooks]"

        /** Waits between failed `state` sends: 10 s, 30 s, 2 min, then every 10 min. */
        val RETRY_DELAYS_MS = longArrayOf(10_000, 30_000, 120_000, 600_000)

        fun retryDelayMs(attempt: Int): Long = RETRY_DELAYS_MS[attempt.coerceIn(0, RETRY_DELAYS_MS.size - 1)]

        /** At most this many events wait; when full, the oldest is dropped. */
        const val MAX_QUEUED_EVENTS = 200

        /** How long `who_answered` may take before the app gives up (the site itself waits ~2 s). */
        const val WHO_ANSWERED_TIMEOUT_MS = 4_000L

        /** How long a call for a paused site waits for that site's poll before it is declined anyway. */
        const val CALL_TIME_POLL_TIMEOUT_MS = 2_500L

        /** How long `ring` may take (the picture included); the Doors screen asks again a few seconds later anyway. */
        const val RING_TIMEOUT_MS = 4_000L

        /** How long `ring_open` may take: the site opens the door and hangs up the intercom's calls. */
        const val RING_OPEN_TIMEOUT_MS = 8_000L

        /** A site that answered `ring` with 404/400 (an Adonis without it) is not asked again for this long. */
        const val RING_UNSUPPORTED_BACKOFF_MS = 10 * 60_000L

        /** How long `routing` may take: the site reads each door's current target from FreePBX. */
        const val ROUTING_TIMEOUT_MS = 8_000L

        /** How long `routing_set` may take: the site changes FreePBX, then reads it back. */
        const val ROUTING_SET_TIMEOUT_MS = 20_000L

        /** How long `config_request` may take. */
        const val CONFIG_REQUEST_TIMEOUT_MS = 10_000L

        /** A site that answered `routing` with 404 (an Adonis without it) is not asked again for this long. */
        const val ROUTING_UNSUPPORTED_BACKOFF_MS = 10 * 60_000L

        /** [pollOnScreen] doesn't ask again when the polling loop asked this recently. */
        const val ON_SCREEN_REPOLL_MIN_MS = 5_000L

        /** The `cause` of a state change that applies the site's own `receive_calls`. */
        const val CAUSE_SITE = "site"
    }

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var stateJob: Job? = null
    private var pollJob: Job? = null
    private var eventsJob: Job? = null

    /** True while a failed event send waits for its next try. */
    var eventsWaitingForRetry: Boolean = false
        private set

    /** The switch state that still has to reach the site, or null when the site has the latest one. */
    var pendingState: Boolean? = null
        private set

    /** The `cause` sent with [pendingState] (see [WebhookProtocol.stateRequest]). */
    private var pendingCause: String? = null

    /** The `at` sent with [pendingState]: when that state came about, not when it is (re)sent. */
    private var pendingAt: String? = null

    /** The one-off poll of [pollNow] while it runs (a second call waits for the same one). */
    private var pollNowJob: Deferred<Boolean>? = null

    /** True while a failed `state` send waits for its next try. */
    var waitingForRetry: Boolean = false
        private set

    private var foreground = false

    /** When the polling loop last asked the site ([nowMs]); see [pollOnScreen]. */
    private var lastPollStartedMs = Long.MIN_VALUE / 2

    val status: WebhookStatus get() = storage.status

    /** The settings in use, or null when the site gave none. */
    val config: WebhookConfig? get() = storage.config

    private fun meta(at: String? = clock()) = WebhookMeta(storage.deviceId, appVersion, at, runCatching(sipInstance).getOrNull())

    private fun info(message: String) = logger.log(WebhookLog.Level.INFO, "$TAG $message")
    private fun warn(message: String) = logger.log(WebhookLog.Level.WARNING, "$TAG $message")
    private fun error(message: String) = logger.log(WebhookLog.Level.ERROR, "$TAG $message")

    /** App start: send the current state (it repairs one that was lost) and start polling if asked to. */
    fun onAppStart(enabled: Boolean) {
        if (storage.config == null) return
        if (storage.status == WebhookStatus.NOT_FOUND) {
            // The site may have turned its webhooks back on: one try per app start.
            info("Webhooks were off on the site (404); trying once more at app start")
            setStatus(WebhookStatus.ACTIVE)
        }
        sendState(enabled)
        flushEvents()
        updatePolling()
    }

    /** The door-call switch changed; [cause] `site` when it applies the site's `receive_calls` ([CAUSE_SITE]). */
    fun onSwitchChanged(enabled: Boolean, cause: String? = null) {
        // A fresh change: its own time, remembered for every later report of this state.
        val at = clock()
        storage.stateChangedAt = at
        sendState(enabled, cause, at)
    }

    /**
     * A setup link carrying a SIP account was applied: [config] replaces the stored one,
     * or clears it when the link had no (usable) webhook fields. [keepQueued]: the site's own update, applied without
     * asking ([AutoApply]), maybe right after a call: that call's queued events and the acks still go, to the same person
     * on the same server.
     */
    fun onLinkApplied(config: WebhookConfig?, enabled: Boolean, keepQueued: Boolean = false) {
        val previous = storage.config
        storage.config = config
        setStatus(WebhookStatus.ACTIVE)
        stateJob?.cancel()
        pendingState = null
        waitingForRetry = false
        val sameReceiver = previous != null && config != null && previous.user == config.user &&
            WebhookConfig.sameServer(previous.baseUrl, config.baseUrl)
        if (keepQueued && sameReceiver) {
            flushEvents()
        } else {
            // Events and acks belonged to the previous settings (maybe another site or person): drop them.
            eventsJob?.cancel()
            eventsJob = null
            eventsWaitingForRetry = false
            storage.eventQueue = emptyList()
            storage.pendingAcks = emptySet()
        }
        if (config == null) {
            info("Setup link has no webhooks: calling nothing")
        } else {
            info("Setup link applied: $config")
            sendState(enabled)
            // The person's own changes are gone, or some are kept (SettingsMerge): tell the site, so what it shows its
            // admins is right.
            if (previous?.editedLocally == true && WebhookConfig.sameServer(previous.baseUrl, config.baseUrl)) {
                reportSettings(config, config.sending, config.askedBySite - config.sending, leaving = false)
            }
        }
        updatePolling()
    }

    /** What [applyLocalEdit] did. */
    enum class LocalEdit {
        /** Saved; the events go to the same server as before, with the site's key. */
        SAVED,

        /** Saved; the events go to another server now, so the site's key was removed (a new setup code brings it back). */
        SAVED_KEY_REMOVED,

        /** The address isn't a usable `https://` address: nothing changed. */
        INVALID_ADDRESS
    }

    /**
     * The person changed the webhook settings in Settings: [events] are the ones the phone sends from now on, and
     * [baseUrl] where. They have the last word (no event is locked by the site). On the same server the site's key
     * stays; on another one it is removed, never sent there, and so are the events still queued for the old one.
     *
     * The site is told, once, with `webhook_settings` ([WebhookEvents.SETTINGS]): the events it asked for that are
     * off now, and whether the phone is leaving it (sent to the old server, before the switch). Outside the queue on
     * purpose: an older site answers 404 to an event it doesn't know, which in the queue would stop every call.
     */
    fun applyLocalEdit(events: Set<String>, baseUrl: String, enabled: Boolean): LocalEdit {
        val current = storage.config ?: return LocalEdit.INVALID_ADDRESS
        val url = WebhookConfig.normalizedHttpsUrl(baseUrl) ?: return LocalEdit.INVALID_ADDRESS
        val leaving = !WebhookConfig.sameServer(current.baseUrl, url)
        val known = events.filter { it in WebhookEvents.KNOWN }.toSet()
        val asked = current.askedBySite
        reportSettings(current, known, asked - known, leaving)
        val updated = current.copy(
            baseUrl = url,
            events = known,
            siteEvents = asked,
            editedLocally = true,
            token = if (leaving) "" else current.token,
            auth = if (leaving) WebhookAuth.NONE else current.auth
        )
        storage.config = updated
        info("Settings changed here: $updated")
        if (leaving) {
            eventsJob?.cancel()
            eventsJob = null
            eventsWaitingForRetry = false
            storage.eventQueue = emptyList()
            storage.pendingAcks = emptySet()
            setStatus(WebhookStatus.ACTIVE)
            sendState(enabled)
        }
        updatePolling()
        return if (leaving) LocalEdit.SAVED_KEY_REMOVED else LocalEdit.SAVED
    }

    /** What a `config_report` came to ([reportConfig]). */
    enum class ReportOutcome { SENT, UNSUPPORTED, FAILED }

    /**
     * `config_report` ([WebhookEvents.CONFIG_REPORT]): what this phone runs for the site ([ConfigReport]), [fields] over
     * the common body. Outside the queue, like `webhook_settings`: a site that doesn't know it (an older Adonis answers
     * 404) gets [ReportOutcome.UNSUPPORTED], and in the queue it would stop every call. Three tries at most.
     */
    suspend fun reportConfig(fields: JSONObject): ReportOutcome {
        val config = storage.config ?: return ReportOutcome.FAILED
        if (storage.status != WebhookStatus.ACTIVE) return ReportOutcome.FAILED
        val request = WebhookProtocol.eventRequest(config, WebhookEvents.CONFIG_REPORT, fields, meta())
        for (attempt in 0 until 3) {
            when (val outcome = withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }) {
                is WebhookOutcome.Ok -> {
                    info("config_report sent")
                    return ReportOutcome.SENT
                }
                WebhookOutcome.NotFound -> {
                    info("config_report: this site doesn't take it")
                    return ReportOutcome.UNSUPPORTED
                }
                is WebhookOutcome.Retry, is WebhookOutcome.TooMany -> delay(retryDelayMs(attempt))
                is WebhookOutcome.AppBug -> {
                    warn("config_report rejected: HTTP ${outcome.status} ${outcome.code ?: ""} ${outcome.message ?: ""}".trim())
                    return ReportOutcome.FAILED
                }
                else -> {
                    info("config_report not taken (${outcome.javaClass.simpleName})")
                    return ReportOutcome.FAILED
                }
            }
        }
        warn("config_report not sent after 3 tries")
        return ReportOutcome.FAILED
    }

    /** `webhook_settings` to [config]'s server: a few tries, and whatever it answers changes nothing here. */
    private fun reportSettings(config: WebhookConfig, sending: Set<String>, off: Set<String>, leaving: Boolean) {
        val fields = JSONObject()
            .put("events", org.json.JSONArray(sending.sorted()))
            .put("events_off", org.json.JSONArray(off.sorted()))
            .put("leaving", leaving)
        val request = WebhookProtocol.eventRequest(config, WebhookEvents.SETTINGS, fields, meta())
        scope.launch {
            for (attempt in 0 until 3) {
                when (val outcome = withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }) {
                    is WebhookOutcome.Ok -> {
                        info("webhook_settings sent")
                        return@launch
                    }
                    is WebhookOutcome.Retry, is WebhookOutcome.TooMany -> delay(retryDelayMs(attempt))
                    else -> {
                        info("webhook_settings not taken by the site (${outcome.javaClass.simpleName}); nothing changes")
                        return@launch
                    }
                }
            }
            warn("webhook_settings not sent after 3 tries")
        }
    }

    /**
     * The phone is leaving this site for good: tells it `state` with enabled=false, so its Campainha card stops
     * showing the phone as taking calls. Best effort, a few tries, outside the queue and the state job (the caller
     * clears and shuts the engine right after, which must not cancel it). Call it BEFORE the connection is cleared.
     * If the app dies during the retries the site keeps its last state, as when a phone is simply uninstalled.
     */
    fun sendFinalState() {
        val current = storage.config ?: return
        if (storage.status != WebhookStatus.ACTIVE) return
        val request = WebhookProtocol.stateRequest(current, false, meta()) ?: return
        scope.launch {
            for (attempt in 0 until 3) {
                when (val outcome = withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }) {
                    is WebhookOutcome.Ok -> {
                        info("Final state (enabled=false) sent to the site being removed")
                        return@launch
                    }
                    is WebhookOutcome.Retry, is WebhookOutcome.TooMany -> delay(retryDelayMs(attempt))
                    else -> {
                        info("Final state not taken by the site (${outcome.javaClass.simpleName})")
                        return@launch
                    }
                }
            }
            warn("Final state not sent after 3 tries")
        }
    }

    /** The network came back: resend a state whose last send failed, right away. */
    fun onNetworkAvailable() {
        if (eventsWaitingForRetry) {
            info("Network is back: resending queued events")
            eventsJob?.cancel()
            eventsJob = null
            eventsWaitingForRetry = false
            flushEvents()
        }
        val state = pendingState ?: return
        if (waitingForRetry) {
            info("Network is back: resending state")
            sendState(state, pendingCause, pendingAt)
        }
    }

    /**
     * Queues [event] with its [fields] (merged over `user`, `device_id`, `platform`, `app_version`, `at`)
     * when the site asked for it, and sends the queue in order. [at] defaults to now.
     */
    fun sendEvent(event: String, fields: JSONObject, at: String? = null) {
        val config = storage.config ?: return
        if (!config.sends(event) || storage.status != WebhookStatus.ACTIVE) return
        val entry = JSONObject().put("event", event).put("fields", fields).put("at", at ?: clock())
        val queue = storage.eventQueue.toMutableList()
        queue += entry.toString()
        while (queue.size > MAX_QUEUED_EVENTS) {
            warn("Event queue full: dropping the oldest event")
            queue.removeAt(0)
        }
        storage.eventQueue = queue
        flushEvents()
    }

    /**
     * Asks the site who answered a call this phone saw answered elsewhere, or who opened the door during a door call
     * that ended missed ([WhoAnswered.openedDoor]). Null when the site doesn't say, doesn't want call events, or
     * doesn't answer in time. Never changes the webhook status.
     */
    suspend fun whoAnswered(callId: String?, door: String?): WhoAnswered? {
        val config = storage.config ?: return null
        if (storage.status != WebhookStatus.ACTIVE || !config.reportsCalls) return null
        val request = WebhookProtocol.whoAnsweredRequest(config, callId, door, meta())
        val outcome = withTimeoutOrNull(WHO_ANSWERED_TIMEOUT_MS) {
            withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }
        }
        if (outcome == null) {
            info("who_answered: no answer in time")
            return null
        }
        return when (outcome) {
            is WebhookOutcome.Ok -> WhoAnswered.parse(outcome.body)
            else -> {
                info("who_answered: ${outcome.javaClass.simpleName}")
                null
            }
        }
    }

    /** Until when (epoch ms) this site is not asked `ring` again: it answered 404/400 (an Adonis without it). */
    private var ringUnsupportedUntilMs = 0L

    /**
     * Asks the site whether its door is ringing now (`ring`); with [snapshot], for the camera's picture too. Null
     * when the site can't be asked or didn't answer in [timeoutMs]. Never changes the webhook status: a site
     * without `ring` (404, 400) is left alone for [RING_UNSUPPORTED_BACKOFF_MS].
     */
    suspend fun ring(snapshot: Boolean, timeoutMs: Long = RING_TIMEOUT_MS, decodeBase64: (String) -> ByteArray?): RingStatus? {
        val body = ringCall(timeoutMs) { config -> WebhookProtocol.ringRequest(config, snapshot, meta()) } ?: return null
        return RingStatus.parse(body, decodeBase64)
    }

    /** Opens the ringing door and silences the phones (`ring_open`). Null when the site couldn't be asked. */
    suspend fun ringOpen(timeoutMs: Long = RING_OPEN_TIMEOUT_MS): RingOpenResult? =
        RingOpenResult.parse(ringCall(timeoutMs) { config -> WebhookProtocol.ringOpenRequest(config, meta()) })

    private suspend fun ringCall(timeoutMs: Long, request: (WebhookConfig) -> WebhookRequest): JSONObject? {
        val config = storage.config ?: return null
        if (storage.status != WebhookStatus.ACTIVE || System.currentTimeMillis() < ringUnsupportedUntilMs) return null
        val outcome = withTimeoutOrNull(timeoutMs) {
            withContext(ioDispatcher) { WebhookProtocol.call(transport, request(config)) }
        } ?: return null
        return when (outcome) {
            is WebhookOutcome.Ok -> outcome.body
            WebhookOutcome.NotFound, is WebhookOutcome.AppBug -> {
                info("ring: this site doesn't answer it (${outcome.javaClass.simpleName}); not asking again for a while")
                ringUnsupportedUntilMs = System.currentTimeMillis() + RING_UNSUPPORTED_BACKOFF_MS
                null
            }
            else -> null
        }
    }

    /** Until when (epoch ms) this site is not asked `routing` again: it answered 404 (an Adonis without it). */
    private var routingUnsupportedUntilMs = 0L

    /** Whether this site is in its `routing` back-off (an older Adonis): its doors show no "Rings at" line. */
    val routingUnsupported: Boolean get() = nowMs() < routingUnsupportedUntilMs

    /**
     * Asks the site where the person's doors ring (`routing`); [door] for one door, null for all. A site without it
     * (404) is left alone for [ROUTING_UNSUPPORTED_BACKOFF_MS] and reads [RoutingFetch.Unsupported] meanwhile. Never
     * changes the webhook status.
     */
    suspend fun routing(door: String? = null, timeoutMs: Long = ROUTING_TIMEOUT_MS): RoutingFetch {
        val config = storage.config ?: return RoutingFetch.Unsupported
        if (storage.status != WebhookStatus.ACTIVE) return RoutingFetch.Unsupported
        if (routingUnsupported) return RoutingFetch.Unsupported
        val request = WebhookProtocol.routingRequest(config, door, meta())
        val outcome = withTimeoutOrNull(timeoutMs) {
            withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }
        } ?: return RoutingFetch.Failed.also { info("routing: no answer in time") }
        return when (outcome) {
            is WebhookOutcome.Ok -> DoorRouting.parseDoors(outcome.body)?.let { RoutingFetch.Doors(it) }
                ?: RoutingFetch.Failed.also { warn("routing: the answer has no doors") }
            WebhookOutcome.NotFound -> {
                info("routing: this site doesn't answer it; not asking again for a while")
                routingUnsupportedUntilMs = nowMs() + ROUTING_UNSUPPORTED_BACKOFF_MS
                RoutingFetch.Unsupported
            }
            is WebhookOutcome.AppBug -> {
                warn("routing: ${outcome.status} ${outcome.code} ${outcome.message}")
                RoutingFetch.Failed
            }
            else -> {
                info("routing: ${outcome.javaClass.simpleName}")
                RoutingFetch.Failed
            }
        }
    }

    /**
     * Changes where [door] rings (`routing_set`) to [target] (null: nowhere). Not retried: the person sees the result
     * and decides. [RoutingSetResult.Failed] carries the site's message when it gave one.
     */
    suspend fun routingSet(door: String, target: String?, timeoutMs: Long = ROUTING_SET_TIMEOUT_MS): RoutingSetResult {
        val config = storage.config ?: return RoutingSetResult.Failed(null)
        if (storage.status != WebhookStatus.ACTIVE) return RoutingSetResult.Failed(null)
        val request = WebhookProtocol.routingSetRequest(config, door, target, meta())
        val outcome = withTimeoutOrNull(timeoutMs) {
            withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }
        } ?: return RoutingSetResult.Failed(null).also { info("routing_set: no answer in time") }
        return when (outcome) {
            is WebhookOutcome.Ok -> RoutingSetResult.Done(DoorRouting.parse(outcome.body?.optJSONObject("door")))
            is WebhookOutcome.AppBug -> {
                warn("routing_set: ${outcome.status} ${outcome.code} ${outcome.message}")
                RoutingSetResult.Failed(outcome.message)
            }
            is WebhookOutcome.Retry -> {
                info("routing_set: ${outcome.reason}")
                RoutingSetResult.Failed(outcome.message)
            }
            WebhookOutcome.NotFound -> {
                routingUnsupportedUntilMs = nowMs() + ROUTING_UNSUPPORTED_BACKOFF_MS
                RoutingSetResult.Failed(null)
            }
            else -> {
                info("routing_set: ${outcome.javaClass.simpleName}")
                RoutingSetResult.Failed(null)
            }
        }
    }

    /**
     * Asks the site for a link with the person's current settings (`config_request`), whatever its poll mode: the
     * person asked. The link is only taken on the site's own host, like a pushed one.
     */
    suspend fun requestConfig(timeoutMs: Long = CONFIG_REQUEST_TIMEOUT_MS): ConfigRequest {
        val config = storage.config ?: return ConfigRequest.Failed
        if (storage.status != WebhookStatus.ACTIVE) return ConfigRequest.Failed
        val request = WebhookProtocol.configRequest(config, storage.deviceId, meta())
        val outcome = withTimeoutOrNull(timeoutMs) {
            withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }
        } ?: return ConfigRequest.Failed.also { info("config_request: no answer in time") }
        return when (outcome) {
            is WebhookOutcome.Ok -> ConfigRequest.parse(outcome.body, config.host)
                .also { if (it == ConfigRequest.Failed) warn("config_request: the answer has no usable link") }
            WebhookOutcome.NotFound -> ConfigRequest.Unsupported
            else -> ConfigRequest.Failed.also { info("config_request: ${outcome.javaClass.simpleName}") }
        }
    }

    /** The app came to the screen or left it (for poll mode "foreground_only"). Coming to the screen polls at once. */
    fun setForeground(isForeground: Boolean) {
        if (foreground == isForeground) return
        foreground = isForeground
        if (isForeground) pollOnScreen() else updatePolling()
    }

    /**
     * The app's main screen was shown: a site that polls is asked now, not when the running loop's wait ends. That
     * wait can be a whole interval (longer when the phone slept), and what the site pushed meanwhile is often what
     * the person opened the app for. Nothing when the loop asked less than [ON_SCREEN_REPOLL_MIN_MS] ago.
     */
    fun pollOnScreen() {
        if (!shouldPoll()) return
        if (pollJob?.isActive == true && nowMs() - lastPollStartedMs < ON_SCREEN_REPOLL_MIN_MS) return
        pollJob?.cancel()
        pollJob = null
        updatePolling()
    }

    /**
     * Whether [pollNow] may ask this site: it has a connection that works and polls at all (a site that set
     * `poll_mode` never is never polled, not even for a call).
     */
    fun canPollNow(): Boolean {
        val config = storage.config ?: return false
        return storage.status == WebhookStatus.ACTIVE && config.pollMode != PollMode.NEVER
    }

    /**
     * One poll now, outside the timer, for an incoming call of a paused site: its messages are handled (and
     * acknowledged) exactly as the timer's, so a `receive_calls` that switched this phone on is applied before the
     * call is decided. True when the site answered within [timeoutMs]; an answer that comes later is still handled
     * (the switch catches up; the call was decided without it).
     */
    suspend fun pollNow(timeoutMs: Long = CALL_TIME_POLL_TIMEOUT_MS): Boolean {
        if (!canPollNow()) return false
        val running = pollNowJob?.takeIf { it.isActive } ?: scope.async {
            val config = storage.config ?: return@async false
            val acks = storage.pendingAcks
            val request = WebhookProtocol.pollRequest(config, storage.deviceId, acks, meta())
            // In the engine's scope, not the caller's: the caller's timeout must not drop an answer already on its way.
            when (val outcome = withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }) {
                is WebhookOutcome.Ok -> {
                    handlePollAnswer(outcome, acks)
                    true
                }
                WebhookOutcome.Unauthorized -> {
                    warn("Site answered 401 to a call-time poll: the person must scan their link again; stopping all calls")
                    stopAll(WebhookStatus.UNAUTHORIZED)
                    false
                }
                WebhookOutcome.NotFound -> {
                    warn("Site answered 404 to a call-time poll: webhooks are off; stopping all calls until a new link")
                    stopAll(WebhookStatus.NOT_FOUND)
                    false
                }
                else -> {
                    info("Call-time poll not answered (${outcome.javaClass.simpleName})")
                    false
                }
            }
        }.also { pollNowJob = it }
        val answered = withTimeoutOrNull(timeoutMs) { running.await() }
        if (answered == null) info("Call-time poll: no answer within $timeoutMs ms")
        return answered == true
    }

    /** A poll answered 200: the acks it carried are done; its messages are queued for acknowledgement and handed over. */
    private fun handlePollAnswer(outcome: WebhookOutcome.Ok, acks: Set<String>) {
        if (acks.isNotEmpty()) storage.pendingAcks = storage.pendingAcks - acks
        val array = outcome.body?.optJSONArray("messages")
        val messages = (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }
        if (messages.isEmpty()) return
        info("Poll returned ${messages.size} message(s)")
        // Every message with an id is acknowledged in the next poll, whatever its type:
        // an unknown type is ignored, but acknowledged so the site stops re-sending it.
        val ids = messages.mapNotNull { it.optString("id", "").ifEmpty { null } }
        if (ids.isNotEmpty()) storage.pendingAcks = storage.pendingAcks + ids
        onPollMessages(messages)
    }

    fun shouldPoll(): Boolean {
        val config = storage.config ?: return false
        if (storage.status != WebhookStatus.ACTIVE) return false
        return when (config.pollMode) {
            PollMode.NEVER -> false
            PollMode.FOREGROUND_ONLY -> foreground
            PollMode.ALWAYS -> true
        }
    }

    fun shutdown() {
        stateJob?.cancel()
        pollJob?.cancel()
        eventsJob?.cancel()
    }

    private fun canCall(): Boolean = storage.config != null && storage.status == WebhookStatus.ACTIVE

    private fun setStatus(newStatus: WebhookStatus) {
        if (storage.status == newStatus) return
        storage.status = newStatus
        onStatusChanged(newStatus)
    }

    /** Stops every call after a 401 or 404. */
    private fun stopAll(newStatus: WebhookStatus) {
        setStatus(newStatus)
        pendingState = null
        pendingCause = null
        waitingForRetry = false
        stateJob?.cancel()
        eventsJob?.cancel()
        eventsJob = null
        eventsWaitingForRetry = false
        updatePolling()
    }

    /** Sends the queued events one by one, oldest first; a failure waits and retries the same one. */
    private fun flushEvents() {
        if (!canCall() || eventsJob?.isActive == true || storage.eventQueue.isEmpty()) return
        eventsJob = scope.launch {
            var attempt = 0
            while (isActive) {
                val config = storage.config ?: break
                if (storage.status != WebhookStatus.ACTIVE) break
                val head = storage.eventQueue.firstOrNull() ?: break
                val entry = runCatching { JSONObject(head) }.getOrNull()
                if (entry == null) {
                    dropHead(head)
                    continue
                }
                val event = entry.optString("event")
                if (!config.sends(event)) {
                    dropHead(head)
                    continue
                }
                val request = WebhookProtocol.eventRequest(
                    config, event, entry.optJSONObject("fields") ?: JSONObject(), meta(entry.optString("at").ifEmpty { null })
                )
                eventsWaitingForRetry = false
                when (val outcome = withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }) {
                    is WebhookOutcome.Ok -> {
                        info("Event $event sent")
                        dropHead(head)
                        attempt = 0
                        continue
                    }
                    is WebhookOutcome.AppBug -> {
                        error("Event $event rejected as a bug in the app: HTTP ${outcome.status} ${outcome.code ?: ""} ${outcome.message ?: ""}".trim())
                        dropHead(head)
                        attempt = 0
                        continue
                    }
                    WebhookOutcome.Unauthorized -> {
                        warn("Site answered 401 to $event: the person must scan their link again; stopping all calls")
                        eventsJob = null
                        stopAll(WebhookStatus.UNAUTHORIZED)
                        return@launch
                    }
                    WebhookOutcome.NotFound -> {
                        warn("Site answered 404 to $event: webhooks are off; stopping all calls until a new link")
                        eventsJob = null
                        stopAll(WebhookStatus.NOT_FOUND)
                        return@launch
                    }
                    is WebhookOutcome.TooMany -> {
                        val wait = maxOf(retryDelayMs(attempt), (outcome.retryAfterSeconds ?: 0) * 1000)
                        warn("Site answered 429 to $event; retrying in ${wait / 1000} s")
                        eventsWaitingForRetry = true
                        delay(wait)
                    }
                    is WebhookOutcome.Retry -> {
                        val wait = retryDelayMs(attempt)
                        warn("Event $event not sent (${outcome.reason}); retrying in ${wait / 1000} s")
                        eventsWaitingForRetry = true
                        delay(wait)
                    }
                }
                attempt++
            }
            eventsJob = null
        }
    }

    private fun dropHead(head: String) {
        val queue = storage.eventQueue.toMutableList()
        if (queue.firstOrNull() == head) queue.removeAt(0) else queue.remove(head)
        storage.eventQueue = queue
    }

    /**
     * Sends [enabled], replacing any send still waiting: only the latest state matters, so a switch
     * flipped several times while offline ends in one request with the final state (and that change's [cause]).
     * [at] is when the state came about: by default the last real change ([WebhookStorage.stateChangedAt]), so an app
     * start, a new link or a retry repeats the state with its old time and never looks newer than a later site change.
     */
    private fun sendState(enabled: Boolean, cause: String? = null, at: String? = storage.stateChangedAt ?: clock()) {
        if (!canCall()) return
        pendingState = enabled
        pendingCause = cause
        pendingAt = at
        stateJob?.cancel()
        stateJob = scope.launch {
            var attempt = 0
            while (isActive) {
                val config = storage.config ?: return@launch
                if (storage.status != WebhookStatus.ACTIVE) return@launch
                val request = WebhookProtocol.stateRequest(config, enabled, meta(at), cause)
                if (request == null) {
                    // The site listed neither calls_paused/calls_resumed nor state for this change.
                    pendingState = null
                    pendingCause = null
                    return@launch
                }
                waitingForRetry = false
                val outcome = withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }
                when (outcome) {
                    is WebhookOutcome.Ok -> {
                        info("State sent (enabled=$enabled${cause?.let { ", cause=$it" } ?: ""})")
                        pendingState = null
                        pendingCause = null
                        return@launch
                    }
                    is WebhookOutcome.AppBug -> {
                        error("State rejected as a bug in the app: HTTP ${outcome.status} ${outcome.code ?: ""} ${outcome.message ?: ""}".trim())
                        pendingState = null
                        pendingCause = null
                        return@launch
                    }
                    WebhookOutcome.Unauthorized -> {
                        warn("Site answered 401 to state: the person must scan their link again; stopping all calls")
                        stopAll(WebhookStatus.UNAUTHORIZED)
                        return@launch
                    }
                    WebhookOutcome.NotFound -> {
                        warn("Site answered 404 to state: webhooks are off; stopping all calls until a new link")
                        stopAll(WebhookStatus.NOT_FOUND)
                        return@launch
                    }
                    is WebhookOutcome.TooMany -> {
                        val wait = maxOf(retryDelayMs(attempt), (outcome.retryAfterSeconds ?: 0) * 1000)
                        warn("Site answered 429 to state; retrying in ${wait / 1000} s")
                        waitingForRetry = true
                        delay(wait)
                    }
                    is WebhookOutcome.Retry -> {
                        val wait = retryDelayMs(attempt)
                        warn("State not sent (${outcome.reason}); retrying in ${wait / 1000} s")
                        waitingForRetry = true
                        delay(wait)
                    }
                }
                attempt++
            }
        }
    }

    private fun updatePolling() {
        if (!shouldPoll()) {
            if (pollJob != null) info("Polling stopped")
            pollJob?.cancel()
            pollJob = null
            return
        }
        if (pollJob?.isActive == true) return
        info("Polling started")
        pollJob = scope.launch {
            while (isActive && shouldPoll()) {
                val config = storage.config ?: return@launch
                lastPollStartedMs = nowMs()
                val acks = storage.pendingAcks
                val request = if (config.events == null && acks.isEmpty()) {
                    WebhookProtocol.pollRequest(config, storage.deviceId)
                } else {
                    WebhookProtocol.pollRequest(config, storage.deviceId, acks, meta())
                }
                val outcome = withContext(ioDispatcher) { WebhookProtocol.call(transport, request) }
                var wait = config.pollingIntervalSeconds * 1000L
                when (outcome) {
                    is WebhookOutcome.Ok -> handlePollAnswer(outcome, acks)
                    is WebhookOutcome.AppBug -> {
                        // The poll body never changes, so resending it would fail the same way.
                        error("Poll rejected as a bug in the app: HTTP ${outcome.status} ${outcome.code ?: ""} ${outcome.message ?: ""}; polling stopped until the next app start or link".trim())
                        pollJob = null
                        return@launch
                    }
                    WebhookOutcome.Unauthorized -> {
                        warn("Site answered 401 to poll: the person must scan their link again; stopping all calls")
                        pollJob = null
                        stopAll(WebhookStatus.UNAUTHORIZED)
                        return@launch
                    }
                    WebhookOutcome.NotFound -> {
                        warn("Site answered 404 to poll: webhooks are off; stopping all calls until a new link")
                        pollJob = null
                        stopAll(WebhookStatus.NOT_FOUND)
                        return@launch
                    }
                    is WebhookOutcome.TooMany -> {
                        wait = maxOf(wait, (outcome.retryAfterSeconds ?: 0) * 1000, retryDelayMs(1))
                        warn("Site answered 429 to poll; next poll in ${wait / 1000} s")
                    }
                    is WebhookOutcome.Retry -> warn("Poll failed (${outcome.reason}); next poll in ${wait / 1000} s")
                }
                delay(wait)
            }
        }
    }
}
