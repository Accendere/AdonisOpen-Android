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

package org.linhome.ui.call

import org.linhome.ui.camera.DoorPreview
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.KeyEvent
import android.view.View
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.updateLayoutParams
import androidx.databinding.DataBindingUtil
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.linhome.LinhomeApplication
import org.linhome.LinhomeApplication.Companion.coreContext
import org.linhome.compatibility.Compatibility
import org.linhome.customisation.Texts
import org.linhome.customisation.Theme
import org.linhome.databinding.ActivityCallIncomingBinding
import org.linhome.linphonecore.CoreContext
import org.linhome.utils.DialogUtil
import org.linphone.core.Call


class CallIncomingActivity : CallGenericActivity() {

    lateinit var binding: ActivityCallIncomingBinding
    private lateinit var callViewModel: CallViewModel
    private var showingAnsweredElsewhere = false

    /**
     * Volume down silences the ringing, as for a phone call: the call is neither answered nor declined. Taken in
     * [dispatchKeyEvent], before the system turns it into a volume change, and in every state of a call that is
     * still waiting for the person: ringing, early media (the door's preview) and silently accepted.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val waiting = call?.takeIf { coreContext.isWaitingForPerson(it) }
            if (waiting != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) coreContext.silenceRinging(waiting)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Compatibility.setShowWhenLocked(this, true)
        Compatibility.setTurnScreenOn(this, true)
        // A call that woke the phone shows over the lock screen without unlocking it, so the phone is back to its
        // locked, dark state when the call ends; cancelling the auto-close timer unlocks it (below).
        if (!coreContext.callWokeScreen(call)) {
            Compatibility.requestDismissKeyguard(this)
        }

        binding = DataBindingUtil.setContentView(
            this,
            org.linhome.R.layout.activity_call_incoming
        ) as ActivityCallIncomingBinding
        binding.lifecycleOwner = this

        binding.silentTimerProgress.progressTintList = Theme.buildSingleColorStateList("color_a")
        binding.silentTimerProgress.progressBackgroundTintList = Theme.buildSingleColorStateList("color_u")

        binding.answeredElsewhereCard.setOnClickListener {
            finish()
        }

        call?.also { activeCall ->
            callViewModel =
                ViewModelProvider(this, CallViewModelFactory(activeCall))[CallViewModel::class.java]
            binding.callmodel = callViewModel
            callViewModel.device.value.let { door ->
                binding.chunkCallDeviceIconOrVideo.videoHolderLayout.apply {
                    // A tall zoom area takes the room of the door's name and address.
                    onRoomWanted = { wanted -> binding.chunkCallNameAddress.visibility = if (wanted) View.GONE else View.VISIBLE }
                    setZoomArea(org.linhome.utils.ZoomArea.parse(door?.zoomArea), door?.startZoomed == true)
                }
            }
            val (hero, extras) = CallButtonPad.split(callViewModel.actions)
            binding.pad.show(
                hero, { callViewModel.performAction(it) },
                CallButtonPad.Control("icons/phone", null, "accept_call_button", false, Texts.get("call_button_accept")) { callViewModel.extendedAccept() },
                CallButtonPad.Control("icons/decline", null, "decline_call_button", false, Texts.get("call_button_decline")) { callViewModel.decline() },
                extras.map { action ->
                    CallButtonPad.Control(action.iconName() ?: "icons/door", action.actionText(), "incall_call_button", true,
                        action.actionText() ?: action.typeName() ?: "") { callViewModel.performAction(action) }
                }
            )

            // "Also routed to Casa Toda, Ana, ts +2": the door's routing entry as last fetched; asked once when this
            // process has none yet for the door's site (a call that started the app), then shown when it comes.
            var routingAsked = false
            val showRoutedAlso = {
                val device = callViewModel.device.value
                val found = device?.let { org.linhome.webhooks.DoorRoutings.forDevice(it) }
                if (found == null && device != null && !routingAsked) {
                    routingAsked = true
                    org.linhome.webhooks.DoorRoutings.siteOf(device)?.let { org.linhome.webhooks.DoorRoutings.refresh(it) }
                }
                val also = found?.second?.routedAlso()
                binding.routedAlso.text = also?.let { Texts.get("call_routed_also", it) }
                binding.routedAlso.visibility = if (also == null) View.GONE else View.VISIBLE
            }
            callViewModel.device.observe(this, Observer { showRoutedAlso() })
            org.linhome.webhooks.DoorRoutings.changed.observe(this, Observer { showRoutedAlso() })

            callViewModel.actionFeedbackState.observe(this, Observer { state ->
                when (state) {
                    ActionFeedbackState.IDLE -> {
                        binding.doorActionBanner.visibility = View.GONE
                    }
                    ActionFeedbackState.IN_PROGRESS -> {
                        binding.doorActionBanner.visibility = View.VISIBLE
                        binding.doorActionSpinner.visibility = View.VISIBLE
                        binding.doorActionIcon.visibility = View.GONE
                        binding.doorActionText.text = callViewModel.actionFeedbackText.value ?: Texts.get("door_opening_in_progress")
                    }
                    ActionFeedbackState.COMPLETED -> {
                        binding.doorActionBanner.visibility = View.VISIBLE
                        binding.doorActionSpinner.visibility = View.GONE
                        binding.doorActionIcon.visibility = View.VISIBLE
                        binding.doorActionText.text = callViewModel.actionFeedbackText.value ?: Texts.get("door_opened_confirmed")
                    }
                    null -> {
                        binding.doorActionBanner.visibility = View.GONE
                    }
                }
            })

            coreContext.silentAcceptRemainingMs.observe(this, Observer { remainingMs ->
                if (remainingMs != null && remainingMs > 0L &&
                    coreContext.isCallSilentlyAccepted(activeCall) &&
                    LinhomeApplication.corePreferences.silentAcceptTimerEnabled
                ) {
                    binding.silentTimerContainer.visibility = View.VISIBLE
                    val totalDurationMs = (LinhomeApplication.corePreferences.silentAcceptTimerSeconds * 1000L).coerceAtLeast(1000L)
                    val progressPermille = ((remainingMs * 1000L) / totalDurationMs).toInt().coerceIn(0, 1000)
                    binding.silentTimerProgress.progress = progressPermille
                    val secondsLeft = ((remainingMs + 999L) / 1000L).toInt()
                    binding.silentTimerLabel.text = Texts.get("silent_accept_auto_close_timer", secondsLeft.toString())
                } else {
                    binding.silentTimerContainer.visibility = View.GONE
                }
            })

            binding.silentTimerContainer.setOnClickListener {
                coreContext.cancelSilentAcceptTimer(activeCall)
                // Interest in the phone: it stays on, unlocked, once the call ends.
                if (coreContext.callWokeScreen(activeCall)) {
                    coreContext.screenTakenOver(activeCall)
                    Compatibility.requestDismissKeyguard(this)
                }
                binding.silentTimerContainer.visibility = View.GONE
                DialogUtil.toast("timer_cancelled_preview_active")
            }

            callViewModel.callState.observe(this, Observer { callState ->
                when (callState) {
                    Call.State.IncomingEarlyMedia,
                    Call.State.IncomingReceived,
                    Call.State.EarlyUpdating,
                    Call.State.EarlyUpdatedByRemote -> return@Observer
                    Call.State.Connected,
                    Call.State.StreamsRunning,
                    Call.State.Updating,
                    Call.State.UpdatedByRemote -> {
                        if (coreContext.isCallSilentlyAccepted(activeCall)) return@Observer
                        finish()
                    }
                    else -> {
                        if (showingAnsweredElsewhere) return@Observer
                        val immediateBanner = coreContext.extractAnsweredElsewhereBannerText(activeCall)
                        if (immediateBanner != null) {
                            showAnsweredElsewhereAndFinish(immediateBanner)
                        } else {
                            GlobalScope.launch(context = Dispatchers.Main) {
                                delay(120)
                                if (showingAnsweredElsewhere) return@launch
                                val delayedBanner = coreContext.extractAnsweredElsewhereBannerText(activeCall)
                                if (delayedBanner != null) {
                                    showAnsweredElsewhereAndFinish(delayedBanner)
                                } else {
                                    showDoorOpenedOrFinish()
                                }
                            }
                        }
                    }
                }
            })
            startPreview(callViewModel.device.value)
            // The call's own video, once its first frame is decoded: the preview camera gives way to it. Not on videoSize,
            // which is set at once from the size remembered from the door's last call with video.
            callViewModel.videoContent.observe(this, Observer { video -> if (video == true) endPreview() })
            callViewModel.videoSize.observe(this, Observer { size ->
                // The picture inside takes the video's shape too (it stays 4:3 otherwise): a 16:9 door's video in a 4:3
                // picture came out narrower than its box, with its sides cut.
                binding.chunkCallDeviceIconOrVideo.videoHolderLayout.pictureRatio = size.width.toFloat() / size.height
                binding.chunkCallVideoOrIcon.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    dimensionRatio = "H,${size.width}:${size.height}"
                    val deviceHasButtons = callViewModel.actions.isNotEmpty()
                    matchConstraintPercentWidth = computePercentageWidth(size, if (deviceHasButtons) 450 else 300) // Space for buttons, header and the calls switch
                }
            })
        }


    }

    /**
     * A door call that ended without being answered anywhere: when the site says someone opened the door from Adonis
     * (who_answered's opened_by, asked by CoreContext), "Door opened by" and the name, a few seconds; else close.
     */
    private fun showDoorOpenedOrFinish() {
        val lookup = callViewModel.call.callLog?.callId?.let { coreContext.answeredByLookups[it] }
        if (lookup == null) {
            finish()
            return
        }
        GlobalScope.launch(context = Dispatchers.Main) {
            val who = withTimeoutOrNull(3000) { runCatching { lookup.await() }.getOrNull() }
            if (who == null || !who.openedDoor || isFinishing) {
                if (!isFinishing) finish()
                return@launch
            }
            showingAnsweredElsewhere = true
            binding.silentTimerContainer.visibility = View.GONE
            binding.pad.visibility = View.INVISIBLE
            binding.answeredElsewhereText.text = named("door_opened_by_banner", who.name)
            binding.answeredElsewhereCard.visibility = View.VISIBLE
            delay(4500)
            if (!isFinishing) finish()
        }
    }

    private fun showAnsweredElsewhereAndFinish(bannerText: String) {
        showingAnsweredElsewhere = true
        binding.silentTimerContainer.visibility = View.GONE
        binding.pad.visibility = View.INVISIBLE
        binding.answeredElsewhereText.text = bannerText
        binding.answeredElsewhereCard.visibility = View.VISIBLE
        val callId = callViewModel.call.callLog?.callId
        GlobalScope.launch(context = Dispatchers.Main) {
            val shownAt = System.currentTimeMillis()
            // The site may say who answered (who_answered, asked by CoreContext when the call ended):
            // show the name as soon as it comes, and keep the banner a little longer for it.
            val lookup = callId?.let { coreContext.answeredByLookups[it] }
            var named = false
            if (lookup != null) {
                val who = withTimeoutOrNull(4500) { runCatching { lookup.await() }.getOrNull() }
                if (who != null && who.name.isNotBlank() && !isFinishing) {
                    binding.answeredElsewhereText.text = named(if (who.openedDoor) "door_opened_by_banner" else "call_answered_elsewhere_by_banner", who.name)
                    named = true
                }
            }
            val elapsed = System.currentTimeMillis() - shownAt
            // A name stays two seconds longer, to be read.
            delay(if (named) maxOf(5500 - elapsed, 4500) else (3500 - elapsed).coerceAtLeast(0))
            if (!isFinishing) {
                finish()
            }
        }
    }

    /** "Call was answered by" (or "Door opened by", [key]) and, on a line of its own, the name: bold and a little larger. */
    private fun named(key: String, name: String): CharSequence {
        val text = Texts.get(key, name)
        val at = text.lastIndexOf(name)
        if (at < 0) return text
        val head = text.substring(0, at).trimEnd()
        val out = SpannableStringBuilder(head)
        if (head.isNotEmpty()) out.append('\n')
        val start = out.length
        out.append(name)
        out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        out.setSpan(RelativeSizeSpan(1.2f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return out.append(text.substring(at + name.length).trimEnd())
    }

    /** The door's preview camera ([DoorPreview]), playing until the call is answered or ends; null without one. */
    private var preview: DoorPreview? = null

    /**
     * A door with a preview camera: its video, muted, takes the picture's place once it plays (the door's call has no
     * video before it is answered). Until then, and if it fails, the screen stays as it was.
     */
    private fun startPreview(door: org.linhome.entities.Device?) {
        if (!DoorPreview.hasPreview(door) || door == null) return
        val holder = binding.chunkCallDeviceIconOrVideo.videoHolderLayout
        val started = DoorPreview(this, door,
            onPlaying = {
                // The preview is the holder's content (ZoomPanLayout zooms its first child): the call's view goes behind.
                binding.chunkCallDeviceIconOrVideo.videocollapsed.visibility = View.GONE
                binding.chunkCallDeviceIconOrVideo.icon.visibility = View.GONE
                preview?.view?.let { page ->
                    (page.parent as? android.view.ViewGroup)?.removeView(page)
                    holder.addView(page, 0, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
                }
                holder.visibility = View.VISIBLE
            },
            onSize = { width, height ->
                holder.pictureRatio = width.toFloat() / height
                binding.chunkCallVideoOrIcon.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    dimensionRatio = "H,$width:$height"
                    matchConstraintPercentWidth = computePercentageWidth(org.linhome.utils.Size(width, height), if (callViewModel.actions.isNotEmpty()) 450 else 300)
                }
            })
        // The holder stays hidden (0x0) until the page plays, and a hidden WebView never gets going: the page starts in a
        // visible 1x1 spot behind everything and moves into the holder once it plays.
        (binding.root as android.view.ViewGroup).addView(started.view, 0, android.view.ViewGroup.LayoutParams(1, 1))
        preview = started
        started.start()
    }

    private fun endPreview() {
        val ending = preview ?: return
        preview = null
        (ending.view.parent as? android.view.ViewGroup)?.removeView(ending.view)
        binding.chunkCallDeviceIconOrVideo.videocollapsed.visibility = View.VISIBLE
        ending.end()
    }

    override fun onDestroy() {
        endPreview()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (::callViewModel.isInitialized) {
            coreContext.core.nativeVideoWindowId = binding.chunkCallDeviceIconOrVideo.videocollapsed
        }
    }

    override fun onPause() {
        coreContext.core.nativeVideoWindowId = null
        super.onPause()
    }

    override fun onBackPressed() {

    }

}
