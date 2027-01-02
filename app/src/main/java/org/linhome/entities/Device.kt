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

package org.linhome.entities

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Parcelable
import com.caverock.androidsvg.SVG
import kotlinx.android.parcel.Parcelize
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import org.linhome.LinhomeApplication
import org.linhome.customisation.DeviceTypes
import org.linhome.store.StorageManager
import org.linhome.utils.DialogUtil
import org.linhome.utils.extensions.existsAndIsNotEmpty
import org.linhome.utils.extensions.md5
import org.linhome.utils.extensions.xDigitsUUID
import org.linphone.core.CallParams
import org.linphone.core.Friend
import org.linphone.core.Vcard
import org.linphone.core.tools.Log
import org.linhome.utils.CameraAddress
import org.linhome.utils.DeviceCardFields
import org.linhome.utils.PairDoors
import org.linhome.utils.SipAddressList
import java.io.File
import java.io.FileInputStream


@Parcelize
data class Device(
    var id: String,
    var type: String?,
    var name: String,
    var address: String,
    var actionsMethodType: String?,
    var actions: ArrayList<Action>?,
    var isRemotelyProvisionned: Boolean,
    var alternativeAddress: String? = null,
    /** The pair door's address (see [PairDoors]); null when this door names none. */
    var pairAddress: String? = null,
    /** A camera door's signalling URL (the site's `webrtc`), or a SIP door's preview camera's ([org.linhome.ui.camera.DoorPreview]); null otherwise. */
    var webrtcUrl: String? = null,
    /** The part of the picture to zoom to ([org.linhome.utils.ZoomArea], stored form); null for none. */
    var zoomArea: String? = null,
    /** The picture opens zoomed on [zoomArea]. */
    var startZoomed: Boolean = false
) :
    Parcelable {

    val friend: Friend
        get() =
            LinhomeApplication.coreContext.core.createFriend().let { friend ->
                friend.createVcard(name)
                friend.name = name
                if (friend.vcard?.fullName.isNullOrBlank()) {
                    friend.vcard?.fullName = name
                }
                val deviceType = type ?: "device_video_intercom"
                friend.vcard?.addExtendedProperty(vcard_device_type_header, deviceType)
                // A camera door has no SIP address: its card carries a placeholder, its own address in a property.
                friend.vcard?.addSipAddress(if (isCamera()) CameraAddress.placeholderSip(address) else address)
                // One SIP address per alternative entry; the property keeps the whole list as typed.
                val alternatives = if (isCamera()) emptyList() else SipAddressList.split(alternativeAddress)
                alternatives.forEach { friend.vcard?.addSipAddress(it) }
                SipAddressList.join(alternatives)?.let {
                    friend.vcard?.addExtendedProperty(vcard_alternative_address_header, it)
                }
                DeviceCardFields.properties(address, pairAddress, webrtcUrl, zoomArea, startZoomed).forEach { (key, value) ->
                    friend.vcard?.addExtendedProperty(key, value)
                }
                val methodKey = actionsMethodType?.let { deviceActionMethodsTovCardActionMethods()[it] } ?: "sipinfo"
                friend.vcard?.addExtendedProperty(vcard_action_method_type_header, methodKey)
                actions?.forEach { it ->
                    if (!it.type.isNullOrBlank() && !it.code.isNullOrBlank()) {
                        friend.vcard?.addExtendedProperty(vcard_actions_list_header, it.vcardValue())
                    }
                }
                Log.i("[Device] created vCard for device: $name ${friend.vcard?.asVcard4String()}")
                friend
            }

    var typeIconAsBitmap: Bitmap? = null

    constructor(
        type: String?,
        name: String,
        address: String,
        actionsMethodType: String?,
        actions: ArrayList<Action>?,
        isRemotelyProvisionned: Boolean,
        alternativeAddress: String? = null,
        pairAddress: String? = null,
        webrtcUrl: String? = null,
        zoomArea: String? = null,
        startZoomed: Boolean = false
    ) : this(
        xDigitsUUID(), type, name, address, actionsMethodType, actions, isRemotelyProvisionned, alternativeAddress,
        pairAddress, webrtcUrl, zoomArea, startZoomed
    )

    constructor (card: Vcard, isRemotelyProvisionned: Boolean) : this(
        card,
        SipAddressList.fromCard(
            card.sipAddresses.map { it.asStringUriOnly() },
            card.getExtendedPropertiesValuesByName(vcard_alternative_address_header)?.toList()
        ),
        DeviceCardFields.read { name -> card.getExtendedPropertiesValuesByName(name)?.toList() },
        isRemotelyProvisionned
    )

    private constructor (
        card: Vcard,
        addresses: Pair<String?, String?>,
        adonis: DeviceCardFields.Values,
        isRemotelyProvisionned: Boolean
    ) : this(
        (adonis.cameraAddress ?: addresses.first)?.md5() ?: xDigitsUUID(),
        card.getExtendedPropertiesValuesByName(vcard_device_type_header)?.firstOrNull(),
        card.fullName ?: "Intercom",
        adonis.cameraAddress ?: addresses.first ?: "",
        vCardActionMethodsToDeviceMethods.get(card.getExtendedPropertiesValuesByName(vcard_action_method_type_header)?.firstOrNull()),
        ArrayList(),
        isRemotelyProvisionned,
        if (adonis.cameraAddress != null) null else addresses.second,
        adonis.pair,
        adonis.webrtc,
        adonis.zoomArea,
        adonis.startZoomed
    ) {
        card.getExtendedPropertiesValuesByName(vcard_actions_list_header)?.forEach { action ->
            // Only buttons this app knows: an unknown type (a newer site's) is left out, the door stays.
            val parsed = Action.readVcardValue(action)?.takeIf { it.type?.let(org.linhome.customisation.ActionTypes::isValid) == true }
            if (parsed == null) {
                Log.e("Unable to create action from VCard $action")
            } else {
                actions?.add(parsed)
            }
        }
    }

    init {
        GlobalScope.launch() {
            typeIconAsBitmap = typeIconAsBitmap(type)
        }
    }


    val thumbNail: File
        get() {
            return File(StorageManager.devicesThumnailPath, "${id}.jpg")
        }



    /** The door is at [newAddress] now: its picture goes with it (named after the address, as read from its card). */
    fun moveTo(newAddress: String) {
        val picture = thumbNail
        address = newAddress
        id = (LinhomeApplication.coreContext.core.createAddress(newAddress)?.asStringUriOnly() ?: newAddress).md5()
        if (picture.exists()) picture.renameTo(thumbNail)
    }

    fun supportsVideo(): Boolean {
        return type?.let {
            DeviceTypes.supportsVideo(it)
        } ?: false
    }

    /** A camera door: a live view, never a SIP call (see [CameraAddress]). */
    fun isCamera(): Boolean = CameraAddress.isCamera(address) || CameraAddress.isCameraType(type)

    /** The line under the door's name: its SIP address; for a camera door its type ("Camera"), never `camera:<id>`. */
    fun displayAddress(): String = if (isCamera()) org.linhome.customisation.Texts.get(CameraAddress.DEVICE_TYPE) else address

    /**
     * Calls the door; a camera door opens its live view instead (no call, no History entry).
     */
    fun call() {
        if (isCamera()) {
            org.linhome.ui.camera.CameraActivity.start(LinhomeApplication.instance, this)
            return
        }

        if (LinhomeApplication.coreContext.core.callsNb > 0) {
            return
        }
        val params: CallParams? = LinhomeApplication.coreContext.core.createCallParams(null)
        type?.also {
            params?.isVideoEnabled = DeviceTypes.supportsVideo(it)
            params?.isAudioEnabled = DeviceTypes.supportsAudio(it)
        }
        val historyEvent = HistoryEvent()
        if (LinhomeApplication.corePreferences.saveCallVideos) {
            params?.recordFile = historyEvent.mediaFileName
        }
        LinhomeApplication.coreContext.core.createAddress(address)?.let {
            val call = params?.let { parameters ->
                LinhomeApplication.coreContext.core.useRfc2833ForDtmf = actionsMethodType == "method_dtmf_rfc_4733"
                LinhomeApplication.coreContext.core.useInfoForDtmf = actionsMethodType == "method_dtmf_sip_info"
                LinhomeApplication.coreContext.core.inviteAddressWithParams(it,
                    parameters
                )
            }
            if (call != null) {
                call.isCameraEnabled = false
                call.callLog.userData =
                    historyEvent // Retrieved in CallViewModel and bound with call ID when available
            } else
                DialogUtil.error("unable_to_call_device")
        }
    }

    fun typeName(): String? {
        return type?.let {
            DeviceTypes.typeNameForDeviceType(it)
        }
    }

    fun typeIcon(): String? {
        return type?.let {
            DeviceTypes.iconNameForDeviceType(it)
        }
    }

    companion object {

        const val vcard_device_type_header = "X-LINPHONE-ACCOUNT-TYPE"
        const val vcard_actions_list_header = "X-LINPHONE-ACCOUNT-ACTION"
        const val vcard_action_method_type_header = "X-LINPHONE-ACCOUNT-DTMF-PROTOCOL"
        const val vcard_alternative_address_header = "X-LINPHONE-ALT-ADDRESS"
        val vCardActionMethodsToDeviceMethods = mapOf( "sipinfo" to "method_dtmf_sip_info","rfc2833" to "method_dtmf_rfc_4733","sipmessage" to "method_sip_message") // Server side method names to local app names
        fun deviceActionMethodsTovCardActionMethods () : HashMap<String,String> {
            var result = hashMapOf<String,String>()
            vCardActionMethodsToDeviceMethods.forEach {
                result.put(it.value,it.key)
            }
            return result
        }

        fun typeIconAsBitmap(type: String?, circle: Boolean = true): Bitmap? {
            return type?.let {
                val iconName = (if (circle) DeviceTypes.iconNameForDeviceType(it, true) else null)
                    ?: DeviceTypes.iconNameForDeviceType(it, false)
                    ?: return null
                val svgFile = File(
                    LinhomeApplication.instance.filesDir,
                    "images/${iconName}.svg"
                )
                if (!svgFile.exists()) {
                    return null
                }
                try {
                    val targetStream = FileInputStream(svgFile)
                    val svg = SVG.getFromInputStream(targetStream)
                    val docW = if (svg.documentWidth > 0f) svg.documentWidth else 96f
                    val docH = if (svg.documentHeight > 0f) svg.documentHeight else 96f
                    val width = Math.ceil(docW.toDouble()).toInt().coerceAtLeast(48)
                    val height = Math.ceil(docH.toDouble()).toInt().coerceAtLeast(48)
                    val newBM = Bitmap.createBitmap(
                        width,
                        height,
                        Bitmap.Config.ARGB_8888
                    )
                    val bmcanvas = Canvas(newBM)
                    // Transparent background: do NOT draw solid white RGB
                    svg.renderToCanvas(bmcanvas)
                    newBM
                } catch (e: Exception) {
                    org.linphone.core.tools.Log.e("[Device] Error rendering SVG icon $iconName to bitmap: $e")
                    null
                }
            }
        }

    }

    fun hasThumbNail(): Boolean {
        return thumbNail.existsAndIsNotEmpty()
    }

}