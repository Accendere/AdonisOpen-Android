package org.linhome.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linhome.entities.Action
import org.linhome.utils.SettingsMerge.Apply
import org.linhome.utils.SettingsMerge.Ask
import org.linhome.utils.SettingsMerge.AskReason
import org.linhome.utils.SettingsMerge.Door
import org.linhome.utils.SettingsMerge.Owner
import org.linhome.utils.SettingsMerge.Phone
import org.linhome.utils.SettingsMerge.PhoneDoor
import org.linhome.utils.SettingsMerge.Record
import org.linhome.utils.SettingsMerge.Setup
import org.linhome.webhooks.WebhookConfig

class SettingsMergeTest {
    private val sip = AdonisSipConfig("ana", "pw", "sip.example", proxy = "proxy.example:5061", transport = "tls")
    private val account = CurrentSip("ana", "sip.example", "proxy.example:5061", "tls", "pw")
    private val hook = WebhookConfig("https://site.example/h", "ana", "tok", events = setOf("poll", "door_action"))

    private fun door(
        name: String, user: String, code: String = "1", alternative: String? = null, type: String = "device_video_intercom",
        webrtc: String? = null, method: String = "method_dtmf_sip_info", zoom: String? = null, buttons: Boolean = true
    ): Door {
        val address = if (user.startsWith("camera:")) user else "sip:$user@sip.example"
        val actions = if (buttons) listOf(Action("action_open_door", code)) else emptyList()
        return Door(
            CurrentDevice(name, address, alternative, method, actions.map { it.type!! to it.code }, type, null, webrtc, zoom),
            actions, sentAddress = user
        )
    }

    private val front = door("Front", "front")
    private val garage = door("Garage", "garage")
    private val before = Setup(sip, listOf(front, garage), hook)

    private fun phone(vararg doors: Door, sip: CurrentSip? = account, webhook: WebhookConfig? = hook) =
        Phone(sip, doors.map { PhoneDoor(it, Owner.THIS_SITE) }, webhook)

    private fun Door.with(change: CurrentDevice.() -> CurrentDevice) = copy(stored = stored.change())

    private fun merge(new: Setup, phone: Phone = phone(front, garage), record: Record? = Record(before)): Apply =
        SettingsMerge.merge(record, phone, new) as Apply

    private fun ask(new: Setup, phone: Phone = phone(front, garage), record: Record? = Record(before)): AskReason? =
        (SettingsMerge.merge(record, phone, new) as? Ask)?.reason

    // --- No own changes ---

    @Test
    fun theSameSetupChangesNothing() {
        val result = merge(before)
        assertTrue(result.changesNothing)
        assertFalse(result.noticeable)
    }

    @Test
    fun withNoOwnChangesTheSitesChangesAreTaken() {
        val renamed = door("Main door", "front", code = "9")
        val result = merge(before.copy(doors = listOf(renamed, garage)))
        assertEquals(1, result.writes.size)
        assertEquals(renamed, result.writes[0].door)
        assertEquals(0, result.writes[0].replaces)
        assertEquals(listOf("name", "actions"), result.writes[0].differences)
        assertTrue(result.noticeable)
        assertNull("the account is not touched", result.sip)
        assertNull("nor the webhooks", result.webhook)
    }

    // --- Own changes ---

    @Test
    fun anOwnNameStaysWhenTheSiteChangedSomethingElse() {
        val mine = front.with { copy(name = "My door") }
        val result = merge(before.copy(doors = listOf(door("Front", "front", code = "9"), garage)), phone(mine, garage))
        val written = result.writes.single().door
        assertEquals("My door", written.stored.name)
        assertEquals("9", written.actions.single().code)
    }

    @Test
    fun anOwnNameStaysWhenNothingChangedOnTheSite() {
        assertTrue(merge(before, phone(front.with { copy(name = "My door") }, garage)).changesNothing)
    }

    @Test
    fun theSiteWinsWhenItChangedTheSameField() {
        val mine = front.with { copy(name = "My door", method = "method_sip_message") }
        val written = merge(before.copy(doors = listOf(door("Main door", "front"), garage)), phone(mine, garage)).writes.single().door.stored
        assertEquals("Main door", written.name)
        assertEquals("another own field stays", "method_sip_message", written.method)
    }

    @Test
    fun buttonsTheyRemovedStayRemoved() {
        val mine = door("Front", "front", buttons = false)
        val written = merge(before.copy(doors = listOf(door("Main door", "front"), garage)), phone(mine, garage)).writes.single().door
        assertEquals(emptyList<Action>(), written.actions)
        assertEquals(emptyList<Pair<String, String?>>(), written.stored.actions)
    }

    @Test
    fun anOwnAddressStays() {
        val mine = door("Front", "1234")
        val result = merge(before.copy(doors = listOf(door("Front", "front", code = "9"), garage)), phone(mine, garage))
        assertEquals("sip:1234@sip.example", result.writes.single().door.stored.address)
        assertEquals(emptyList<Int>(), result.removals)
    }

    @Test
    fun aPreviewCameraIsAlwaysTheSites() {
        // Not editable on the phone: a phone without it (set up by an older app) is not the person's choice.
        val withCamera = door("Front", "front", webrtc = "https://cam.example/1")
        val setup = before.copy(doors = listOf(withCamera, garage))
        assertEquals("https://cam.example/1", merge(setup, record = Record(setup)).writes.single().door.stored.webrtc)
    }

    @Test
    fun ofACameraOnlyWhatTheEditorChangesIsTheirs() {
        val camera = door("Yard", "camera:1", code = "1", type = "device_camera_stream", webrtc = "https://cam.example/1")
        val setup = Setup(sip, listOf(camera), hook, camerasListed = true)
        val mine = camera.with { copy(name = "My yard", zoomArea = "0,0,50,50", actions = emptyList()) }.copy(actions = emptyList())
        val written = merge(setup, phone(mine), Record(setup)).writes.single().door
        assertEquals("My yard", written.stored.name)
        assertEquals("0,0,50,50", written.stored.zoomArea)
        assertEquals(1, written.actions.size)
    }

    // --- Doors that come and go ---

    @Test
    fun aNewDoorIsAdded() {
        val side = door("Side", "side")
        val result = merge(before.copy(doors = listOf(front, garage, side)))
        assertEquals(side, result.writes.single().door)
        assertNull(result.writes.single().replaces)
        assertTrue(result.noticeable)
    }

    @Test
    fun aDoorTheSiteRemovedLeavesEvenWhenRenamedHere() {
        val result = merge(before.copy(doors = listOf(front)), phone(front, garage.with { copy(name = "Cars") }))
        assertEquals(listOf(1), result.removals)
        assertTrue(result.noticeable)
    }

    @Test
    fun aDoorTheSiteRemovedStaysWhenThePersonGaveItAnotherAddress() {
        assertEquals(emptyList<Int>(), merge(before.copy(doors = listOf(front)), phone(front, door("Garage", "555"))).removals)
    }

    @Test
    fun aSetupWithoutADoorListRemovesNone() {
        assertTrue(merge(before.copy(doors = emptyList(), doorsListed = false)).changesNothing)
    }

    @Test
    fun doorsAddedByHandStay() {
        val phone = Phone(account, listOf(PhoneDoor(front, Owner.THIS_SITE), PhoneDoor(garage, Owner.THIS_SITE), PhoneDoor(door("Shed", "shed"), Owner.NO_SITE)), hook)
        assertEquals(listOf(1), merge(before.copy(doors = listOf(front)), phone).removals)
    }

    @Test
    fun aDeletedDoorStaysDeletedWhateverTheSiteChangesInIt() {
        assertTrue(merge(before, phone(front)).changesNothing)
        assertTrue(merge(before.copy(doors = listOf(front, door("Garage 2", "garage", code = "9"))), phone(front)).changesNothing)
        // Another address under the same name is still that door.
        assertTrue(merge(before.copy(doors = listOf(front, door("Garage", "garage-new"))), phone(front)).changesNothing)
    }

    @Test
    fun aDoorWithAnotherNameAndAddressThanTheDeletedOneIsNew() {
        val result = merge(before.copy(doors = listOf(front, door("Gate", "gate"))), phone(front))
        assertEquals("Gate", result.writes.single().door.stored.name)
    }

    @Test
    fun aDoorThatMovedToAnotherAddressIsReplacedNotDoubled() {
        val moved = door("Front", "front-new")
        val result = merge(before.copy(doors = listOf(moved, garage)))
        assertEquals(0, result.writes.single().replaces)
        assertEquals(moved, result.writes.single().door)
        assertEquals(emptyList<Int>(), result.removals)
    }

    @Test
    fun camerasLeaveOnlyWithACameraList() {
        val camera = door("Yard", "camera:1", type = "device_camera_stream")
        val had = Record(before.copy(doors = listOf(front, garage, camera), camerasListed = true))
        val phone = phone(front, garage, camera)
        assertEquals(emptyList<Int>(), merge(before, phone, had).removals)
        assertEquals(listOf(2), merge(before.copy(camerasListed = true), phone, had).removals)
        assertEquals("a listed camera stays", emptyList<Int>(), merge(had.setup, phone, had).removals)
        assertEquals("one with no record too", listOf(2), merge(before.copy(camerasListed = true), phone, null).removals)
    }

    @Test
    fun anotherSitesDoorsAreLeftAlone() {
        val phone = Phone(account, listOf(PhoneDoor(front, Owner.THIS_SITE), PhoneDoor(garage, Owner.OTHER_SITE)), hook)
        // Same name and address, another site's: not written, not removed.
        assertTrue(merge(Setup(sip, listOf(front, door("Garage", "garage", code = "9")), hook), phone, null).changesNothing)
        assertTrue(merge(before.copy(doors = listOf(front)), phone).changesNothing)
    }

    // --- Left out on the import screen ---

    @Test
    fun partsLeftOutStayOutAndAreStillReported() {
        val other = CurrentSip("bruno", "sip.example", null, "udp", "x")
        val old = WebhookConfig("https://other.example/h", "ana", "old", events = setOf("state"))
        val record = Record(before, skippedSip = true, skippedWebhook = true, skippedDoors = listOf("garage"))
        val result = merge(before.copy(doors = listOf(door("Main door", "front"), garage)), phone(front, sip = other, webhook = old), record)
        assertEquals(listOf("Main door"), result.writes.map { it.door.stored.name })
        assertNull(result.sip)
        assertNull(result.webhook)
        assertTrue(result.skippedSip)
        assertTrue(result.skippedWebhook)
        assertEquals(listOf("garage"), result.skippedDoors)
    }

    @Test
    fun aLeftOutChangeOfADoorStaysOut() {
        // They kept the old button when importing; the site then changes the name only.
        val record = Record(before.copy(doors = listOf(door("Front", "front", code = "9"), garage)), skippedDoors = listOf("front"))
        val result = merge(before.copy(doors = listOf(door("Main door", "front", code = "9"), garage)), phone(front, garage), record)
        assertEquals("1", result.writes.single().door.actions.single().code)
        assertEquals("Main door", result.writes.single().door.stored.name)
        assertEquals(listOf("front"), result.skippedDoors)
    }

    // --- No record ---

    @Test
    fun withNoRecordTheSitesSettingsAreTaken() {
        val result = merge(before, phone(front.with { copy(name = "My door") }), record = null)
        assertEquals(listOf("Front", "Garage"), result.writes.map { it.door.stored.name })
        assertEquals(listOf(0, null), result.writes.map { it.replaces })
    }

    @Test
    fun withNoRecordAnotherAccountStillAsks() {
        assertEquals(AskReason.OTHER_ACCOUNT, ask(before, phone(front, sip = account.copy(username = "bruno")), record = null))
    }

    // --- The account ---

    @Test
    fun anotherAccountAsks() {
        assertEquals(AskReason.OTHER_ACCOUNT, ask(before.copy(sip = sip.copy(username = "ana2"))))
        assertEquals(AskReason.OTHER_ACCOUNT, ask(before.copy(sip = sip.copy(domain = "other.example"))))
        assertEquals(AskReason.NO_ACCOUNT, ask(before, phone(front, garage, sip = null)))
    }

    @Test
    fun anAccountOfAnotherSiteKeptBeforeIsKeptWithoutAsking() {
        val result = merge(before.copy(sip = sip.copy(password = "new")), phone(front, garage, sip = account.copy(username = "bruno")))
        assertNull(result.sip)
    }

    @Test
    fun aNewPasswordIsTakenAndNothingElseOfTheAccountTouched() {
        val update = merge(before.copy(sip = sip.copy(password = "new"))).sip!!
        assertEquals("new", update.newPassword)
        assertFalse(update.connectionChanged)
    }

    @Test
    fun anOwnTransportStaysWhenTheProxyChanges() {
        val mine = account.copy(transport = "tcp")
        val update = merge(before.copy(sip = sip.copy(proxy = "new.example")), phone(front, garage, sip = mine)).sip!!
        assertEquals("new.example", update.proxy)
        assertEquals("tcp", update.transport)
        assertTrue(update.connectionChanged)
        assertNull(update.newPassword)
        assertTrue("kept with nothing new from the site", merge(before, phone(front, garage, sip = mine)).changesNothing)
    }

    @Test
    fun anOwnPasswordStaysUntilTheSiteChangesIt() {
        val mine = account.copy(password = "mine")
        assertNull(merge(before, phone(front, garage, sip = mine)).sip)
        assertEquals("new", merge(before.copy(sip = sip.copy(password = "new")), phone(front, garage, sip = mine)).sip!!.newPassword)
    }

    @Test
    fun aPasswordThatCantBeReadIsOnlyWrittenWhenTheSiteChangedIt() {
        val unreadable = phone(front, garage, sip = account.copy(password = null))
        assertNull(merge(before, unreadable).sip)
        assertEquals("new", merge(before.copy(sip = sip.copy(password = "new")), unreadable).sip!!.newPassword)
    }

    @Test
    fun anotherDisplayNameIsNoChange() {
        assertTrue(merge(before.copy(sip = sip.copy(displayName = "Ana B."))).changesNothing)
    }

    @Test
    fun aSetupOfDoorsOnlyLeavesTheAccountAndTheWebhooks() {
        assertTrue(merge(before.copy(sip = null, webhook = null)).changesNothing)
    }

    // --- The webhooks ---

    @Test
    fun anotherWebhookHostAsks() {
        assertEquals(AskReason.OTHER_WEBHOOK_HOST, ask(before.copy(webhook = hook.copy(baseUrl = "https://other.example/h"))))
        assertEquals(AskReason.NO_WEBHOOKS, ask(before.copy(webhook = null)))
    }

    @Test
    fun anotherPathOrKeyOnTheSameHostIsTaken() {
        val new = hook.copy(baseUrl = "https://site.example/h2", token = "tok2")
        val result = merge(before.copy(webhook = new))
        assertEquals(new, result.webhook)
        assertFalse("the person sees none of it", result.noticeable)
    }

    @Test
    fun eventsSwitchedOffHereStayOffUntilTheSiteChangesItsList() {
        val mine = hook.copy(events = setOf("poll"), siteEvents = hook.events, editedLocally = true)
        assertTrue(merge(before, phone(front, garage, webhook = mine)).changesNothing)

        val kept = merge(before.copy(webhook = hook.copy(token = "tok2")), phone(front, garage, webhook = mine)).webhook!!
        assertEquals("tok2", kept.token)
        assertEquals(setOf("poll"), kept.events)
        assertEquals(hook.events, kept.askedBySite)
        assertTrue(kept.editedLocally)

        val wins = merge(before.copy(webhook = hook.copy(events = setOf("poll", "call_summary"))), phone(front, garage, webhook = mine)).webhook!!
        assertEquals(setOf("poll", "call_summary"), wins.events)
        assertFalse(wins.editedLocally)
    }
}
