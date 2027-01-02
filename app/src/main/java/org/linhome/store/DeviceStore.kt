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

package org.linhome.store

import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import org.linhome.LinhomeApplication
import org.linhome.LinhomeApplication.Companion.corePreferences
import org.linhome.entities.Action
import org.linhome.entities.Device
import org.linhome.entities.LinhomeAccount
import org.linhome.linphonecore.extensions.getString
import org.linhome.linphonecore.extensions.isValid
import org.linhome.store.StorageManager.devicesXml
import org.linhome.utils.CameraAddress
import org.linhome.utils.PairDoors
import org.linhome.utils.SipAddressList
import org.linphone.core.Address
import org.linphone.core.Config
import org.linphone.core.ConfiguringState
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.FriendList
import org.linphone.core.FriendListListenerStub
import org.linphone.core.GlobalState
import org.linphone.mediastream.Log

object DeviceStore {

    private lateinit var devicesConfig: Config

    var devices: ArrayList<Device> =  ArrayList()

    val local_devices_fl_name = "local_devices"

    var storageMigrated = false

    /** The doors were read from storage: before that, [devices] is empty and says nothing. */
    private var loaded = false

    var serverFriendList: FriendList? = null

    var mutableDevices: MutableLiveData<ArrayList<Device>>? = null
    var syncFailed: MutableLiveData<Boolean>? = null

    private val  serverFriendListListener: FriendListListenerStub = object : FriendListListenerStub() {
        override fun onSyncStatusChanged(
            friendList: FriendList,
            status: FriendList.SyncStatus?,
            message: String?
        ) {
            Log.i("[DeviceStore] remote list onSyncStatusChanged ${friendList.displayName} ${status} ${message}")
            if (status == FriendList.SyncStatus.Successful) {
                readDevicesFromFriends()
            }
            if (status == FriendList.SyncStatus.Failure) {
                syncFailed?.value = true
            }
        }
    }


    private val coreListener: CoreListenerStub = object : CoreListenerStub() {

        override fun onGlobalStateChanged(core: Core, state: GlobalState?, message: String) {
            if (state == GlobalState.On) {
                core.friendsDatabasePath = LinhomeApplication.instance.applicationContext.filesDir.absolutePath+"/devices.db"
                if (core.getFriendListByName(local_devices_fl_name) == null) {
                    val localDevicesFriendList = core.createFriendList()
                    localDevicesFriendList?.displayName = local_devices_fl_name
                    core.addFriendList(localDevicesFriendList)
                }
            }
            GlobalScope.launch(context = Dispatchers.Main) { // Leave one cycle to the core to create the friend list
                if (!storageMigrated) {
                    migrateFromXmlStorage()
                } else {
                    readDevicesFromFriends()
                }
                if (state == GlobalState.On) loaded = true
            }
        }
        override fun onConfiguringStatus(core: Core, status: ConfiguringState?, message: String?) {
            if (status == ConfiguringState.Successful) {
                readDevicesFromFriends()
            }
        }
        override fun onFriendListCreated(core: Core, friendList: FriendList) {
            Log.i("[DeviceStore] friend list created. ${friendList.displayName}")
            if (corePreferences.vcardListUrl.equals(friendList.displayName) && serverFriendList == null) {
                serverFriendList = friendList
                friendList.addListener(serverFriendListListener)
            }
            if (core.globalState == GlobalState.On) {
                Log.i("[DeviceStore] friend list created. ${friendList.displayName}")
                readDevicesFromFriends()
            }
        }
        override fun onFriendListRemoved(core: Core, friendList: FriendList) {
            Log.i("[DeviceStore] friend list removed. ${friendList.displayName}")
            if (corePreferences.vcardListUrl.equals(friendList.displayName)) {
                serverFriendList = null
                friendList.removeListener(serverFriendListListener)
                readDevicesFromFriends()
            }
        }
    }

    fun migrateFromXmlStorage() {
        val core = LinhomeApplication.coreContext.core
        storageMigrated = true
        if (!devicesXml.exists()) {
            Log.i("[DeviceStore] no xml migration storage to perform")
            return
        }
        devicesConfig = Factory.instance().createConfig(null)
        devicesConfig.loadFromXmlFile(devicesXml.absolutePath)
        devices = readFromXml()
        saveLocalDevices()
        readDevicesFromFriends()
        devicesXml.delete()
        fetchVCards()
        Log.i("[DeviceStore] migration done")
    }

    fun fetchVCards() {
        Log.i("[DeviceStore] fetchVCards")
        val core = LinhomeApplication.coreContext.core
        val isLinhomeAccount =
            !core.accountList.filter { it.params?.idkey != LinhomeAccount.PUSH_GW_ID_KEY }
                .isEmpty() && core.accountList.filter { it.params?.idkey != LinhomeAccount.PUSH_GW_ID_KEY }
                .first()?.params?.domain == LinhomeApplication.corePreferences.loginDomain
        if (isLinhomeAccount) {
            Log.i("[DeviceStore] fetching vCards")
            core.config?.setString(
                "misc",
                "contacts-vcard-list",
                "https://subscribe.linhome.org/contacts/vcard"
            )
            core.config?.sync()
            core.stop()
            core.start()
        } else
            Log.i("[DeviceStore] No vards to fetch, as account not from the main domain ${LinhomeApplication.corePreferences.loginDomain}")
    }

    init {
        LinhomeApplication.coreContext.core.addListener(coreListener)
    }

    fun readDevicesFromFriends() {
        devices = ArrayList<Device>()
        LinhomeApplication.coreContext.core.getFriendListByName(local_devices_fl_name)?.friends?.forEach { friend ->
            val card = friend.vcard
            if (card != null && card.isValid()) {
                devices.add(Device(card, false))
                Log.i("[DeviceStore] added local device : ${friend.vcard?.asVcard4String()} ")
            } else {
                Log.e("[DeviceStore] unable to create device from card (card is null or invdalid) : ${friend.vcard?.asVcard4String()} ")
            }
        }
        serverFriendList?.friends?.forEach { friend ->
            Log.i("[DeviceStore] Found remote friend  : ${friend.name} ")
            val card = friend.vcard
            if (card != null && card.isValid()) {
                val device = Device(card!!, true)
                if (devices.filter { it.address == device.address }.isEmpty())
                    devices.add(device)
                Log.i("[DeviceStore] added remote device : ${friend.vcard?.asVcard4String()} ")
            } else {
                Log.e("[DeviceStore] received invalid or malformed vCard from remote : ${friend.vcard?.asVcard4String()} ")
            }
        }
        devices.sortWith(compareBy({ it.name }, { it.address }))
        mutableDevices?.value = devices
        // After the update to sites: the doors already on the phone join the upgraded site (once).
        org.linhome.sites.Sites.onDoorsRead(devices.map { it.address }, settled = false)
    }

    fun readFromXml(): ArrayList<Device> {
        val result = ArrayList<Device>()
        devicesConfig.sectionsNamesList.forEach {
            val actions = ArrayList<Action>()
            devicesConfig.getString(it, "actions", null)
                ?.also { // Actions are type1,code1|type2,code2 ...
                    it.split("|").forEach {
                        actions.add(Action(it.split(",").first(), it.split(",").last()))
                    }
                }
            result.add(
                Device(
                    it,
                    devicesConfig.getString(it, "type", null),
                    devicesConfig.getString(it, "name", nonNullDefault = "missing"),
                    devicesConfig.getString(it, "address", nonNullDefault = "missing"),
                    devicesConfig.getString(it, "actions_method_type", null),
                    actions,
                    false
                )
            )
        }
        result.sortWith(compareBy({ it.name }, { it.address }))
        return result
    }

    fun saveLocalDevices() {
        val core = LinhomeApplication.coreContext.core
        core.getFriendListByName(local_devices_fl_name)?.friends?.forEach {
            core.getFriendListByName(local_devices_fl_name)?.removeFriend(it)
        }

        devices.sortWith(compareBy({ it.name }, { it.address }))
        devices.forEach { device ->
            val friend = device.friend
            if (!device.isRemotelyProvisionned) {
                var localDevicesFriendList = core.getFriendListByName(local_devices_fl_name)
                if (localDevicesFriendList == null) {
                    Log.w("[DeviceStore] could not retrieve local friend list, creating a new one.")
                    localDevicesFriendList = core.createFriendList()
                    localDevicesFriendList.displayName = local_devices_fl_name
                    core.addFriendList(localDevicesFriendList)
                }
                val addResult = localDevicesFriendList.addFriend(friend)
                if (addResult != FriendList.Status.OK)
                    Log.e("[DeviceStore] unable to save device to local friend list. status : $addResult")
            }
        }
        mutableDevices?.postValue(devices)
    }

    /** Waits until the doors are read (the app may just have started); false when they aren't in [timeoutMs]. Main thread. */
    suspend fun awaitLoaded(timeoutMs: Long = 10_000L): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            while (!loaded || LinhomeApplication.coreContext.core.globalState != GlobalState.On) kotlinx.coroutines.delay(100)
            true
        } ?: false

    /**
     * Saves doors already changed in place (so a screen showing one keeps a door of the list), with [added] in and
     * [removed] out, in one go. True when every door of the list reads back from storage. Main thread.
     */
    fun saveChanges(added: List<Device>, removed: List<Device>): Boolean {
        removed.forEach { device ->
            device.thumbNail.takeIf { it.exists() }?.delete()
            devices.removeAll { it === device }
        }
        devices.addAll(added)
        saveLocalDevices()
        val stored = LinhomeApplication.coreContext.core.getFriendListByName(local_devices_fl_name)?.friends.orEmpty()
            .mapNotNull { friend -> friend.vcard?.takeIf { it.isValid() }?.let { Device(it, false).address } }
        return devices.filterNot { it.isRemotelyProvisionned }
            .all { device -> stored.any { PairDoors.sameAddress(it, device.address) } }
    }

    fun persistDevice(device: Device) {
        // The list is loaded by now: settle the upgrade's doors before this one, which isn't one of them.
        org.linhome.sites.Sites.onDoorsRead(devices.map { it.address }, settled = true)
        devices.add(device)
        saveLocalDevices()
        mutableDevices?.postValue(devices)
    }

    fun removeDevice(device: Device) {
        device.thumbNail.also {
            if (it.exists())
                it.delete()
        }
        devices.remove(device)
        saveLocalDevices()
        mutableDevices?.postValue(devices)
    }

    /**
     * The door calling from [address]. Camera doors are never matched: they don't call (their card's SIP address is
     * only a placeholder).
     */
    fun findDeviceByAddress(address: Address): Device? {
        CameraAddress.sipDoors(devices, { it.address }, { it.type }).forEach {
            val deviceAddress = LinhomeApplication.coreContext.core.createAddress(it.address)
            if (deviceAddress?.username == address.username && deviceAddress?.domain == address.domain)
                return it
            // Every entry of the alternative list (a 2N calls from its Linhome and its PBX account).
            val matchesAlternative = SipAddressList.matches(it.alternativeAddress, address.username, address.domain) { entry ->
                LinhomeApplication.coreContext.core.createAddress(entry)?.let { alt -> alt.username to alt.domain }
            }
            if (matchesAlternative)
                return it
        }
        return null
    }

    /** The doors that are SIP doors (camera doors left out): ring check, routing and calls off deal with these only. */
    fun sipDoors(): List<Device> = CameraAddress.sipDoors(devices.toList(), { it.address }, { it.type })

    /** The door (SIP or camera) whose own address is [address], compared like [PairDoors.sameAddress]. */
    fun findByDoorAddress(address: String?): Device? = devices.firstOrNull { PairDoors.sameAddress(it.address, address) }

    /** [device]'s pair door on this phone: the one it names, else one that names it (see [PairDoors.pairOf]). */
    fun pairOf(device: Device): Device? =
        PairDoors.pairOf(device, devices.toList(), { it.address }, { it.pairAddress })

    fun findDeviceByAddress(address: String?): Device? {
        if (CameraAddress.isCamera(address)) return null
        return address?.let { addressString ->
            LinhomeApplication.coreContext.core.createAddress(addressString)
                ?.let { addressAddress ->
                    return findDeviceByAddress(addressAddress)
                }
        }
    }

    fun clearRemoteProvisionnedDevicesUponLogout() {
        serverFriendList?.also { serverFriendList ->
            Log.i("[DeviceStore] removing server friend list (remotely provisionning devices)")
            LinhomeApplication.coreContext.core.removeFriendList(serverFriendList)
            readDevicesFromFriends()
        }
    }

}