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

package org.linhome.ui.devices.edit

import androidx.databinding.ViewDataBinding
import androidx.lifecycle.MutableLiveData
import org.linhome.BR
import org.linhome.customisation.ActionTypes
import org.linhome.customisation.ActionsMethodTypes
import org.linhome.customisation.DeviceTypes
import org.linhome.databinding.ItemActionEditBinding
import org.linhome.entities.Action
import org.linhome.entities.Device
import org.linhome.store.DeviceStore
import org.linhome.ui.validators.ValidatorFactory
import org.linhome.utils.CameraAddress
import org.linhome.utils.PairDoors
import org.linhome.utils.SipAddressList
import org.linhome.utils.ZoomArea
import org.linhome.ui.widgets.LSpinnerListener
import org.linhome.ui.widgets.SpinnerItem
import org.linhome.ui.widgets.indexByBackingKey
import org.linhome.utils.databindings.ViewModelWithTools

class DeviceEditorViewModel : ViewModelWithTools() {

    val defaultDeviceType = 2 	// Video Intercom
    val defaulMethodType = 2 	// DTMF RFC 4733


    var name: Pair<MutableLiveData<String>, MutableLiveData<Boolean>> =
        Pair(MutableLiveData<String>(), MutableLiveData<Boolean>(false))
    var address: Pair<MutableLiveData<String>, MutableLiveData<Boolean>> =
        Pair(MutableLiveData<String>(), MutableLiveData<Boolean>(false))
    var alternativeAddress: Pair<MutableLiveData<String>, MutableLiveData<Boolean>> =
        Pair(MutableLiveData<String>(""), MutableLiveData<Boolean>(true))

    /** The part of the picture to zoom to, `left,top,width,height` in percent ([ZoomArea]); empty for none. */
    var zoomArea: Pair<MutableLiveData<String>, MutableLiveData<Boolean>> =
        Pair(MutableLiveData<String>(""), MutableLiveData<Boolean>(true))
    /** The picture opens zoomed on [zoomArea]. */
    val startZoomed = MutableLiveData(false)

    /**
     * A camera door: its address, video link and buttons come from the site, so only its name and zoom are
     * edited here (the layout hides the rest).
     */
    val isCamera = MutableLiveData(false)

    var availableDeviceTypes: ArrayList<SpinnerItem> = ArrayList()
    var deviceType: MutableLiveData<Int> = MutableLiveData<Int>(defaultDeviceType)

    var availableMethodTypes: ArrayList<SpinnerItem> = ArrayList()
    var actionsMethod: MutableLiveData<Int> = MutableLiveData<Int>(defaulMethodType)

    var availableActionTypes: ArrayList<SpinnerItem> = ArrayList()

    /**
     * The "Paired door" choices: the prompt (index 0, shown as "None"), "None", then the phone's other doors by name,
     * each backed by its address (what the door stores, see [PairDoors]).
     */
    var availablePairDoors: ArrayList<SpinnerItem> = ArrayList()
    var pairDoor: MutableLiveData<Int> = MutableLiveData<Int>(0)
    val actionBindings = MutableLiveData<ArrayList<ViewDataBinding>>()
    val actionsViewModels = ArrayList<DeviceEditorActionViewModel>()


    var device: Device? = null
        set(value) {
            field = value
            value?.also {
                name.first.value = it.name
                address.first.value = it.address
                alternativeAddress.first.value = it.alternativeAddress ?: ""
                zoomArea.first.value = it.zoomArea ?: ""
                startZoomed.value = it.startZoomed && it.zoomArea != null
                isCamera.value = it.isCamera()
                deviceType.value = indexByBackingKey(it.type, availableDeviceTypes)
                actionsMethod.value = indexByBackingKey(it.actionsMethodType, availableMethodTypes)
            }
            fillPairDoors(value)
        }

    /** The other doors (SIP or camera) for the "Paired door" list; the current pair stays listed even if it is gone. */
    private fun fillPairDoors(editing: Device?) {
        availablePairDoors.clear()
        availablePairDoors.add(SpinnerItem("device_pair_none"))
        DeviceStore.devices
            .filter { editing == null || (it.id != editing.id && !PairDoors.sameAddress(it.address, editing.address)) }
            .forEach { availablePairDoors.add(SpinnerItem(it.name, null, it.address, it.name)) }
        val current = editing?.pairAddress
        pairDoor.value = if (current == null) 0 else {
            availablePairDoors.indexOfFirst { it.backingKey != null && PairDoors.sameAddress(it.backingKey, current) }
                .takeIf { it > 0 }
                ?: availablePairDoors.size.also { availablePairDoors.add(SpinnerItem(current, null, current, current)) }
        }
    }

    /** The chosen pair door's address; null for none. */
    private fun chosenPairAddress(): String? = availablePairDoors.getOrNull(pairDoor.value ?: 0)?.backingKey


    var refreshActions = MutableLiveData(true)

    val deviceTypeListener = object : LSpinnerListener {
        override fun onItemSelected(position: Int) {
            deviceType.value = position
        }
    }

    val actionsMethodListener = object : LSpinnerListener {
        override fun onItemSelected(position: Int) {
            actionsMethod.value = position
        }
    }

    val pairDoorListener = object : LSpinnerListener {
        override fun onItemSelected(position: Int) {
            pairDoor.value = position
        }
    }

    init {

        availableDeviceTypes.add(SpinnerItem("device_type_select_prompt"))
        // A camera door comes from the site (it needs its video link): not one to add by hand.
        availableDeviceTypes.addAll(DeviceTypes.deviceTypes.filterNot { CameraAddress.isCameraType(it.backingKey) })

        availableMethodTypes.add(SpinnerItem("action_method_prompt"))
        availableMethodTypes.addAll(ActionsMethodTypes.spinnerItems)

        availableActionTypes.add(SpinnerItem("action_prompt"))
        availableActionTypes.addAll(ActionTypes.spinnerItems)

        actionBindings.value = ArrayList()

        fillPairDoors(null)
    }

    fun valid(): Boolean {
        if (name.second.value != true || zoomArea.second.value == false) return false
        if (isCamera.value == true) return true
        return (address.second.value == true) && (alternativeAddress.second.value ?: true)
    }

    /** The zoom area as stored ([ZoomArea]'s form, cut to fit the picture); null for none. */
    private fun chosenZoomArea(): String? = ZoomArea.parse(zoomArea.first.value?.trim()?.takeIf { it.isNotEmpty() })?.toString()

    fun saveDevice(): Boolean {
        if (!valid())
            return false
        actionsViewModels.forEach {
            if (!it.valid())
                return false
        }

        // Several alternatives are separated by commas: each gets sip: when it has no scheme.
        val altAddressValue = SipAddressList.normalize(alternativeAddress.first.value)

        if (device == null) {
            device = Device(
                if (deviceType.value == 0) null else availableDeviceTypes.get(deviceType.value!!).backingKey,
                name.first.value!!,
                if (address.first.value!!.startsWith("sip:") || address.first.value!!.startsWith("sips:")) address.first.value!! else "sip:${address.first.value}",
                if (actionsMethod.value == 0) null else availableMethodTypes.get(actionsMethod.value!!).backingKey,
                ArrayList(),
                false,
                altAddressValue,
                chosenPairAddress(),
                zoomArea = chosenZoomArea(),
                startZoomed = startZoomed.value == true && chosenZoomArea() != null
            )
            actionsViewModels.forEach {
                if (it.notEmpty())
                    device?.actions?.add(
                        Action(
                            availableActionTypes.get(it.type.value!!).backingKey,
                            it.code.first.value!!,
                            it.method,
                            it.icon,
                            it.label
                        )
                    )
            }
            DeviceStore.persistDevice(device!!)
        } else {
            device?.takeIf { it.isCamera() }?.also {
                // A camera: its name and zoom only (type, address, video link and buttons stay the site's).
                it.name = name.first.value!!
                it.zoomArea = chosenZoomArea()
                it.startZoomed = startZoomed.value == true && it.zoomArea != null
                it.pairAddress = chosenPairAddress()
                DeviceStore.saveLocalDevices()
                return true
            }
            device?.also {
                it.zoomArea = chosenZoomArea()
                it.startZoomed = startZoomed.value == true && it.zoomArea != null
                it.type =
                    if (deviceType.value == 0) null else availableDeviceTypes.get(deviceType.value!!).backingKey
                it.name = name.first.value!!
                it.address =  if (address.first.value!!.startsWith("sip:") || address.first.value!!.startsWith("sips:")) address.first.value!! else "sip:${address.first.value}"
                it.alternativeAddress = altAddressValue
                it.pairAddress = chosenPairAddress()
                it.actionsMethodType =
                    if (actionsMethod.value == 0) null else availableMethodTypes.get(actionsMethod.value!!).backingKey
                it.actions = ArrayList()
                actionsViewModels.forEach { action ->
                    if (action.notEmpty())
                        it.actions?.add(
                            Action(
                                availableActionTypes.get(action.type.value!!).backingKey,
                                action.code.first.value!!,
                                action.method,
                                action.icon,
                                action.label
                            )
                        )
                }
            }
            DeviceStore.saveLocalDevices()
        }

        return true
    }

    fun addAction(action: Action?, binding: ItemActionEditBinding) {
        val actionViewModel = DeviceEditorActionViewModel(this, binding, MutableLiveData(actionsViewModels.size + 1))
        action?.also {
            actionViewModel.code.first.value = action.code
            actionViewModel.method = action.method
            actionViewModel.icon = action.icon
            actionViewModel.label = action.label
            actionViewModel.type.value = indexByBackingKey(action.type, availableActionTypes)
            if (action.isSite() || PairDoors.isSwitch(action)) {
                actionViewModel.codeKept.value = true
                actionViewModel.code.second.value = true
            }
        }
        actionsViewModels.add(actionViewModel)
        bindAction(binding,actionViewModel)
        refreshActions.postValue(true)
    }

    fun bindAction(binding: ItemActionEditBinding, actionViewModel:DeviceEditorActionViewModel) {
        binding.setVariable(BR.actionmodel, actionViewModel)
        binding.setVariable(BR.validators, ValidatorFactory.Companion)
        actionViewModel.binding = binding
        actionBindings.value?.add(binding)
        refreshActions.postValue(true)
    }

    /** Everything the editor can change, to tell whether leaving would lose edits. */
    fun editedState(): String = listOf(
        name.first.value, address.first.value, alternativeAddress.first.value, zoomArea.first.value,
        startZoomed.value, deviceType.value, actionsMethod.value, chosenPairAddress(),
        actionsViewModels.joinToString("|") { "${it.type.value}:${it.code.first.value}" }
    ).joinToString("\n")

    fun removeActionViewModel(viewModel: DeviceEditorActionViewModel) {
        actionsViewModels.remove(viewModel)
        actionBindings.value?.remove(viewModel.binding)
        refreshActions.postValue(true)
    }

}
