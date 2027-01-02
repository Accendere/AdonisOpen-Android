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

import org.linhome.sites.LinkSite
import org.linhome.webhooks.WebhookConfig

/** What the phone has now, as far as an import is concerned (read from Linphone and the device store). */
data class CurrentSip(
    val username: String,
    val domain: String,
    val proxy: String?,
    val transport: String?,
    /** Null when the stored credentials can't be read back (then a password change can't be ruled out). */
    val password: String?,
    /**
     * What Linphone keeps instead of the password once the account is saved: its HA1 hash, with the realm and
     * algorithm it was made with. A password is compared with it ([ImportPlan.ha1]) when [password] is null.
     */
    val ha1: String? = null,
    val realm: String? = null,
    val algorithm: String? = null
) {
    val identity: String get() = "$username@$domain"

    /** Whether [incoming] is the stored password; false when neither the password nor its hash can be read. */
    fun hasPassword(incoming: String): Boolean = when {
        password != null -> password == incoming
        ha1 != null -> ImportPlan.ha1(username, realm ?: domain, incoming, algorithm).equals(ha1, ignoreCase = true)
        else -> false
    }
}

/** A device already on the phone, reduced to what an import can change. */
data class CurrentDevice(
    val name: String,
    val address: String,
    val alternativeAddress: String?,
    val method: String,
    val actions: List<Pair<String, String?>>,
    /** The app's device type (device_video_intercom, device_audio_intercom, ...); null when the door has none. */
    val type: String? = null,
    /** The pair door's address (see [PairDoors]); null for none. */
    val pair: String? = null,
    /** A camera door's signalling URL; null for a SIP door. */
    val webrtc: String? = null,
    /** The door's zoom area, stored form; null for none. */
    val zoomArea: String? = null,
    val startZoomed: Boolean = false
)

/** How an incoming item compares with what the phone has. */
enum class ImportChange { NEW, CHANGED, UNCHANGED, REMOVED }

/** The SIP part of an import, compared with the current account. */
data class SipImport(
    val incoming: AdonisSipConfig,
    val change: ImportChange,
    /** What differs (`username`, `domain`, `proxy`, `transport`, `password`), for CHANGED. */
    val differences: List<String>,
    /** The account it replaces, when it is another one. */
    val replaces: String?
)

data class DeviceImport(
    val index: Int,
    val incoming: AdonisDeviceConfig,
    val change: ImportChange,
    val differences: List<String>,
    val matchesName: String?,
    /** When the buttons differ: the phone's and the setup's, stored form (`type~code[~method...]`), for the site's report. */
    val actionsNow: List<String>? = null,
    val actionsSetup: List<String>? = null
)

data class WebhookImport(
    val incoming: WebhookConfig?,
    val change: ImportChange,
    val differences: List<String>,
    /** The person changed the webhooks in Settings: importing these replaces their changes (the screen says so). */
    val replacesLocalEdits: Boolean = false
)

/**
 * The import screen's model: every part of a setup, compared with what the phone has, with what is
 * selected. Built by [ImportPlan.build]; the screen toggles [ImportSelection] and [AdonisProvisioner] applies it.
 */
class ImportPlan(
    val sip: SipImport?,
    val devices: List<DeviceImport>,
    /** Compared with the link's own site's connection (none for a new site), never another site's. */
    val webhook: WebhookImport?,
    /**
     * Which site the link is for ([LinkSite.isNew], or [LinkSite.existing] whose connection it replaces); null when
     * not resolved (tests). [LinkSite.key] null: the link names no site.
     */
    val site: LinkSite? = null,
    /** The phone already has at least one site (so its one SIP account is shared with them). */
    val phoneHasSites: Boolean = false
) {
    /**
     * The link brings another SIP account than the phone's while sites already use it: the phone has one account
     * for all its sites, so replacing it affects the others. Not replaced unless the person ticks it.
     */
    val keepsCurrentAccountByDefault: Boolean
        get() = phoneHasSites && sip != null && sip.change != ImportChange.UNCHANGED && sip.replaces != null

    /** The site's name for the "Adds"/"Updates" line: the link's name, else the known site's name, else its key. */
    fun siteLabel(linkSiteName: String?): String? {
        val key = site?.key ?: return null
        return linkSiteName?.trim()?.takeIf { it.isNotEmpty() } ?: site.existing?.displayName ?: org.linhome.sites.Site.readableKey(key)
    }

    /** What is selected by default: everything that changes something, nothing that is unchanged. */
    fun defaultSelection() = ImportSelection(
        sip = sip != null && sip.change != ImportChange.UNCHANGED && !keepsCurrentAccountByDefault,
        devices = devices.filter { it.change != ImportChange.UNCHANGED }.map { it.index }.toSet(),
        webhook = webhook != null && webhook.change != ImportChange.UNCHANGED
    )

    /** Nothing in this import would change the phone. */
    val nothingChanges: Boolean
        get() = (sip == null || sip.change == ImportChange.UNCHANGED) &&
            devices.all { it.change == ImportChange.UNCHANGED } &&
            (webhook == null || webhook.change == ImportChange.UNCHANGED)

    /**
     * The settings received are exactly what the phone already has: nothing would change, not even the site (a new
     * site or a re-keyed one is a change). Shown as a simple "they match" message instead of the import screen.
     */
    val alreadyMatches: Boolean
        get() = nothingChanges && (sip != null || devices.isNotEmpty() || webhook != null) &&
            site?.isNew != true && site?.rekeyFrom == null

    companion object {
        private fun norm(value: String?): String = value?.trim()?.lowercase()?.removePrefix("sip:")?.removePrefix("sips:") ?: ""

        /** The SIP digest HA1, `H(username:realm:password)` in lowercase hex: MD5 unless [algorithm] says SHA-256. */
        fun ha1(username: String, realm: String, password: String, algorithm: String?): String {
            val digest = java.security.MessageDigest.getInstance(if (algorithm.equals("SHA-256", ignoreCase = true)) "SHA-256" else "MD5")
            return digest.digest("$username:$realm:$password".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        fun compareSip(incoming: AdonisSipConfig, current: CurrentSip?): SipImport {
            if (current == null) return SipImport(incoming, ImportChange.NEW, emptyList(), null)
            val differences = mutableListOf<String>()
            if (norm(incoming.username) != norm(current.username)) differences += "username"
            if (norm(incoming.domain) != norm(current.domain)) differences += "domain"
            if (norm(incoming.proxy) != norm(current.proxy)) differences += "proxy"
            if (norm(incoming.transport ?: "udp") != norm(current.transport ?: "udp")) differences += "transport"
            if (!current.hasPassword(incoming.password)) differences += "password"
            val otherAccount = "username" in differences || "domain" in differences
            return SipImport(
                incoming,
                if (differences.isEmpty()) ImportChange.UNCHANGED else ImportChange.CHANGED,
                differences,
                if (otherAccount) current.identity else null
            )
        }

        /** What differs between two doors in their stored form, by the names the import screen and the site's report use. */
        fun doorDifferences(a: CurrentDevice, b: CurrentDevice): List<String> {
            val differences = mutableListOf<String>()
            if (a.name.trim() != b.name.trim()) differences += "name"
            if (norm(a.address) != norm(b.address)) differences += "address"
            // The same door named another way (scheme, case, port) is no change; none on both sides neither.
            val samePair = if (a.pair == null || b.pair == null) a.pair == b.pair else PairDoors.sameAddress(a.pair, b.pair)
            if (!samePair) differences += "pair"
            if (a.webrtc != b.webrtc) differences += "webrtc"
            if (a.zoomArea != b.zoomArea || a.startZoomed != b.startZoomed) differences += "zoom"
            // Compared as sets of entries: order and spacing are not a change.
            if (!SipAddressList.sameEntries(a.alternativeAddress, b.alternativeAddress)) differences += "alternative_address"
            // A door switched to audio only (or back) is a change: the call is placed differently.
            if (a.type != b.type) differences += "type"
            if (a.method != b.method) differences += "method"
            if (a.actions != b.actions) differences += "actions"
            return differences
        }

        /** [formattedAddress] turns the incoming address into the stored form (`sip:user@domain`). */
        fun compareDevice(
            index: Int,
            incoming: AdonisDeviceConfig,
            match: CurrentDevice?,
            formattedAddress: (String) -> String,
            mappedMethod: String,
            mappedActions: List<Pair<String, String?>>,
            mappedType: String? = null,
            /** The incoming `pair`, stored form (see [AdonisProvisioner.formatPairAddress]); null for none. */
            mappedPair: String? = null
        ): DeviceImport {
            if (match == null) return DeviceImport(index, incoming, ImportChange.NEW, emptyList(), null)
            val stored = CurrentDevice(
                incoming.name, formattedAddress(incoming.address), SipAddressList.normalize(incoming.alternativeAddress, formattedAddress),
                mappedMethod, mappedActions, mappedType ?: match.type, mappedPair, incoming.webrtc, incoming.zoomArea,
                incoming.startZoomed && incoming.zoomArea != null
            )
            val differences = doorDifferences(stored, match)
            val actionsDiffer = "actions" in differences
            return DeviceImport(
                index, incoming,
                if (differences.isEmpty()) ImportChange.UNCHANGED else ImportChange.CHANGED,
                differences, match.name,
                actionsNow = if (actionsDiffer) match.actions.map { it.second ?: it.first } else null,
                actionsSetup = if (actionsDiffer) mappedActions.map { it.second ?: it.first } else null
            )
        }

        /**
         * A camera door of the site that the link's `cameras` list no longer has: the import removes it. [index]
         * comes after the link's own doors (see [AdonisProvisioner.camerasToRemove]).
         */
        fun removedCamera(index: Int, current: CurrentDevice): DeviceImport = DeviceImport(
            index,
            AdonisDeviceConfig(
                name = current.name, address = current.address, type = CameraAddress.LINK_TYPE, actions = emptyList(),
                pair = current.pair, webrtc = current.webrtc
            ),
            ImportChange.REMOVED, emptyList(), current.name
        )

        /**
         * A link with a SIP account carries the webhooks (or their absence); a devices-only link leaves them
         * alone (null here).
         */
        fun compareWebhook(incoming: WebhookConfig?, current: WebhookConfig?, linkHasSip: Boolean): WebhookImport? {
            if (!linkHasSip) return null
            val edited = current?.editedLocally == true
            if (incoming == null) {
                return if (current == null) null else WebhookImport(null, ImportChange.REMOVED, emptyList(), edited)
            }
            if (current == null) return WebhookImport(incoming, ImportChange.NEW, emptyList())
            val differences = mutableListOf<String>()
            if (incoming.baseUrl.trimEnd('/') != current.baseUrl.trimEnd('/')) differences += "url"
            if (incoming.user != current.user) differences += "user"
            if (incoming.token != current.token) differences += "token"
            if (incoming.auth != current.auth) differences += "auth"
            if (incoming.events != current.events) differences += "events"
            if (incoming.pollMode != current.pollMode || incoming.pollingIntervalSeconds != current.pollingIntervalSeconds) differences += "polling"
            return WebhookImport(incoming, if (differences.isEmpty()) ImportChange.UNCHANGED else ImportChange.CHANGED, differences, edited)
        }
    }
}

/** What the person chose to import. [devices] holds [DeviceImport.index] values. */
data class ImportSelection(
    val sip: Boolean,
    val devices: Set<Int>,
    val webhook: Boolean
) {
    val isEmpty: Boolean get() = !sip && devices.isEmpty() && !webhook
}
