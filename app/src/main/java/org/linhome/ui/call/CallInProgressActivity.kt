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

import android.Manifest
import android.annotation.SuppressLint
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.updateLayoutParams
import androidx.databinding.DataBindingUtil
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import org.linhome.LinhomeApplication.Companion.coreContext
import org.linhome.R
import org.linhome.compatibility.Compatibility
import org.linhome.customisation.Texts
import org.linhome.databinding.ActivityCallInProgressBinding
import org.linhome.utils.DialogUtil
import org.linhome.utils.extensions.toogleVisible
import org.linphone.core.Call
import org.linphone.core.tools.Log
import permissions.dispatcher.NeedsPermission
import permissions.dispatcher.OnNeverAskAgain
import permissions.dispatcher.OnPermissionDenied
import permissions.dispatcher.RuntimePermissions

@RuntimePermissions
class CallInProgressActivity : CallGenericActivity() {

    lateinit var binding: ActivityCallInProgressBinding
    lateinit var callViewModel: CallViewModel

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Compatibility.setShowWhenLocked(this, true)
        Compatibility.setTurnScreenOn(this, true)

        binding = DataBindingUtil.setContentView(
            this,
            R.layout.activity_call_in_progress
        ) as ActivityCallInProgressBinding
        binding.lifecycleOwner = this

        call?.also {
            callViewModel =
                ViewModelProvider(this, CallViewModelFactory(it))[CallViewModel::class.java]
            binding.callmodel = callViewModel
            callViewModel.device.value.let { door ->
                binding.chunkCallDeviceIconOrVideo?.videoHolderLayout?.apply {
                    // A tall zoom area takes the room of the door's name and address.
                    onRoomWanted = { wanted -> binding.chunkCallNameAddress?.visibility = if (wanted) android.view.View.GONE else android.view.View.VISIBLE }
                    setZoomArea(org.linhome.utils.ZoomArea.parse(door?.zoomArea), door?.startZoomed == true)
                }
            }
            val (hero, extras) = CallButtonPad.split(callViewModel.actions)
            val mute = CallButtonPad.Control("icons/mic", null, "incall_call_button", true, Texts.get("call_button_mute")) { callViewModel.toggleMute() }
            val speaker = CallButtonPad.Control("icons/speaker", null, "incall_call_button", true, Texts.get("call_button_disable_speaker")) { callViewModel.toggleSpeaker() }
            binding.pad.show(
                hero, { callViewModel.performAction(it) },
                mute,
                CallButtonPad.Control("icons/decline", null, "decline_call_button", false, Texts.get("call_button_hangup")) { callViewModel.terminate() },
                listOf(speaker) + extras.map { action ->
                    CallButtonPad.Control(action.iconName() ?: "icons/door", action.actionText(), "incall_call_button", true,
                        action.actionText() ?: action.typeName() ?: "") { callViewModel.performAction(action) }
                }
            )
            callViewModel.microphoneMuted.observe(this) { mute.setOff(it == true) }
            callViewModel.speakerDisabled.observe(this) { speaker.setOff(it == true) }
            binding.callTimer.base = SystemClock.elapsedRealtime() - (1000 * it.duration)
            binding.callTimer.start()
            callViewModel.callState.observe(this, Observer { callState ->
                when (callState) {
                    Call.State.End, Call.State.Released -> finish()
                    else -> {}
                }
            })
            callViewModel.videoSize.observe(this, Observer { size ->
                // The picture inside takes the video's shape too (it stays 4:3 otherwise): a 16:9 door's video in a 4:3
                // picture came out narrower than its box, with its sides cut.
                binding.chunkCallDeviceIconOrVideo?.videoHolderLayout?.pictureRatio = size.width.toFloat() / size.height
                binding.chunkCallVideoOrIcon.updateLayoutParams<ConstraintLayout.LayoutParams> {
                    dimensionRatio = "H,${size.width}:${size.height}"
                    val deviceHasButtons = callViewModel.actions.isNotEmpty()
                    matchConstraintPercentWidth = computePercentageWidth(size,if (deviceHasButtons) 430 else 250) // Space for buttons, header and the calls switch
                }
            })
            startWithPermissionCheck()
        } ?: finish()
    }

    override fun onResume() {
        super.onResume()
        coreContext.core.nativeVideoWindowId = binding.chunkCallDeviceIconOrVideo?.videocollapsed

        if (coreContext.core.callsNb == 0) {
            Log.w("[Call Activity] Resuming but no call found...")
            finish()
        } else {
            coreContext.removeCallOverlay()
        }

    }

    override fun onPause() {
        if (coreContext.core.callsNb > 0) {
            coreContext.createCallOverlay()
        }
	coreContext.core.nativeVideoWindowId = null
        super.onPause()
    }

    @SuppressLint("NeedOnRequestPermissionsResult")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (permissions.size > 0)
            onRequestPermissionsResult(requestCode, grantResults)
    }

    @NeedsPermission(Manifest.permission.RECORD_AUDIO)
    fun start() {
    }

    @OnPermissionDenied(Manifest.permission.RECORD_AUDIO)
    fun onRecordAudioDenied() {
        DialogUtil.error("record_audio_permission_denied")
    }

    @OnNeverAskAgain(Manifest.permission.RECORD_AUDIO)
    fun onRecordAudioDeniedNeverAskAgain() {
        DialogUtil.error("record_audio_permission_denied_dont_ask_again")
    }

    override fun onBackPressed() {

    }

}
