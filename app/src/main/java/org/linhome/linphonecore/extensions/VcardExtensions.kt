/*
 * Copyright (c) 2010-2020 Belledonne Communications SARL.
 *
 * This file is part of linhome-android
 * (see https://www.linhome.org).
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

package org.linhome.linphonecore.extensions

import org.linhome.customisation.ActionTypes
import org.linhome.customisation.ActionsMethodTypes
import org.linhome.customisation.DeviceTypes
import org.linhome.entities.Action
import org.linhome.entities.Device
import org.linphone.core.Vcard
import org.linphone.core.tools.Log


fun Vcard.isValid():  Boolean {
   val card = this

    if (card.sipAddresses.size == 0)
        return false

    val validType =  card.getExtendedPropertiesValuesByName(Device.vcard_device_type_header)?.first()?.let {
        DeviceTypes.deviceTypeSupported(it)
    }?:false

    if (!validType) {
        Log.e("[Device] vCard validation : invalid type ${
            card.getExtendedPropertiesValuesByName(Device.vcard_device_type_header).first()
        }")
        return false
    }

    val validDtmf = if (card.getExtendedPropertiesValuesByName(Device.vcard_action_method_type_header).size == 1) card.getExtendedPropertiesValuesByName(Device.vcard_action_method_type_header)
        .component1()?.let { remoteDtmfMethod ->
            Device.vCardActionMethodsToDeviceMethods.get(remoteDtmfMethod)?.let { localDtmfMethod ->
                ActionsMethodTypes.methodTypeIsSupported(localDtmfMethod)
            }?:false
        }?:false else false
    if (!validDtmf) {
        Log.e("[Device] vCard validation : invalid dtmf sending method ${
            card.getExtendedPropertiesValuesByName(Device.vcard_action_method_type_header)
        }")
        return false
    }

    // A button this app can't read is left out when the door is read (Device), never the reason to drop the whole
    // door: before 2.5.2 a button with an icon or label (type~code~method~icon~label) failed this check and its door
    // vanished from the phone.
    card.getExtendedPropertiesValuesByName(Device.vcard_actions_list_header).forEach { action ->
        if (Action.readVcardValue(action)?.takeIf { it.type?.let(ActionTypes::isValid) == true } == null) {
            Log.e("[Device] vCard validation : unreadable button left out $action")
        }
    }

    return true

}



