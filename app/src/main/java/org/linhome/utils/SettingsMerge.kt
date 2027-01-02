/*
 * Copyright (c) 2026 Adonis Open Contributors.
 *
 * This file is part of Adonis Open (fork of linhome-android).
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
package org.linhome.utils

import org.linhome.entities.Action
import org.linhome.sites.SiteRegistry
import org.linhome.webhooks.WebhookConfig

/**
 * What a pushed setup does to the phone when the app applies it without asking ("Accept new settings from my sites
 * automatically"). Per field it compares three things: the setup last applied from that site ([Record]), the phone
 * now ([Phone]) and the new setup:
 *
 * - what the person changed stays while the site did not change that same field since; when it did, the site wins;
 * - a door the person deleted or left out on the import screen stays out for as long as the new setup has that same
 *   door ([pairUp]: its address, one of its alternative addresses, or its name when its address is gone). A door that
 *   is none of the site's former ones is a new door, and is added;
 * - a door the site took away leaves the phone, unless the person gave it another address;
 * - another site's doors are never touched;
 * - with no record, the site's settings are taken as they are.
 *
 * It asks instead ([Ask]) when the phone would change SIP account, or send its webhooks to another host or nowhere.
 *
 * Only what the app lets the person edit can be their change ([DOOR_EDITS], [CAMERA_EDITS]). When you add a door field
 * they can edit: a record applied by an older app version is read again by the new one, which then knows a field the
 * phone never got, and that looks like the person's change.
 *
 * Plain Kotlin, unit tested; [AdonisProvisioner.applyPushed] reads the phone and carries it out.
 */
object SettingsMerge {

    /** A door in its stored form, with its buttons as the app keeps them ([CurrentDevice.actions] are the same ones). */
    data class Door(
        val stored: CurrentDevice,
        val actions: List<Action>,
        /** The address as the site wrote it, for its report. */
        val sentAddress: String = stored.address
    ) {
        val isCamera: Boolean get() = CameraAddress.isCamera(stored.address)
    }

    enum class Owner { THIS_SITE, NO_SITE, OTHER_SITE }

    data class PhoneDoor(val door: Door, val owner: Owner)

    data class Phone(val sip: CurrentSip?, val doors: List<PhoneDoor>, val webhook: WebhookConfig?)

    /** A setup read into what the merge compares; [doorsListed] false: it has no list of SIP doors at all. */
    data class Setup(
        val sip: AdonisSipConfig?,
        val doors: List<Door>,
        val webhook: WebhookConfig?,
        val doorsListed: Boolean = true,
        val camerasListed: Boolean = false
    )

    /** The setup last applied from the site, and what the person left out of it on the import screen. */
    data class Record(
        val setup: Setup,
        val skippedSip: Boolean = false,
        val skippedWebhook: Boolean = false,
        val skippedDoors: List<String> = emptyList()
    )

    enum class AskReason { NO_ACCOUNT, OTHER_ACCOUNT, OTHER_WEBHOOK_HOST, NO_WEBHOOKS }

    sealed class Result

    data class Ask(val reason: AskReason) : Result()

    /** [replaces]: the phone's door it takes the place of (an index of [Phone.doors]); null for a new one. */
    data class DoorWrite(val door: Door, val replaces: Int?, val differences: List<String> = emptyList())

    /** The phone's own account (never another one) with these values; [newPassword] null: its password stays. */
    data class SipUpdate(
        val proxy: String?,
        val transport: String?,
        val expires: Int,
        /** False: the proxy and the transport are as they were, only the password is new. */
        val connectionChanged: Boolean,
        val newPassword: String?
    )

    data class Apply(
        val sip: SipUpdate?,
        /** The connection to store; null: it stays as it is. */
        val webhook: WebhookConfig?,
        val writes: List<DoorWrite>,
        /** Indexes of [Phone.doors]. */
        val removals: List<Int>,
        /** What of the earlier left-out parts is still out, for the site's report. */
        val skippedSip: Boolean,
        val skippedWebhook: Boolean,
        val skippedDoors: List<String>
    ) : Result() {
        val changesNothing: Boolean get() = sip == null && webhook == null && writes.isEmpty() && removals.isEmpty()

        /** Something the person can see in their doors changed: worth a notification. */
        val noticeable: Boolean
            get() = removals.isNotEmpty() || writes.any { it.replaces == null || it.differences.any(VISIBLE::contains) }
    }

    private val VISIBLE = setOf("name", "address", "pair", "webrtc", "zoom", "type", "actions")

    /** What the door editor changes (a door's preview camera is the site's). */
    private val DOOR_EDITS = setOf("name", "address", "pair", "zoom", "alternative_address", "type", "method", "actions")
    private val CAMERA_EDITS = setOf("name", "pair", "zoom")

    fun merge(record: Record?, phone: Phone, new: Setup): Result {
        val sip = when (val part = mergeSip(record, phone.sip, new.sip)) {
            is SipPart.Asks -> return Ask(part.reason)
            is SipPart.Is -> part
        }
        val webhook = when (val part = mergeWebhook(record, phone.webhook, new)) {
            is WebhookPart.Asks -> return Ask(part.reason)
            is WebhookPart.Is -> part
        }
        val doors = mergeDoors(record, phone.doors, new)
        return Apply(
            sip.update, webhook.update, doors.writes, doors.removals,
            skippedSip = record?.skippedSip == true && sip.kept,
            skippedWebhook = record?.skippedWebhook == true && webhook.kept,
            skippedDoors = doors.skipped
        )
    }

    private sealed class SipPart {
        class Asks(val reason: AskReason) : SipPart()
        /** [kept]: the phone still differs from the setup, on purpose. */
        class Is(val update: SipUpdate?, val kept: Boolean) : SipPart()
    }

    private fun mergeSip(record: Record?, phone: CurrentSip?, new: AdonisSipConfig?): SipPart {
        if (new == null) return SipPart.Is(null, kept = false)
        if (phone == null) return SipPart.Asks(AskReason.NO_ACCOUNT)
        val base = record?.setup?.sip
        val differs = ImportPlan.compareSip(new, phone).differences
        if ("username" in differs || "domain" in differs) {
            // Not this site's account on the phone. Kept when the person already chose that (they left the account out,
            // another site's stays); the values of an account it doesn't have mean nothing to it.
            val sameAsBefore = base != null && sipDifferences(new, base).none { it == "username" || it == "domain" }
            return if (sameAsBefore) SipPart.Is(null, kept = true) else SipPart.Asks(AskReason.OTHER_ACCOUNT)
        }
        val bySite = base?.let { sipDifferences(new, it) }
        // A password that can't be read back is not known to differ: only the site's change counts then.
        val passwordReadable = phone.password != null || phone.ha1 != null
        val byPerson = if (base == null) emptyList() else ImportPlan.compareSip(base, phone).differences
            .filter { it != "password" || passwordReadable }
        val kept = byPerson.filter { it !in bySite.orEmpty() }
        val changes = differs.filter { it !in kept && (it != "password" || passwordReadable || bySite == null || it in bySite) }
        if (changes.isEmpty()) return SipPart.Is(null, kept.isNotEmpty())
        return SipPart.Is(
            SipUpdate(
                proxy = if ("proxy" in kept) phone.proxy else new.proxy,
                transport = if ("transport" in kept) phone.transport else new.transport,
                expires = new.expires,
                connectionChanged = "proxy" in changes || "transport" in changes,
                newPassword = new.password.takeIf { "password" in changes }
            ),
            kept.isNotEmpty()
        )
    }

    /** What the site changed in the account, compared as a phone's account is. */
    private fun sipDifferences(new: AdonisSipConfig, base: AdonisSipConfig): List<String> =
        ImportPlan.compareSip(new, CurrentSip(base.username, base.domain, base.proxy, base.transport, base.password)).differences

    private sealed class WebhookPart {
        class Asks(val reason: AskReason) : WebhookPart()
        class Is(val update: WebhookConfig?, val kept: Boolean) : WebhookPart()
    }

    private fun mergeWebhook(record: Record?, phone: WebhookConfig?, new: Setup): WebhookPart {
        // A link without an account says nothing about the webhooks (ImportPlan.compareWebhook).
        if (new.sip == null) return WebhookPart.Is(null, kept = false)
        val base = record?.setup?.webhook
        val incoming = new.webhook
        if (incoming == null) {
            if (phone == null) return WebhookPart.Is(null, kept = false)
            return if (record != null && base == null) WebhookPart.Is(null, kept = true) else WebhookPart.Asks(AskReason.NO_WEBHOOKS)
        }
        if (phone == null) return WebhookPart.Asks(AskReason.OTHER_WEBHOOK_HOST)
        fun differences(a: WebhookConfig, b: WebhookConfig) = ImportPlan.compareWebhook(a, b, linkHasSip = true)!!.differences
        val differs = differences(incoming, phone)
        // The phone says itself when the person edited the webhooks; else they only differ if left out of an import.
        val own = base != null && (phone.editedLocally || record.skippedWebhook)
        val bySite = base?.let { differences(incoming, it) }.orEmpty()
        val kept = if (own) differs.filter { it !in bySite && it in differences(base, phone) } else emptyList()
        val merged = incoming.copy(
            baseUrl = if ("url" in kept) phone.baseUrl else incoming.baseUrl,
            user = if ("user" in kept) phone.user else incoming.user,
            token = if ("token" in kept) phone.token else incoming.token,
            auth = if ("auth" in kept) phone.auth else incoming.auth,
            events = if ("events" in kept) phone.events else incoming.events,
            pollMode = if ("polling" in kept) phone.pollMode else incoming.pollMode,
            pollingIntervalSeconds = if ("polling" in kept) phone.pollingIntervalSeconds else incoming.pollingIntervalSeconds,
            siteEvents = if ("events" in kept) incoming.askedBySite else null,
            editedLocally = phone.editedLocally && ("events" in kept || "url" in kept)
        )
        if (merged.host != phone.host) return WebhookPart.Asks(AskReason.OTHER_WEBHOOK_HOST)
        return WebhookPart.Is(merged.takeIf { differs.any { it !in kept } }, kept.isNotEmpty())
    }

    private class Doors(val writes: List<DoorWrite>, val removals: List<Int>, val skipped: List<String>)

    private fun mergeDoors(record: Record?, phone: List<PhoneDoor>, new: Setup): Doors {
        val before = record?.setup?.doors.orEmpty()
        val wasDoor = pairUp(new.doors, before)
        // The phone's doors of this site or of none: another site's are not this one's to match or change.
        val mine = phone.indices.filter { phone[it].owner != Owner.OTHER_SITE }
        val now = pairUp(before, mine.map { phone[it].door }).mapValues { mine[it.value] }
        val taken = now.values.toMutableSet()
        // What the record doesn't explain: doors new to the setup, or whose former one is no longer on the phone.
        val loose = new.doors.indices.filter { wasDoor[it] == null || now[wasDoor[it]!!] == null }
        val free = mine.filter { it !in taken }
        val found = pairUp(loose.map { new.doors[it] }, free.map { phone[it].door }) { phone[free[it]].owner == Owner.THIS_SITE }
            .map { (door, at) -> loose[door] to free[at] }.toMap()
        taken += found.values

        val writes = mutableListOf<DoorWrite>()
        val skipped = mutableListOf<String>()
        new.doors.forEachIndexed { index, door ->
            val base = wasDoor[index]?.let { before[it] }
            val at = wasDoor[index]?.let { now[it] } ?: found[index]
            val wasSkipped = base != null && record!!.skippedDoors.any { it == base.sentAddress || PairDoors.sameAddress(it, base.stored.address) }
            if (at == null) {
                val elsewhere = phone.any { it.owner == Owner.OTHER_SITE && PairDoors.sameAddress(it.door.stored.address, door.stored.address) }
                if (base == null && !elsewhere) writes += DoorWrite(door, null)
                if (wasSkipped) skipped += door.sentAddress
                return@forEachIndexed
            }
            val current = phone[at].door
            val kept = if (base == null) emptyList() else {
                val bySite = ImportPlan.doorDifferences(door.stored, base.stored)
                val edits = if (door.isCamera) CAMERA_EDITS else DOOR_EDITS
                ImportPlan.doorDifferences(base.stored, current.stored).filter { it in edits && it !in bySite }
            }
            val merged = keep(kept, door, current)
            val changes = ImportPlan.doorDifferences(merged.stored, current.stored)
            if (changes.isNotEmpty()) writes += DoorWrite(merged, at, changes)
            if (wasSkipped && kept.isNotEmpty()) skipped += door.sentAddress
        }

        val stillThere = wasDoor.values.toSet()
        val removals = mutableSetOf<Int>()
        before.forEachIndexed { index, door ->
            val at = now[index] ?: return@forEachIndexed
            val listed = if (door.isCamera) new.camerasListed else new.doorsListed
            if (index !in stillThere && listed && at !in found.values && reaches(door.stored, phone[at].door.stored)) removals += at
        }
        // The list of cameras is the site's whole list (AdonisProvisioner.camerasToRemove), record or not.
        if (new.camerasListed) {
            mine.filterTo(removals) { it !in taken && phone[it].owner == Owner.THIS_SITE && phone[it].door.isCamera }
        }
        return Doors(writes, removals.sorted(), skipped)
    }

    /** [door] with the fields of [kept] as [current] has them. */
    private fun keep(kept: List<String>, door: Door, current: Door): Door {
        if (kept.isEmpty()) return door
        val (a, b) = door.stored to current.stored
        val actions = if ("actions" in kept) current else door
        return Door(
            CurrentDevice(
                name = if ("name" in kept) b.name else a.name,
                address = if ("address" in kept) b.address else a.address,
                alternativeAddress = if ("alternative_address" in kept) b.alternativeAddress else a.alternativeAddress,
                method = if ("method" in kept) b.method else a.method,
                actions = actions.stored.actions,
                type = if ("type" in kept) b.type else a.type,
                pair = if ("pair" in kept) b.pair else a.pair,
                webrtc = if ("webrtc" in kept) b.webrtc else a.webrtc,
                zoomArea = if ("zoom" in kept) b.zoomArea else a.zoomArea,
                startZoomed = if ("zoom" in kept) b.startZoomed else a.startZoomed
            ),
            actions.actions,
            door.sentAddress
        )
    }

    private fun addresses(door: CurrentDevice): Set<String> =
        (listOf(door.address) + SipAddressList.split(door.alternativeAddress)).mapNotNull(SiteRegistry::doorKey).toSet()

    /** The same door by address: its own, or one of the alternatives on either side. */
    private fun reaches(a: CurrentDevice, b: CurrentDevice): Boolean = addresses(a).any(addresses(b)::contains)

    /**
     * Which of [there] each of [doors] is, index to index, each used once: by its address first, then by an alternative
     * address, then by its name where [byName] allows it (an index of [there]). A camera is only ever a camera.
     */
    private fun pairUp(doors: List<Door>, there: List<Door>, byName: (Int) -> Boolean = { true }): Map<Int, Int> {
        val pairs = LinkedHashMap<Int, Int>()
        val tests = listOf<(Door, Int) -> Boolean>(
            { door, at -> PairDoors.sameAddress(door.stored.address, there[at].stored.address) },
            { door, at -> reaches(door.stored, there[at].stored) },
            { door, at -> byName(at) && door.stored.name.trim().equals(there[at].stored.name.trim(), ignoreCase = true) }
        )
        for (same in tests) {
            doors.forEachIndexed { index, door ->
                if (index in pairs) return@forEachIndexed
                there.indices.firstOrNull { it !in pairs.values && there[it].isCamera == door.isCamera && same(door, it) }
                    ?.let { pairs[index] = it }
            }
        }
        return pairs
    }
}
