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

package org.linhome.ui.history

import androidx.lifecycle.MutableLiveData
import org.linhome.customisation.Texts
import org.linhome.entities.Device
import org.linhome.entities.HistoryEvent
import org.linhome.linphonecore.extensions.getCleanNumber
import org.linhome.linphonecore.extensions.isNew
import org.linhome.store.DeviceStore
import org.linhome.store.HistoryEventStore
import org.linhome.utils.ContactsHelper
import org.linhome.utils.DateUtil
import org.linhome.utils.databindings.ViewModelWithTools
import org.linphone.core.Call
import org.linphone.core.CallLog
import java.text.SimpleDateFormat
import java.util.*

class HistoryEventViewModel(
    val callLog: CallLog,
    val showDate: Boolean,
    val historyViewModel: HistoryViewModel,
    val device: Device? = DeviceStore.findDeviceByAddress(callLog.remoteAddress)
) : ViewModelWithTools() {

    val viewMedia = MutableLiveData(false)
    val addDevice = MutableLiveData(false)
    val copyNumberEvent = MutableLiveData(false)

    var historyEvent: HistoryEvent? = callLog.callId?.let {
        HistoryEventStore.findHistoryEventByCallId(it)
    }


    companion object {
        val historyTimePattern = "HH:mm:ss"
    }


    override fun onCleared() {
        if (historyEvent?.viewedByUser == false) {
            historyEvent?.viewedByUser = true
            historyEvent?.let { HistoryEventStore.persistHistoryEvent(it) }
        }
        super.onCleared()
    }


    fun callTypeIcon(): String {
        return when (callLog.status) {
            Call.Status.Missed -> "icons/missed"
            Call.Status.Declined, Call.Status.DeclinedElsewhere -> "icons/declined"
            Call.Status.Aborted, Call.Status.EarlyAborted -> "icons/declined"
            Call.Status.Success, Call.Status.AcceptedElsewhere -> {
                if (callLog.dir == Call.Dir.Incoming)
                    "icons/accepted"
                else
                    "icons/called"
            }
        }
    }

    fun callTypeAndDate(): String {
        val simpleDateFormat = SimpleDateFormat(historyTimePattern, Locale.getDefault())
        val callTime = simpleDateFormat.format(Date(callLog.startDate * 1000))
        val typeText = when (callLog.status) {
            Call.Status.Missed -> "history_list_call_type_missed"
            Call.Status.Declined, Call.Status.DeclinedElsewhere -> "history_list_call_type_declined"
            Call.Status.Aborted, Call.Status.EarlyAborted -> "history_list_call_type_aborted"
            Call.Status.Success, Call.Status.AcceptedElsewhere -> {
                if (callLog.dir == Call.Dir.Incoming)
                    "history_list_call_type_accepted"
                else
                    "history_list_call_type_called"
            }
        }
        return Texts.get(
            "history_list_call_date_type",
            Texts.get(typeText),
            callTime
        )
    }

    /** Who answered it elsewhere or opened the door ("Opened by you"...), on a line of its own; null for nobody. */
    fun whoLine(): String? = CallResultBadges.whoLine(historyEvent)

    /**
     * The SIP address line is only for callers the phone doesn't know: a configured door, or a contact, already
     * says who called.
     */
    fun showsAddress(): Boolean {
        if (device != null) return false
        return ContactsHelper.findContactNameByNumber(getSipNumber()).isNullOrEmpty()
    }

    /** The name's top margin (phone row, fixed height): the text block sits roughly centred, whatever it holds. */
    fun nameTopMarginDp(): Int = when {
        showsAddress() -> if (whoLine() == null) 14 else 6
        whoLine() == null -> 24
        else -> 8
    }

    fun dayText(): String {
        return DateUtil.todayYesterdayRealDay(callLog.startDate / 86400)
    }

    fun toggleSelect() {
        if (historyViewModel.selectedForDeletion.value!!.contains(callLog.callId))
            historyViewModel.selectedForDeletion.value!!.remove(callLog.callId)
        else
            historyViewModel.selectedForDeletion.value!!.add(callLog.callId!!)
        historyViewModel.notifyDeleteSelectionListUpdated()
    }

    fun viewMedia() {
        viewMedia.value = true
    }

    fun addDeviceFromHistory() {
        addDevice.value = true
    }

    fun copyNumber() {
        copyNumberEvent.value = true
    }

    fun getSipNumber(): String {
        return callLog.remoteAddress.getCleanNumber()
    }

    fun displayName(): String {
        if (device != null) {
            return device.name
        }
        val cleanNumber = getSipNumber()
        val contactName = ContactsHelper.findContactNameByNumber(cleanNumber)
        if (!contactName.isNullOrEmpty()) {
            return contactName
        }
        val sipDisplayName = callLog.remoteAddress.displayName?.trim()
        if (!sipDisplayName.isNullOrEmpty() && !sipDisplayName.equals(cleanNumber, ignoreCase = true)) {
            return sipDisplayName
        }
        return Texts.get("history_unregistered_device") ?: "Unregistered device"
    }

    fun displayAddress(): String {
        if (device == null) {
            val number = getSipNumber()
            if (number.isNotEmpty()) return number
        }
        return callLog.remoteAddress.asStringUriOnly()
    }

    fun isNew(): Boolean {
        return callLog.isNew()
    }

    fun isVoiceCall(): Boolean {
        if (historyEvent?.hasVideo == true) {
            return false
        }
        if (device != null) {
            return device.type == "phone_call"
        }
        return true
    }

    fun contactPhotoUri(): String? {
        val cleanNumber = getSipNumber()
        return ContactsHelper.findContactPhotoUriByNumber(cleanNumber)
    }

}