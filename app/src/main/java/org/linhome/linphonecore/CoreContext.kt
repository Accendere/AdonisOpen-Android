/*
 * Copyright (c) 2010-2020 Belledonne Communications SARL.
 * Modifications Copyright (c) 2026 Adonis Open Contributors.
 *
 * This file is part of Adonis Open (fork of linhome-android,
 * see https://www.linhome.org).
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
package org.linhome.linphonecore


import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.READ_PHONE_STATE
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.PowerManager
import android.os.Vibrator
import android.telephony.TelephonyManager
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.linhome.LinhomeApplication
import org.linhome.LinhomeApplication.Companion.corePreferences
import org.linhome.R
import org.linhome.compatibility.Compatibility
import org.linhome.customisation.Texts
import org.linhome.entities.Action
import org.linhome.linphonecore.extensions.extendedAccept
import org.linhome.linphonecore.extensions.historyEvent
import org.linhome.linphonecore.extensions.extendedAcceptSilent
import org.linhome.notifications.NotificationsManager
import org.linhome.store.DeviceStore
import org.linhome.ui.call.CallInProgressActivity
import org.linhome.ui.call.CallIncomingActivity
import org.linhome.ui.call.CallOutgoingActivity
import org.linhome.utils.DialogUtil
import org.linphone.compatibility.PhoneStateInterface
import org.linphone.core.AudioDevice
import org.linphone.core.Call
import org.linphone.core.Config
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.GlobalState
import org.linphone.core.Player
import org.linphone.core.Reason
import org.linphone.core.RegistrationState
import org.linphone.mediastream.Log
import org.linphone.mediastream.Version
import java.io.File
import java.util.Timer
import java.util.TimerTask
import kotlin.math.abs

class CoreContext(
    val context: Context,
    coreConfig: Config,
    service: CoreService? = null,
    useAutoStartDescription: Boolean = false
) {
    companion object {
        /** The call states in which a call still waits for the person (see [isWaitingForPerson]). */
        val WAITING_STATES = setOf(
            Call.State.IncomingReceived, Call.State.IncomingEarlyMedia,
            Call.State.EarlyUpdating, Call.State.EarlyUpdatedByRemote
        )
        // AudioManager's (hidden) volume change broadcast; stable since Android 4 and used widely.
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        // Its mute counterpart (also hidden), for a volume app that mutes the ring instead of lowering it.
        private const val STREAM_MUTE_CHANGED_ACTION = "android.media.STREAM_MUTE_CHANGED_ACTION"
        private const val EXTRA_STREAM_VOLUME_MUTED = "android.media.EXTRA_STREAM_VOLUME_MUTED"
        /**
         * The volumes a volume key or a volume app lowers while a call rings. Not the others: their aliases move when
         * the call's audio starts (the keypad tones' volume "goes down" a few seconds into early media).
         */
        private val SILENCING_STREAMS = setOf(AudioManager.STREAM_RING, AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_MUSIC)
        /** How long after a volume change it is looked at (Linphone's step and back are over by then). */
        private const val VOLUME_SETTLE_MS = 600L
        const val SILENT_ACCEPT_DURATION_MS = 30_000L
        /** When a door call's who_answered said nothing, it is asked once more this much later (the site keeps it 120 s). */
        const val WHO_ANSWERED_RETRY_MS = 45_000L
        /** How far back the ring check's open looks for the call it opened the door for. */
        private const val RECENT_DOOR_CALL_SECONDS = 180L
        /** After the SDK's own stopForeground (about a second after its service starts); the later ones catch slow devices. */
        val KEEP_ALIVE_CHECK_DELAYS_MS = listOf(3_000L, 10_000L, 30_000L)

        /** `[app]` keys of [holdRinging]: set while ringing is held, and the `disable_ringing` value to put back. */
        private const val RINGING_HELD = "adonis_ringing_held"
        private const val RINGING_HELD_PREVIOUS = "adonis_ringing_held_previous"
    }

    var stopped = false
    val core: Core
    private var phoneStateListener: PhoneStateInterface? = null

    val appVersion: String by lazy {
        "${org.linhome.BuildConfig.VERSION_NAME} (${org.linhome.BuildConfig.VERSION_CODE}, ${org.linhome.BuildConfig.BUILD_TYPE}, ${org.linhome.BuildConfig.GIT_HASH})"
    }

    /** The Linhome release this fork started from, for the About screen. */
    val linhomeBaseVersion: String = org.linhome.BuildConfig.LINHOME_BASE_VERSION

    val sdkVersion: String by lazy {
        val sdkVersion = context.getString(R.string.linphone_sdk_version)
        val sdkBranch = context.getString(R.string.linphone_sdk_branch)
        "$sdkVersion ($sdkBranch)"
    }


    val notificationsManager: NotificationsManager by lazy {
        NotificationsManager(context)
    }

    private var overlayX = 0f
    private var overlayY = 0f
    private var callOverlay: View? = null
    private var isVibrating = false
    private val silentlyAcceptedCallIds = HashSet<String>()
    /** Calls the person silenced with the volume-down key: they stay up, the phone stops ringing. */
    private val silencedCallIds = HashSet<String>()
    private val silentAcceptJobs = HashMap<String, Job>()
    val silentAcceptRemainingMs = MutableLiveData<Long>(0L)
    val lastCallStateMessage = HashMap<String, String>()

    /**
     * Calls that rang with the screen off. Their call screen shows over the lock screen without unlocking it, so the
     * phone is back on its lock screen when the call ends and goes dark on the lock screen's own short timeout, as if
     * the call never happened. Taking the phone over (cancelling the auto-close timer) unlocks it: [screenTakenOver].
     */
    private val screenWakingCallIds = HashSet<String>()
    private var incomingWakeLock: PowerManager.WakeLock? = null

    /** True when [call] rang with the screen off and nobody took the phone over since. */
    fun callWokeScreen(call: Call?): Boolean = call?.callLog?.callId?.let { screenWakingCallIds.contains(it) } == true

    /** The user showed interest in the phone during [call]: leave it on (and unlocked) when the call ends. */
    fun screenTakenOver(call: Call) {
        call.callLog?.callId?.let { if (screenWakingCallIds.remove(it)) Log.i("[Context] Phone taken over during call [$it], it stays on") }
    }

    private fun releaseIncomingWakeLock() {
        incomingWakeLock?.let { if (it.isHeld) it.release() }
        incomingWakeLock = null
    }

    /** Narrates incoming calls as webhook events, to the calling door's site only (only what it listed leaves the phone). */
    val callReporter = org.linhome.webhooks.CallReporter({ site, event, fields, at -> org.linhome.webhooks.Webhooks.sendCallEvent(site, event, fields, at) })
    /** The registration is the phone's, not a site's: every site hears it. */
    private val registrationReporter = org.linhome.webhooks.RegistrationReporter({ event, fields, at -> org.linhome.webhooks.Webhooks.sendToAll(event, fields, at) })

    /** Calls this phone hung up or declined itself, so `call_ended` can say `by: local`. */
    private val localHangups = HashSet<String>()

    /** Whether a call rings, asking a paused site first (see IncomingGate). */
    private val incomingGate by lazy {
        org.linhome.sites.IncomingGate(
            org.linhome.sites.Sites.registry,
            mainEnabled = { corePreferences.appEnabled },
            canAsk = { org.linhome.webhooks.Webhooks.canAskBeforeDeclining(it) },
            ask = { org.linhome.webhooks.Webhooks.askBeforeDeclining(it) }
        )
    }

    /** Calls (by call id) held while their door's paused site is asked: nothing rings, shows or vibrates yet. */
    private val heldCalls = HashSet<String>()

    /** Held calls that ended before they were decided (the door gave up, another phone answered): no notification. */
    private val endedWhileHeld = HashSet<String>()

    /** Whether [call] waits for its site's answer (NotificationsManager shows nothing for it yet). */
    fun isHeldForDecision(call: Call): Boolean = call.callLog?.callId?.let { it in heldCalls } == true

    /** Whether [call] was held and ended undecided: it never rang here, so no missed/elsewhere notification. Once. */
    fun consumeEndedWhileHeld(call: Call): Boolean = call.callLog?.callId?.let { endedWhileHeld.remove(it) } == true

    /** Who answered a call this phone saw answered elsewhere: the site's answer, per call id, while it is awaited. */
    val answeredByLookups = HashMap<String, kotlinx.coroutines.Deferred<org.linhome.webhooks.WhoAnswered?>>()

    fun markLocalHangup(call: Call) {
        call.callLog?.callId?.let { localHangups.add(it) }
    }

    /** The configured device name for the caller, else the caller's SIP user. */
    fun doorNameFor(call: Call): String? =
        DeviceStore.findDeviceByAddress(call.remoteAddress)?.name ?: call.remoteAddress?.username

    /** The site of the door calling in [call] (its configured device's address), or null: a phone number, an unknown caller, a door added by hand. */
    fun siteIdFor(call: Call): String? {
        val device = DeviceStore.findDeviceByAddress(call.remoteAddress) ?: return null
        return org.linhome.webhooks.Webhooks.siteForDoor(device.address)?.id
    }

    /** Reports an action button press (before or during the call). */
    fun reportDoorAction(call: Call, action: Action) {
        call.callLog?.let { log ->
            val event = log.historyEvent()
            event.actionIcons = event.actionIcons + (action.iconName() ?: "icons/door")
            if (action.opensDoor()) event.openedHere = true
            event.persist()
        }
        callReporter.onDoorAction(
            call.callLog?.callId, action.type, action.code,
            early = isCallSilentlyAccepted(call), sent = action.code != null, site = siteIdFor(call)
        )
    }

    private fun outcomeOf(call: Call, state: Call.State): org.linhome.webhooks.CallOutcome {
        if (state == Call.State.Error) return org.linhome.webhooks.CallOutcome.FAILED
        return when (call.callLog?.status) {
            Call.Status.Success -> org.linhome.webhooks.CallOutcome.ANSWERED
            Call.Status.Declined -> org.linhome.webhooks.CallOutcome.DECLINED
            Call.Status.AcceptedElsewhere -> org.linhome.webhooks.CallOutcome.ANSWERED_ELSEWHERE
            Call.Status.DeclinedElsewhere -> org.linhome.webhooks.CallOutcome.DECLINED_ELSEWHERE
            Call.Status.Missed, Call.Status.Aborted, Call.Status.EarlyAborted -> org.linhome.webhooks.CallOutcome.MISSED
            else -> org.linhome.webhooks.CallOutcome.MISSED
        }
    }

    /** Keeps how the call ended with its history entry (the gallery and History show it); any call, narrated or not. */
    private fun recordCallResult(call: Call, state: Call.State) {
        val log = call.callLog ?: return
        if (log.callId == null) return
        val outcome = outcomeOf(call, state).let {
            if (it == org.linhome.webhooks.CallOutcome.ANSWERED && isCallSilentlyAccepted(call)) org.linhome.webhooks.CallOutcome.PREVIEWED else it
        }
        val event = log.historyEvent()
        event.result = outcome.wireName
        event.persist()
    }

    /**
     * The site said who answered [callId] elsewhere, or who opened the door: kept with its history entry. A name
     * already kept stays (a later answer never replaces it).
     */
    private fun recordAnsweredBy(callId: String, who: org.linhome.webhooks.WhoAnswered?) {
        if (who == null || who.name.isBlank()) return
        val name = who.name.trim().take(80)
        org.linhome.store.HistoryEventStore.findHistoryEventByCallId(callId)?.let { event ->
            when {
                who.openedDoor && event.doorOpenedBy == null -> event.doorOpenedBy = name
                !who.openedDoor && event.answeredBy == null -> event.answeredBy = name
                else -> return
            }
            event.persist()
        }
    }

    /** Asks [site] who answered (or opened the door during) [callId]; [openedOnly]: only an opening counts. */
    private suspend fun askWhoAnswered(site: String?, callId: String, door: String?, openedOnly: Boolean): org.linhome.webhooks.WhoAnswered? =
        runCatching { org.linhome.webhooks.Webhooks.whoAnswered(site, callId, door) }.getOrNull()
            ?.takeIf { !openedOnly || it.openedDoor }

    /**
     * Asks once more, [WHO_ANSWERED_RETRY_MS] later, when the first answer said nothing: the site may only know once
     * the ring is over (it keeps who answered or opened for about two minutes). For the history only, best effort.
     */
    private fun askWhoAnsweredAgainLater(site: String?, callId: String, door: String?, openedOnly: Boolean) {
        coroutineScope.launch {
            delay(WHO_ANSWERED_RETRY_MS)
            recordAnsweredBy(callId, askWhoAnswered(site, callId, door, openedOnly))
        }
    }

    /** End of a narrated call: asks the site who answered when it was answered elsewhere, then reports. */
    private fun reportCallEnded(call: Call, state: Call.State) {
        val id = call.callLog?.callId ?: return
        if (!callReporter.isTracking(id)) return
        val outcome = outcomeOf(call, state)
        val byLocal = localHangups.remove(id)
        if (outcome == org.linhome.webhooks.CallOutcome.DECLINED && byLocal) callReporter.onDeclined(id)
        val known: Boolean? = when (outcome) {
            org.linhome.webhooks.CallOutcome.ANSWERED, org.linhome.webhooks.CallOutcome.FAILED -> byLocal.takeIf { it } ?: false
            org.linhome.webhooks.CallOutcome.DECLINED -> true
            org.linhome.webhooks.CallOutcome.MISSED, org.linhome.webhooks.CallOutcome.ANSWERED_ELSEWHERE,
            org.linhome.webhooks.CallOutcome.DECLINED_ELSEWHERE -> false
            else -> null
        }
        val site = callReporter.siteOf(id)
        val doorCall = siteIdFor(call) != null
        // A door call that ended missed may have been ended by someone opening the door from Adonis (HA's trincar
        // button, another phone): nobody was connected, so it is not answered elsewhere, but the site knows who.
        val missedDoorCall = outcome == org.linhome.webhooks.CallOutcome.MISSED && doorCall
        // Turned down here (declined, or refused: paused or busy) or only previewed: the door may have gone on
        // ringing elsewhere, and someone answered or opened it. For the history only: the summary doesn't wait.
        val previewed = outcome == org.linhome.webhooks.CallOutcome.ANSWERED && isCallSilentlyAccepted(call)
        val leftDoorCall = doorCall && (outcome == org.linhome.webhooks.CallOutcome.DECLINED || previewed)
        val asks = org.linhome.webhooks.Webhooks.reportsCalls(site)
        if (asks && (outcome == org.linhome.webhooks.CallOutcome.ANSWERED_ELSEWHERE || missedDoorCall)) {
            val door = doorNameFor(call)
            // On a missed call only an opening says anything: a live "answered by" would be another call's.
            val lookup = coroutineScope.async { askWhoAnswered(site, id, door, openedOnly = missedDoorCall) }
            answeredByLookups[id] = lookup
            coroutineScope.launch {
                val who = runCatching { lookup.await() }.getOrNull()
                recordAnsweredBy(id, who)
                callReporter.onEnded(id, outcome, known, who?.takeIf { !it.openedDoor }?.name, who?.takeIf { it.openedDoor }?.name)
                if (who == null) askWhoAnsweredAgainLater(site, id, door, openedOnly = missedDoorCall)
                delay(30_000)
                answeredByLookups.remove(id)
            }
        } else {
            callReporter.onEnded(id, outcome, known)
            if (asks && leftDoorCall) {
                val door = doorNameFor(call)
                // Previewed: this phone took the call (silently), so a live "answered by" would be this phone's user.
                val openedOnly = previewed
                coroutineScope.launch {
                    val who = askWhoAnswered(site, id, door, openedOnly)
                    recordAnsweredBy(id, who)
                    if (who == null) askWhoAnsweredAgainLater(site, id, door, openedOnly)
                }
            }
        }
    }

    /**
     * This phone opened [siteId]'s ringing door from the ring check (`ring_open`, no call here): the latest call
     * from that site's doors in the last few minutes (refused while paused, most of the time) reads "opened by you".
     */
    fun markRecentDoorCallOpenedHere(siteId: String?) {
        if (siteId == null) return
        val since = System.currentTimeMillis() / 1000L - RECENT_DOOR_CALL_SECONDS
        core.callLogs
            .filter { log ->
                log.dir == Call.Dir.Incoming && log.callId != null && log.startDate >= since &&
                    DeviceStore.findDeviceByAddress(log.remoteAddress)?.let { org.linhome.webhooks.Webhooks.siteForDoor(it.address)?.id } == siteId
            }
            .maxByOrNull { it.startDate }
            ?.let { log ->
                val event = log.historyEvent()
                if (!event.openedHere) {
                    event.openedHere = true
                    event.persist()
                }
            }
    }

    val coroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /**
     * Stops the ringtone and the vibration of an incoming call without answering or declining it, as the
     * volume-down key does for a phone call. The call keeps ringing at the door and on other phones.
     */
    fun silenceRinging(call: Call) {
        call.callLog?.callId?.let { silencedCallIds.add(it) }
        Log.i("[Context] Incoming call silenced (volume key)")
        core.stopRinging()
        if (org.linphone.core.tools.AndroidPlatformHelper.isReady()) {
            org.linphone.core.tools.AndroidPlatformHelper.instance().stopRinging()
        }
        if (isVibrating) {
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator.cancel()
            isVibrating = false
        }
    }

    /** A call still waiting for the person: ringing, early media (the door's preview) or silently accepted. */
    fun isWaitingForPerson(call: Call): Boolean =
        call.state in WAITING_STATES || isCallSilentlyAccepted(call)

    /**
     * Volume down while a door call rings and its screen does not get the key: a heads-up notification, the lock
     * screen, or a volume app that takes the keys itself (Volume Panel Pro and the like, through an accessibility
     * service, which comes before any app). Seen as what the key then does to the sound: the ring, notification or
     * media volume going down, one of them muted, or the phone switched to vibrate or silent. The ringing stops, as
     * with the key on the call screen (which takes the key itself), and a volume or mute goes back as it was.
     *
     * Linphone itself moves the ring volume one step and back when it starts ringing (a workaround in
     * MediastreamerAndroidContext, ~50 ms apart), which is not a person: a volume counts as lowered only when, once
     * settled, it is below the value it had before the call rang.
     */
    private val ringVolumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context, intent: Intent) {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            when (intent.action) {
                VOLUME_CHANGED_ACTION -> {
                    if (stream !in SILENCING_STREAMS) return
                    // Look once the volume has settled: Android merges broadcasts that come close together, so
                    // their before and after values can't be trusted (Linphone's step up is often never seen).
                    volumeChecks.remove(stream)?.cancel()
                    volumeChecks[stream] = coroutineScope.launch {
                        kotlinx.coroutines.delay(VOLUME_SETTLE_MS)
                        volumeChecks.remove(stream)
                        val now = audio.getStreamVolume(stream)
                        val known = knownVolumes[stream]
                        if (known != null && now < known && ringingCall() != null) {
                            silenceRingingCall("volume $known > $now (stream $stream)") { audio.setStreamVolume(stream, known, 0) }
                        } else {
                            knownVolumes[stream] = now
                        }
                    }
                }
                STREAM_MUTE_CHANGED_ACTION -> {
                    if (stream !in SILENCING_STREAMS || !intent.getBooleanExtra(EXTRA_STREAM_VOLUME_MUTED, false)) return
                    silenceRingingCall("stream $stream muted") { audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) }
                }
                AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                    val mode = intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, AudioManager.RINGER_MODE_NORMAL)
                    if (mode == AudioManager.RINGER_MODE_NORMAL) return
                    silenceRingingCall("ringer mode $mode", null) // The person's own choice of vibrate or silent stays.
                }
            }
        }
    }
    /** Each volume as last seen settled (see [ringVolumeReceiver]); a call that rings doesn't change them. */
    private val knownVolumes = HashMap<Int, Int>()
    /** The pending look at each volume after a change. */
    private val volumeChecks = HashMap<Int, kotlinx.coroutines.Job>()

    /** The door call still ringing and not silenced yet, if any. */
    private fun ringingCall(): Call? =
        core.calls.firstOrNull { isWaitingForPerson(it) && it.callLog?.callId !in silencedCallIds }

    private fun silenceRingingCall(why: String, restore: (() -> Unit)?) {
        val ringing = ringingCall() ?: return
        Log.i("[Context] $why while a door call rings: silencing it")
        silenceRinging(ringing)
        // Put back what the key changed, unless it took the phone to vibrate or silent: that choice stays.
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (restore != null && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            runCatching { restore() }.onFailure { Log.w("[Context] Could not put the volume back: ${it.message}") }
        }
    }
    private var ringVolumeReceiverRegistered = false

    fun markCallSilentlyAccepted(call: Call) {
        val id = call.callLog?.callId ?: return
        silentlyAcceptedCallIds.add(id)
        callReporter.onPreview(id)
        if (isVibrating) {
            Log.i("[Context] Stopping vibration on silent accept")
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator.cancel()
            isVibrating = false
        }
        startOrResetSilentAcceptTimer(call)
    }

    fun startOrResetSilentAcceptTimer(call: Call) {
        val id = call.callLog?.callId ?: return
        silentAcceptJobs[id]?.cancel()

        if (!LinhomeApplication.corePreferences.silentAcceptTimerEnabled) {
            silentAcceptRemainingMs.postValue(0L)
            return
        }

        val durationMs = (LinhomeApplication.corePreferences.silentAcceptTimerSeconds * 1000L).coerceAtLeast(1000L)
        val deadline = System.currentTimeMillis() + durationMs
        silentAcceptRemainingMs.postValue(durationMs)
        silentAcceptJobs[id] = coroutineScope.launch {
            while (System.currentTimeMillis() < deadline) {
                if (!silentlyAcceptedCallIds.contains(id)) {
                    silentAcceptRemainingMs.value = 0L
                    return@launch
                }
                val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                silentAcceptRemainingMs.value = remaining
                delay(100)
            }
            silentAcceptRemainingMs.value = 0L
            if (silentlyAcceptedCallIds.contains(id) &&
                call.state != Call.State.End &&
                call.state != Call.State.Released &&
                call.state != Call.State.Error
            ) {
                Log.i("[Context] Auto-closing silently accepted call [$id] after timeout")
                markLocalHangup(call)
                call.terminate()
            }
        }
    }

    fun cancelSilentAcceptTimer(call: Call) {
        val id = call.callLog?.callId ?: return
        silentAcceptJobs.remove(id)?.cancel()
        silentAcceptRemainingMs.postValue(0L)
    }

    fun isCallSilentlyAccepted(call: Call): Boolean {
        val id = call.callLog?.callId ?: return false
        return silentlyAcceptedCallIds.contains(id)
    }

    fun clearSilentlyAccepted(call: Call) {
        call.callLog?.callId?.let { id ->
            silentlyAcceptedCallIds.remove(id)
            silentAcceptJobs.remove(id)?.cancel()
            silentAcceptRemainingMs.postValue(0L)
        }
    }

    fun executeActionForCall(call: Call, action: Action) {
        reportDoorAction(call, action)
        val device = DeviceStore.findDeviceByAddress(call.remoteAddress)
        val actionMethodType = device?.actionsMethodType ?: corePreferences.defaultActionsMethodType
        Log.i("[Context] Sending action DTMF/message: ${action.code} via $actionMethodType")
        when (actionMethodType) {
            "method_dtmf_sip_info" -> {
                core.useRfc2833ForDtmf = false
                core.useInfoForDtmf = true
                action.code?.let {
                    call.sendDtmfs(it)
                    DialogUtil.toast("action_sent", oneArg = action.actionText())
                }
            }
            "method_dtmf_rfc_4733" -> {
                core.useInfoForDtmf = false
                core.useRfc2833ForDtmf = true
                action.code?.let {
                    call.sendDtmfs(it)
                    DialogUtil.toast("action_sent", oneArg = action.actionText())
                }
            }
            "method_sip_message" -> {
                val params = core.createDefaultChatRoomParams()
                params.isGroupEnabled = false
                params.isEncryptionEnabled = false
                var chatRoom = core.searchChatRoom(params, call.remoteAddress, call.remoteAddress, arrayOf(call.remoteAddress!!))
                if (chatRoom == null) {
                    chatRoom = core.createChatRoom(params, call.remoteAddress, arrayOf(call.remoteAddress!!))
                }
                val message = chatRoom?.createMessageFromUtf8(action.code)
                message?.send()
                DialogUtil.toast("action_sent", oneArg = action.actionText())
            }
        }
    }

    fun triggerDoorActionFromNotification(call: Call) {
        val device = DeviceStore.findDeviceByAddress(call.remoteAddress)
        val action = device?.actions?.firstOrNull() ?: corePreferences.defaultAction1 ?: Action("action_open_door", "#")
        if (call.state == Call.State.IncomingReceived ||
            call.state == Call.State.IncomingEarlyMedia ||
            call.state == Call.State.EarlyUpdating ||
            call.state == Call.State.EarlyUpdatedByRemote
        ) {
            Log.i("[Context] Notification Open Door clicked before answer; silently accepting and sending ${action.code}")
            call.extendedAcceptSilent()
            coroutineScope.launch {
                var waited = 0
                while (waited < 4000 && call.state != Call.State.StreamsRunning && call.state != Call.State.End && call.state != Call.State.Released) {
                    delay(100)
                    waited += 100
                }
                if (call.state == Call.State.StreamsRunning || call.state == Call.State.Connected) {
                    delay(150)
                    executeActionForCall(call, action)
                }
            }
        } else {
            if (isCallSilentlyAccepted(call)) {
                startOrResetSilentAcceptTimer(call)
            }
            executeActionForCall(call, action)
        }
    }

    fun extractAnsweredElsewhereBannerText(call: Call): String? {
        val id = call.callLog?.callId
        val status = call.callLog?.status
        val reason = call.reason
        val rawMsg = (id?.let { lastCallStateMessage[it] } ?: call.errorInfo?.phrase ?: "").trim()
        val isAnsweredElsewhere = reason?.name?.contains("AnsweredElsewhere", ignoreCase = true) == true ||
                status == Call.Status.AcceptedElsewhere ||
                rawMsg.contains("completed elsewhere", ignoreCase = true) ||
                rawMsg.contains("answered elsewhere", ignoreCase = true)
        val isDeclinedElsewhere = status == Call.Status.DeclinedElsewhere
        if (!isAnsweredElsewhere && !isDeclinedElsewhere) {
            return null
        }
        if (isDeclinedElsewhere) {
            return Texts.get("call_declined_elsewhere_banner")
        }
        val customWho = call.remoteParams?.getCustomHeader("Answered-By")
            ?: call.remoteParams?.getCustomHeader("X-Answered-By")
            ?: run {
                val regex = Regex("(?:answered|taken|completed)\\s+by\\s+([\\w\\s.@+-]+)", RegexOption.IGNORE_CASE)
                regex.find(rawMsg)?.groupValues?.getOrNull(1)?.trim()
            }
        return if (!customWho.isNullOrBlank()) {
            Texts.get("call_answered_elsewhere_by_banner", customWho)
        } else {
            Texts.get("call_answered_elsewhere_banner")
        }
    }


    fun gsmCallActive() : Boolean {
        return phoneStateListener?.isInCall() == true
    }

    private val listener: CoreListenerStub = object : CoreListenerStub() {

        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: org.linphone.core.Account,
            state: RegistrationState,
            message: String
        ) {
            when (state) {
                RegistrationState.Failed -> registrationReporter.onFailed(message.ifBlank { null })
                RegistrationState.Ok -> registrationReporter.onOk()
                else -> {}
            }
            if (account.params?.idkey != org.linhome.entities.LinhomeAccount.PUSH_GW_ID_KEY) {
                RegistrationMonitor.onStateChanged(state, message.ifBlank { account.errorInfo?.phrase })
                if (state == RegistrationState.Ok) {
                    runCatching { LinhomeDeviceCleanup.onRegistered(core, account) }
                        .onFailure { Log.e("[Context] Device cleanup failed: ${it.message}") }
                }
            }
        }

        override fun onPushNotificationReceived(core: Core, payload: String?) {
            org.linphone.core.tools.Log.i("[Context] Push notification received: $payload")
        }

        override fun onGlobalStateChanged(core: Core, state: GlobalState, message: String) {
            Log.i("[Context] Global state changed [$state]")
            if (state == GlobalState.On) {
                Log.d("[Context] Configuration is \n : ${core.config.dump()}")
                reAssertKeepAliveForegroundServiceAfterStartup()
            }
        }

        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State,
            message: String
        ) {
            Log.i("[Context] Call state changed [$state] ($message)")
            if (message.isNotBlank()) {
                call.callLog?.callId?.let { lastCallStateMessage[it] = message }
            }
            if (state == Call.State.IncomingReceived) {
                onIncomingCall(core, call)
            } else if (state == Call.State.OutgoingInit || state == Call.State.OutgoingProgress) {
                onOutgoingStarted(call)
            } else if (state == Call.State.Connected) {
                // The keep-alive service runs as special use; the call needs the phone call + microphone (+ camera)
                // types, or Android silences the microphone as soon as the app leaves the screen. The SDK would
                // switch it, but it skips that because it still believes its own foreground start is active.
                if (corePreferences.keepServiceAlive && notificationsManager.service != null &&
                    Compatibility.hasPermission(context, POST_NOTIFICATIONS)) {
                    Log.i("[Context] Call connected, switching the foreground service to the call types")
                    notificationsManager.startForeground()
                }
                if (isVibrating) {
                    Log.i("[Context] Stopping vibration")
                    val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                    vibrator.cancel()
                    isVibrating = false
                }

                if (!isCallSilentlyAccepted(call)) {
                    call.callLog?.callId?.let { callReporter.onAnswered(it) }
                    onCallStarted(call)
                } else {
                    Log.i("[Context] Call is silently accepted for pre-answer action, staying in incoming view")
                }
            } else if (state == Call.State.End || state == Call.State.Error || state == Call.State.Released) {
                val quiet = state != Call.State.Released && onQuietlyDeclinedEnded(core, call)
                if (state != Call.State.Released && isHeldForDecision(call)) {
                    call.callLog?.callId?.let { endedWhileHeld += it }
                    Log.i("[Context] A call held for its site's answer ended before it was decided")
                }
                if (state != Call.State.Released && !quiet) {
                    recordCallResult(call, state)
                    reportCallEnded(call, state)
                }
                clearSilentlyAccepted(call)
                call.callLog?.callId?.let { silencedCallIds.remove(it) }
                call.callLog?.callId?.let { id ->
                    if (screenWakingCallIds.remove(id)) Log.i("[Context] Call [$id] woke the screen: back to the lock screen")
                }
                if (core.callsNb == 0) {
                    if (isVibrating) {
                        Log.i("[Context] Stopping vibration")
                        val vibrator =
                            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                        vibrator.cancel()
                        isVibrating = false
                    }

                    removeCallOverlay()
                    // Don't hold the screen on past the call (the lock screen's own timeout turns it off).
                    releaseIncomingWakeLock()
                    // End/Error, not Released: Released only comes once the Call object is freed, which can be much later.
                    if (state != Call.State.Released) {
                        // Settings a site pushed during the call.
                        org.linhome.webhooks.PollMessages.resumeSoon(context)
                        // Back from the call types to special use (no call = no microphone or camera type).
                        if (corePreferences.keepServiceAlive && notificationsManager.service != null &&
                            Compatibility.hasPermission(context, POST_NOTIFICATIONS)) {
                            notificationsManager.startForeground()
                        }
                        ensureKeepAliveForeground("call ended")
                    }
                }
            }
            if (state == Call.State.Error && call.callLog?.dir == Call.Dir.Outgoing) {
                // Read now: the call's error info may be gone once the dialog shows.
                val failure = OutgoingCallFailure.of(call.errorInfo?.protocolCode ?: 0, call.reason?.name)
                Log.w("[Context] Outgoing call failed: code ${call.errorInfo?.protocolCode}, reason ${call.reason}, shown as $failure")
                GlobalScope.launch(context = Dispatchers.Main) {
                    delay(250)
                    DialogUtil.error(failure.textKey)
                }
            }
        }
    }

    /**
     * An incoming call: rings, is declined, or, when the phone would refuse it and its door's site can be asked, is
     * held (no ringing, notification, screen or vibration) while that site is polled once, then decided again.
     */
    private fun onIncomingCall(core: Core, call: Call) {
        val door = DeviceStore.findDeviceByAddress(call.remoteAddress)
        if (org.linhome.store.DisabledDoors.isDisabled(door)) {
            // Calls from this door are off on this phone (the door's info screen): busy at once, before anything
            // rings or shows, and nothing for the site or History (see onQuietlyDeclinedEnded).
            Log.i("[Context] Calls from door ${door?.name} are off on this phone: declining quietly")
            call.callLog?.callId?.let { quietlyDeclined += it }
            call.decline(Reason.Busy)
            return
        }
        val doorSite = DeviceStore.findDeviceByAddress(call.remoteAddress)?.let { org.linhome.webhooks.Webhooks.siteForDoor(it.address) }
        val callId = call.callLog?.callId
        // Before anything (the notification's full-screen intent) can turn the screen on.
        if (callId != null && !(context.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive) {
            screenWakingCallIds += callId
            Log.i("[Context] Call [$callId] rings with the screen off")
        }
        when (val look = incomingGate.firstLook(doorSite)) {
            is org.linhome.sites.IncomingGate.FirstLook.Decided -> onIncomingDecided(core, call, look.decision, doorSite?.id, held = false)
            is org.linhome.sites.IncomingGate.FirstLook.AskSite -> {
                if (callId == null) {
                    onIncomingDecided(core, call, look.decisionNow, look.site.id, held = false)
                    return
                }
                Log.i("[Context] Calls are paused for site ${look.site.id}: asking it before declining")
                heldCalls += callId
                holdRinging(core)
                coroutineScope.launch {
                    val (decision, answered) = try {
                        incomingGate.decideAfterAsking(look.site)
                    } finally {
                        heldCalls -= callId
                        if (heldCalls.isEmpty()) releaseRinging(core)
                    }
                    val siteId = org.linhome.sites.Sites.registry.bySlot(look.site.slot)?.id ?: look.site.id
                    if (call.state != Call.State.IncomingReceived && call.state != Call.State.IncomingEarlyMedia) {
                        Log.i("[Context] Site $siteId ${if (answered) "answered" else "didn't answer"}, but the call is over (${call.state})")
                        return@launch
                    }
                    Log.i("[Context] Site $siteId ${if (answered) "answered" else "didn't answer in time"}: $decision")
                    onIncomingDecided(core, call, decision, siteId, held = true)
                }
            }
        }
    }

    /** Calls (by call id) turned down because their door is off on this phone (DisabledDoors). */
    private val quietlyDeclined = mutableSetOf<String>()

    /**
     * A quietly declined call ended: its call log goes (no History entry, no unread count), with no result kept and
     * no report to the site. False for any other call.
     */
    private fun onQuietlyDeclinedEnded(core: Core, call: Call): Boolean {
        val log = call.callLog ?: return false
        if (log.callId == null || !quietlyDeclined.remove(log.callId)) return false
        coroutineScope.launch(Dispatchers.Main) { core.removeCallLog(log) }
        return true
    }

    /** [decision] for [call] from [siteId]'s door; [held] when it was held while its site was asked. */
    private fun onIncomingDecided(core: Core, call: Call, decision: org.linhome.sites.IncomingDecision, siteId: String?, held: Boolean) {
        val callId = call.callLog?.callId
        if (decision == org.linhome.sites.IncomingDecision.REFUSE_PAUSED) {
            Log.i("[Context] Calls are paused (main switch, or every site), declining incoming call")
            callId?.let { callReporter.onIncoming(it, doorNameFor(call), call.remoteAddress?.asStringUriOnly(), org.linhome.webhooks.CallOutcome.REFUSED_PAUSED, site = siteId) }
            call.decline(Reason.TemporarilyUnavailable)
            return
        }
        if (decision == org.linhome.sites.IncomingDecision.REFUSE_SITE_PAUSED) {
            // This site's door calls are refused here, before ringing, as busy (486), and the site hears
            // call_ringing refused "paused" + call_summary. The phone stays registered (for the other sites, and so
            // that this site can switch it back on).
            Log.i("[Context] Calls are paused at site $siteId, declining its door's incoming call")
            callId?.let { callReporter.onIncoming(it, doorNameFor(call), call.remoteAddress?.asStringUriOnly(), org.linhome.webhooks.CallOutcome.REFUSED_PAUSED, site = siteId) }
            call.decline(Reason.Busy)
            return
        }

        if (core.callsNb > 1) {
            callId?.let { callReporter.onIncoming(it, doorNameFor(call), call.remoteAddress?.asStringUriOnly(), org.linhome.webhooks.CallOutcome.REFUSED_BUSY, site = siteId) }
            call.decline(Reason.Busy)
            return
        }

        callId?.let { callReporter.onIncoming(it, doorNameFor(call), call.remoteAddress?.asStringUriOnly(), gsmCallActive = gsmCallActive(), site = siteId) }

        if (held) {
            // What the listeners skipped while the call was held: the ringtone and the incoming-call notification.
            startRingingAfterHold(core, call)
            notificationsManager.showIncomingCall(call)
        }

        if (gsmCallActive()) {
            Log.w("[Context] Receiving a Linhome call while a GSM call is active")
        }

        if (core.callsNb == 1 && corePreferences.vibrateWhileIncomingCall) {
            val audioManager =
                context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if ((audioManager.ringerMode == AudioManager.RINGER_MODE_VIBRATE ||
                        audioManager.ringerMode == AudioManager.RINGER_MODE_NORMAL)
            ) {
                val vibrator =
                    context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (vibrator.hasVibrator()) {
                    Log.i("[Context] Starting incoming call vibration")
                    Compatibility.vibrate(vibrator)
                    isVibrating = true
                }
            }
        }

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!powerManager.isInteractive) {
            // Screen is off: acquire a wake lock to turn screen on so the notification's
            // full-screen intent will be honored by the system.
            // Do NOT call onIncomingReceived() here — on Android 16+ direct startActivity
            // from background creates an invisible activity (BAL_BLOCK) that conflicts
            // with the notification's full-screen intent launch.
            releaseIncomingWakeLock()
            @Suppress("DEPRECATION")
            val wakeLock = powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "linhome:incoming_call"
            )
            wakeLock.acquire(10000)
            incomingWakeLock = wakeLock
            Log.i("[Context] Screen was off, acquired wake lock for incoming call")
        } else if (Version.sdkStrictlyBelow(Version.API24_NOUGAT_70) || LinhomeApplication.someActivityRunning) {
            onIncomingReceived(call)
        }

        if (corePreferences.autoAnswerEnabled) {
            val autoAnswerDelay = corePreferences.autoAnswerDelay
            if (autoAnswerDelay == 0) {
                Log.w("[Context] Auto answering call immediately")
                answerCall(call)
            } else {
                val timer = Timer("Auto answer scheduler")
                Log.i("[Context] Scheduling auto answering in $autoAnswerDelay milliseconds")
                timer.schedule(object : TimerTask() {
                    override fun run() {
                        if (!isCallSilentlyAccepted(call) && (call.state == Call.State.IncomingReceived || call.state == Call.State.IncomingEarlyMedia)) {
                            Log.w("[Context] Auto answering call")
                            answerCall(call)
                        }
                    }
                }, autoAnswerDelay.toLong())
            }
        }
    }

    /**
     * While a call is held, the SDK must not ring: its platform helper starts the ringtone from its own listener,
     * which runs right after this one (it is added when the Core starts, ours before), unless `[sound]
     * disable_ringing` is 1. Set it for the hold and put the previous value back after; the marker in `[app]` lets
     * the next start put it back if the app died in between.
     */
    private fun holdRinging(core: Core) {
        val config = core.config
        if (config.getBool("app", RINGING_HELD, false)) return
        config.setInt("app", RINGING_HELD_PREVIOUS, config.getInt("sound", "disable_ringing", 0))
        config.setBool("app", RINGING_HELD, true)
        config.setInt("sound", "disable_ringing", 1)
    }

    private fun releaseRinging(core: Core) {
        val config = core.config
        if (!config.getBool("app", RINGING_HELD, false)) return
        config.setInt("sound", "disable_ringing", config.getInt("app", RINGING_HELD_PREVIOUS, 0))
        config.setBool("app", RINGING_HELD, false)
    }

    /** The ringtone the SDK would have started when the call arrived (the same conditions as its own listener). */
    private fun startRingingAfterHold(core: Core, call: Call) {
        if (!core.isNativeRingingEnabled || core.callsNb != 1) return
        if (core.config.getInt("sound", "disable_ringing", 0) == 1) return
        if (call.callLog?.callId in silencedCallIds) return
        if (!org.linphone.core.tools.AndroidPlatformHelper.isReady()) return
        Log.i("[Context] Call decided after its site answered: start ringing")
        org.linphone.core.tools.AndroidPlatformHelper.instance().startRinging(call.remoteAddress)
    }

    init {
        if (service != null) {
            org.linphone.core.tools.Log.i("[Context] Starting foreground service")
            notificationsManager.startForegroundToKeepAppAlive(service, useAutoStartDescription)
        }
        LinhomeDeviceCleanup.applyStableInstanceId(context, coreConfig)
        core = Factory.instance().createCoreWithConfig(coreConfig, context)
        stopped = false
        Log.i("[Context] Ready")
    }


    fun start(isPush: Boolean = false, startService: Boolean = true) {
        Log.i("[Context] Starting")

        // Ours first: it decides an incoming call (decline, ring, or hold it while its site is asked) before the
        // notifications manager shows anything for it, and before the SDK's own listener (added by core.start()) rings.
        core.addListener(listener)
        notificationsManager.onCoreReady()
        if (isPush) {
            Log.i("[Context] Push received, assume in background")
            core.enterBackground()
        }
        core.config.setBool("net", "use_legacy_push_notification_params", true)
        // The app died while a call was held: put ringing back.
        releaseRinging(core)
        core.start()

        configureCore()
        // Paused phones stay registered (see LinhomeAccount.applyRegistration); one paused by an older version isn't.
        org.linhome.entities.LinhomeAccount.registerAll(core)

        initPhoneStateListener()
        if (!ringVolumeReceiverRegistered) {
            androidx.core.content.ContextCompat.registerReceiver(
                context, ringVolumeReceiver,
                IntentFilter(VOLUME_CHANGED_ACTION).apply {
                    addAction(STREAM_MUTE_CHANGED_ACTION)
                    addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
                },
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
            ringVolumeReceiverRegistered = true
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            SILENCING_STREAMS.forEach { knownVolumes[it] = audio.getStreamVolume(it) }
        }

        if (corePreferences.keepServiceAlive && Compatibility.hasPermission(context,
                POST_NOTIFICATIONS)) {
            org.linphone.core.tools.Log.i("[Context] Background mode setting is enabled, starting Service")
            notificationsManager.startForeground()
        }

    }

    fun stop() {
        Log.i("[Context] Stopping")

        notificationsManager.destroy()
        if (ringVolumeReceiverRegistered) {
            runCatching { context.unregisterReceiver(ringVolumeReceiver) }
            ringVolumeReceiverRegistered = false
        }

        core.stop()
        core.removeListener(listener)
        stopped = true
    }

    private fun configureCore() {
        Log.i("[Context] Configuring Core")

        core.zrtpSecretsFile = context.filesDir.absolutePath + "/zrtp_secrets"

        initUserCertificates()

        computeUserAgent()

        Log.i("[Context] Core configured")
    }

    private fun computeUserAgent() {
        val deviceName: String = corePreferences.deviceName
        val appName: String = context.resources.getString(R.string.app_name)
        val appVersion = org.linhome.BuildConfig.VERSION_NAME
        val userAgent = "$deviceName $appName $appVersion linphone-sdk"
        val sdkVersion = context.getString(R.string.linphone_sdk_version)
        val sdkBranch = context.getString(R.string.linphone_sdk_branch)
        val sdkUserAgent = "$sdkVersion ($sdkBranch)"
        core.setUserAgent(userAgent, sdkUserAgent)
    }

    private fun initUserCertificates() {
        val userCertsPath = context.filesDir.absolutePath + "/user-certs"
        val f = File(userCertsPath)
        if (!f.exists()) {
            if (!f.mkdir()) {
                Log.e("[Context] $userCertsPath can't be created.")
            }
        }
        core.userCertificatesPath = userCertsPath
    }

    /* Call related functions */

    fun answerCall(call: Call) {
        Log.i("[Context] Answering call $call")
        call.extendedAccept()
    }

    fun declineCall(call: Call) {
        Log.i("[Context] Declining call $call")
        markLocalHangup(call)
        call.decline(Reason.Declined)
    }

    fun terminateCall(call: Call) {
        Log.i("[Context] Terminating call $call")
        markLocalHangup(call)
        call.terminate()
    }

    fun transferCallTo(addressToCall: String) {
        val currentCall = core.currentCall ?: core.calls.first()
        if (currentCall == null) {
            Log.e("[Context] Couldn't find a call to transfer")
        } else {
            Log.i("[Context] Transferring current call to $addressToCall")
            currentCall.transfer(addressToCall)
        }
    }

    fun pixelsToDp(pixels: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            pixels,
            context.resources.displayMetrics
        )
    }

    fun createCallOverlay() {
        if (!corePreferences.showCallOverlay || callOverlay != null) {
            return
        }

        if (overlayY == 0f) overlayY = pixelsToDp(40f)
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params: WindowManager.LayoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Compatibility.getOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        params.x = overlayX.toInt()
        params.y = overlayY.toInt()
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        val overlay = LayoutInflater.from(context).inflate(R.layout.call_overlay, null)

        var initX = overlayX
        var initY = overlayY
        overlay.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x - event.rawX
                    initY = params.y - event.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    val x = (event.rawX + initX).toInt()
                    val y = (event.rawY + initY).toInt()

                    params.x = x
                    params.y = y
                    windowManager.updateViewLayout(overlay, params)
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(overlayX - params.x) < 5 && abs(overlayY - params.y) < 5) {
                        core.currentCall?.also {
                            if (isCallSilentlyAccepted(it)) {
                                onIncomingReceived(it)
                            } else {
                                onCallStarted(it)
                            }
                        }
                    }
                    overlayX = params.x.toFloat()
                    overlayY = params.y.toFloat()
                }
                else -> false
            }
            true
        }

        callOverlay = overlay
        windowManager.addView(overlay, params)
    }

    fun removeCallOverlay() {
        if (callOverlay != null) {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager.removeView(callOverlay)
            callOverlay = null
        }
    }

    private fun reAssertKeepAliveForegroundServiceAfterStartup() {
        ensureKeepAliveForeground("startup")
    }

    /**
     * With "Receive calls" on, the service must stay in the foreground, or Android cuts the app's network
     * once it's in the background and the SIP registration fails (DNS "Operation not permitted").
     * The SDK fights this: when its CoreService starts with no call, it starts the service as foreground
     * and, about a second later, calls Service.stopForeground(true) itself, which skips our
     * hideForegroundServiceNotification() override. A call ending can also leave the service without
     * its keep-alive notification. So check a few times after these moments and start it again if it dropped.
     */
    fun ensureKeepAliveForeground(reason: String) {
        if (!corePreferences.keepServiceAlive || !Compatibility.hasPermission(context, POST_NOTIFICATIONS)) {
            return
        }
        for (delayMs in KEEP_ALIVE_CHECK_DELAYS_MS) {
            coroutineScope.launch {
                delay(delayMs)
                if (!corePreferences.keepServiceAlive || core.callsNb > 0) {
                    return@launch
                }
                val service = notificationsManager.service
                if (service != null && isRunningInForeground(service)) {
                    return@launch
                }
                org.linphone.core.tools.Log.w("[Context] Keep alive foreground service is not running ($reason, after ${delayMs} ms), starting it again")
                notificationsManager.startForeground()
            }
        }
    }

    private fun isRunningInForeground(service: android.app.Service): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            service.foregroundServiceType != 0
        } else {
            false // can't tell before Android 10; starting it again is harmless
        }

    fun checkIfForegroundServiceNotificationCanBeRemovedAfterDelay(delayInMs: Long) {
        coroutineScope.launch {
            withContext(Dispatchers.Default) {
                delay(delayInMs)
                withContext(Dispatchers.Main) {
                    if (core.defaultAccount != null && core.defaultAccount?.state == RegistrationState.Ok) {
                        org.linphone.core.tools.Log.i("[Context] Default account is registered, cancel foreground service notification if possible")
                        notificationsManager.stopForegroundNotificationIfPossible()
                    }
                }
            }
        }
    }

    /* Start call related activities */

    private fun onIncomingReceived(call: Call) {
        val intent = Intent(context, CallIncomingActivity::class.java)
        intent.putExtra("callId", call.callLog.callId)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    private fun onOutgoingStarted(call: Call) {
        val intent = Intent(context, CallOutgoingActivity::class.java)
        intent.putExtra("callId", call.callLog.callId)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        context.startActivity(intent)
    }

    fun onCallStarted(call: Call) {
        val intent = Intent(context, CallInProgressActivity::class.java)
        intent.putExtra("callId", call.callLog.callId)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    // Player

    var sharedPlayer : Player? = null

    fun getPlayer() : Player? {
        var speakerCard: String? = null
        var earpieceCard: String? = null
        for (device in LinhomeApplication.coreContext.core.audioDevices) {
            if (device.hasCapability(AudioDevice.Capabilities.CapabilityPlay)) {
                if (device.type == AudioDevice.Type.Speaker) {
                    speakerCard = device.id
                } else if (device.type == AudioDevice.Type.Earpiece) {
                    earpieceCard = device.id
                }
            }
        }

        sharedPlayer = LinhomeApplication.coreContext.core.createLocalPlayer(
            speakerCard ?: earpieceCard,
            null,
            null
        )

        return sharedPlayer
    }

    fun initPhoneStateListener() {
        Log.i("[Context] Registering notification_phone state listener")
        if (Compatibility.hasPermission(context,READ_PHONE_STATE)) {
            try {
                phoneStateListener =
                    Compatibility.createPhoneListener(
                        context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                    )
            } catch (exception: SecurityException) {
                val hasReadPhoneStatePermission = Compatibility.hasPermission(context,READ_PHONE_STATE)
                Log.e("[Context] Failed to create phone state listener: $exception, READ_PHONE_STATE permission status is $hasReadPhoneStatePermission")
            }
        } else {
            Log.w("[Context] Can't create phone state listener, READ_PHONE_STATE permission isn't granted")
        }
    }
}
