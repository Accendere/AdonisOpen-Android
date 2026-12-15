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

import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Rect
import androidx.activity.OnBackPressedCallback
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.databinding.DataBindingUtil
import androidx.databinding.ViewDataBinding
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.navArgs
import org.linhome.GenericFragment
import org.linhome.R
import org.linhome.customisation.Texts
import org.linhome.customisation.Theme
import org.linhome.databinding.FragmentDeviceEditBinding
import org.linhome.databinding.ItemActionEditBinding
import org.linhome.entities.Action
import org.linhome.store.DeviceStore
import org.linhome.ui.validators.ValidatorFactory
import org.linhome.utils.DialogUtil

class DeviceEditorFragment : GenericFragment() {


    lateinit var model: DeviceEditorViewModel
    val args: DeviceEditorFragmentArgs by navArgs()
    lateinit var binding: FragmentDeviceEditBinding
    /** The fields as the editor opened (see [DeviceEditorViewModel.editedState]). */
    private var startState: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {


        binding = FragmentDeviceEditBinding.inflate(inflater, container, false)
        binding.lifecycleOwner = this

        model = ViewModelProvider(this).get(DeviceEditorViewModel::class.java)
        binding.model = model
        binding.validators = ValidatorFactory.Companion

        binding.addaction.setOnClickListener {
            addAction(null)
        }

        model.device = args.device
        if (model.device == null && model.address.first.value.isNullOrEmpty()) {
            arguments?.getString("address")?.let { prefillAddress ->
                model.address.first.value = prefillAddress
                model.address.second.value = true
            }
        }

        if (model.actionsViewModels.isEmpty()) {
            if (model.device == null) {
                addAction(null)
            } else {
                model.device!!.actions?.forEach {
                    addAction(it)
                }
            }
        }

        binding.delete.setOnClickListener {
            DialogUtil.confirm(
                "delete_device_confirm_message",
                { _: DialogInterface, _: Int ->
                    model.device?.let { it1 -> DeviceStore.removeDevice(it1) }
                    mainactivity.navController.navigate(R.id.device_deleted)
                }, model.device?.name
            )
        }

        // The trash icon in white, on the orange button.
        binding.delete.binding.icon.setColorFilter(Color.WHITE)

        // Leaving with the phone's back asks first when something was changed.
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (startState == null || model.editedState() == startState) {
                    leave()
                    return
                }
                DialogUtil.confirm(
                    "device_edit_discard_confirm_message",
                    { _: DialogInterface, _: Int -> leave() },
                    confirmTextKey = "device_edit_discard",
                    cancelTextKey = "device_edit_keep_editing"
                )
            }

            private fun leave() {
                isEnabled = false
                mainactivity.navController.navigateUp()
            }
        })
        binding.root.post { if (startState == null) startState = model.editedState() }

        model.refreshActions.observe(viewLifecycleOwner, Observer { refresh ->
            for ((index, actionViewModel) in model.actionsViewModels.withIndex()) {
                actionViewModel.displayIndex.value = index+1
            }
        })

        return binding.root
    }

    private fun addAction(action: Action?) {
        val binding = DataBindingUtil.inflate<ViewDataBinding>(
            LayoutInflater.from(requireContext()),
            R.layout.item_action_edit,
            null,
            false
        ) as ItemActionEditBinding
        binding.lifecycleOwner = this
        model.addAction(action, binding)
    }

    private fun rebindActions() {
        model.actionBindings.value?.clear()
        model.actionsViewModels.forEach {
            val binding = DataBindingUtil.inflate<ViewDataBinding>(
                LayoutInflater.from(requireContext()),
                R.layout.item_action_edit,
                null,
                false
            ) as ItemActionEditBinding
            binding.lifecycleOwner = this
            model.bindAction(binding,it)
        }
    }

    override fun onToolbarRightButtonClicked() {
        binding.name.validate()
        binding.address.validate()
        model.actionsViewModels.forEach {
            if (it.type.value != 0 && it.codeKept.value != true)
                it.binding.code.validate()
        }
        DeviceStore.findDeviceByAddress(model.address.first.value)?.also {
            if (args.device?.id != it.id) {
                binding.address.setError(
                    Texts.get(
                        "device_address_already_exists",
                        "${it.name}"
                    )
                )
                return
            }
        }
        if (model.saveDevice()) {
            mainactivity.navController.navigateUp()
        } else {
            showFirstError()
        }
    }

    /** Scrolls to the first field that stops the save, which may be far below what is on screen. */
    private fun showFirstError() {
        val wrong = buildList<View> {
            if (model.name.second.value != true) add(binding.name)
            if (model.isCamera.value != true && model.address.second.value != true) add(binding.address)
            if (model.isCamera.value != true && model.alternativeAddress.second.value == false) binding.alternativeAddress?.let { add(it) }
            if (model.zoomArea.second.value == false) binding.zoomArea?.let { add(it) }
            model.actionsViewModels.filter { !it.valid() }.forEach { add(it.binding.code) }
        }.firstOrNull { it.isShown } ?: return
        val r = Rect()
        wrong.getDrawingRect(r)
        (binding.root as ViewGroup).offsetDescendantRectToMyCoords(wrong, r)
        (binding.root as android.widget.ScrollView).smoothScrollTo(0, maxOf(0, r.top - 120))
    }

    override fun onToolbarLeftButtonClicked() {
        mainactivity.navController.navigateUp()
    }

    override fun onResume() {
        super.onResume()

        Theme.setIcon("icons/save", mainactivity.binding.appbar.toolbarRightButtonImage)
        Theme.setIcon("icons/cancel", mainactivity.binding.appbar.toolbarLeftButtonImage)
        mainactivity.binding.appbar.toolbarLeftButtonTitle.text = Texts.get("cancel")
        mainactivity.binding.appbar.toolbarRightButtonTitle.text = Texts.get("save")

        mainactivity.pauseNavigation()

        mainactivity.toolbarViewModel.rightButtonVisible.value = true
        mainactivity.toolbarViewModel.leftButtonVisible.value = true

        rebindActions()
    }

}
