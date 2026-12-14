/*
 * Copyright (c) 2010-2026 Belledonne Communications SARL.
 * Modifications Copyright (c) 2026 Adonis Open Contributors.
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

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.linhome.webhooks.WebhookConfig
import org.linhome.webhooks.Webhooks
import org.linhome.LinhomeApplication
import org.linhome.LinhomeApplication.Companion.coreContext
import org.linhome.LinhomeApplication.Companion.corePreferences
import org.linhome.customisation.Texts
import org.linhome.entities.Action
import org.linhome.entities.Device
import org.linhome.entities.LinhomeAccount
import org.linhome.store.DeviceStore
import org.linphone.core.Factory
import org.linphone.core.TransportType
import org.linphone.core.tools.Log
import java.nio.charset.StandardCharsets

data class AdonisActionConfig(
    val type: String = "action_type_open_door",
    val code: String = "#",
    /** null: sent to the door as the device's method; "site": no DTMF, the site runs it (see [Action.METHOD_SITE]). */
    val method: String? = null,
    /** A theme icon name (`garage`) instead of the type's; see [Action.icon]. */
    val icon: String? = null,
    /** The text under the button, "" for none; null: the type's name. See [Action.label]. */
    val label: String? = null
)

data class AdonisDeviceConfig(
    val name: String,
    val address: String,
    val type: String = "device_type_video_intercom",
    val method: String = "method_dtmf_sip_info",
    val actions: List<AdonisActionConfig> = listOf(AdonisActionConfig()),
    val alternativeAddress: String? = null
)

data class AdonisSipConfig(
    val username: String,
    val password: String,
    val domain: String,
    val proxy: String? = null,
    val transport: String? = "udp",
    val expires: Int = 31536000,
    val displayName: String? = null
)

data class AdonisConfig(
    val sip: AdonisSipConfig? = null,
    val devices: List<AdonisDeviceConfig> = emptyList(),
    /** The site's webhooks; null when the link has none (then the app calls nothing). */
    val webhook: WebhookConfig? = null,
    /** Set when the config came from a claim link: confirmed to the site once applied. Never log it. */
    val claimUrl: String? = null,
    /** The site's display name when known (LAN pairing's announcement, or the setup's optional `site_name`). */
    val siteName: String? = null,
    /**
     * The site's stable id (`site_id`, the hub-sync host id, e.g. `alameda_hass`); null from an Adonis that doesn't
     * send it (then the webhook server keys the site, see [org.linhome.sites.SiteRegistry.resolveLink]).
     */
    val siteId: String? = null,
    /** Where the setup came from, for the import screen's header; null when unknown. */
    val source: ImportSource? = null
)

object AdonisProvisioner {

    private const val TAG = "[AdonisProvisioner]"

    private fun tryDecodeBase64(raw: String): String? {
        val clean = raw.trim().replace("\n", "").replace("\r", "")
        for (flags in intArrayOf(Base64.URL_SAFE or Base64.NO_WRAP, Base64.DEFAULT, Base64.NO_PADDING or Base64.NO_WRAP)) {
            try {
                val bytes = Base64.decode(clean, flags)
                val str = String(bytes, StandardCharsets.UTF_8).trim()
                if (str.startsWith("{") && str.endsWith("}")) {
                    return str
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun parse(input: String): AdonisConfig? {
        val trimmed = input.trim()
        if (trimmed.startsWith("adonis://", ignoreCase = true)) {
            val uri = Uri.parse(trimmed)
            return parseUri(uri)
        }
        val directJson = if (trimmed.startsWith("{")) trimmed else tryDecodeBase64(trimmed)
        if (directJson != null) {
            return parseJson(directJson)
        }
        return null
    }

    private fun sanitizeUriForLog(uri: Uri): String {
        return try {
            val builder = uri.buildUpon().clearQuery()
            for (param in uri.queryParameterNames) {
                val lower = param.lowercase()
                if (lower.contains("pass") || lower.contains("pwd") || lower.contains("data") ||
                    lower.contains("payload") || lower.contains("config") || lower.contains("key") || lower.contains("secret") || lower.contains("token")) {
                    builder.appendQueryParameter(param, "REDACTED")
                } else {
                    builder.appendQueryParameter(param, uri.getQueryParameter(param))
                }
            }
            builder.build().toString()
        } catch (_: Exception) {
            "${uri.scheme}://${uri.host ?: "configure"}..."
        }
    }

    fun parseUri(uri: Uri): AdonisConfig? {
        Log.i("$TAG Parsing URI: ${sanitizeUriForLog(uri)}")
        // Check for base64 encoded data parameter: adonis://configure?data=... or ?config=...
        val rawData = uri.getQueryParameter("data") ?: uri.getQueryParameter("config") ?: uri.getQueryParameter("payload")
        if (!rawData.isNullOrBlank()) {
            val decodedJson = tryDecodeBase64(rawData) ?: run {
                // If it wasn't base64, maybe it was directly URL-encoded JSON
                if (rawData.trim().startsWith("{")) rawData.trim() else null
            }
            if (decodedJson != null) {
                return parseJson(decodedJson)
            }
        }

        // A link with only url= / xml= (Linhome's XML provisioning) is not supported: nothing below matches it.

        // Direct query parameters: adonis://configure?user=...&pass=...&domain=...
        val user = uri.getQueryParameter("user") ?: uri.getQueryParameter("username")
        val pass = uri.getQueryParameter("pass") ?: uri.getQueryParameter("password")
        val domain = uri.getQueryParameter("domain") ?: uri.getQueryParameter("host")

        val sipConfig = if (!user.isNullOrBlank() && !pass.isNullOrBlank() && !domain.isNullOrBlank()) {
            AdonisSipConfig(
                username = user,
                password = pass,
                domain = domain,
                proxy = uri.getQueryParameter("proxy"),
                transport = uri.getQueryParameter("transport") ?: "udp",
                expires = uri.getQueryParameter("expires")?.toIntOrNull() ?: 31536000,
                displayName = uri.getQueryParameter("display_name") ?: uri.getQueryParameter("name")
            )
        } else null

        // Device in query parameters
        val devName = uri.getQueryParameter("device_name")
        val devAddr = uri.getQueryParameter("device_address") ?: uri.getQueryParameter("device_sip")
        val devicesList = mutableListOf<AdonisDeviceConfig>()
        if (!devName.isNullOrBlank() && !devAddr.isNullOrBlank()) {
            val devType = uri.getQueryParameter("device_type") ?: "device_type_video_intercom"
            val devMethod = uri.getQueryParameter("device_method") ?: "method_dtmf_sip_info"
            val actType = uri.getQueryParameter("action_type") ?: "action_type_open_door"
            val actCode = uri.getQueryParameter("action_code") ?: "#"
            devicesList.add(
                AdonisDeviceConfig(
                    name = devName,
                    address = devAddr,
                    type = devType,
                    method = devMethod,
                    actions = listOf(AdonisActionConfig(actType, actCode))
                )
            )
        }

        return if (sipConfig != null || devicesList.isNotEmpty()) {
            AdonisConfig(sip = sipConfig, devices = devicesList)
        } else {
            null
        }
    }

    fun parseJson(jsonString: String): AdonisConfig? {
        return try {
            val root = JSONObject(jsonString)

            var sipConfig: AdonisSipConfig? = null
            val sipObj = root.optJSONObject("sip") ?: if (root.has("username") || root.has("user")) root else null
            if (sipObj != null) {
                val user = sipObj.optString("username").ifEmpty { sipObj.optString("user") }
                val pass = sipObj.optString("password").ifEmpty { sipObj.optString("pass") }
                val domain = sipObj.optString("domain").ifEmpty { sipObj.optString("host") }
                if (user.isNotEmpty() && pass.isNotEmpty() && domain.isNotEmpty()) {
                    sipConfig = AdonisSipConfig(
                        username = user,
                        password = pass,
                        domain = domain,
                        proxy = sipObj.optString("proxy").ifEmpty { null },
                        transport = sipObj.optString("transport", "udp"),
                        expires = sipObj.optInt("expiration", sipObj.optInt("expires", 31536000)),
                        displayName = sipObj.optString("display_name").ifEmpty { sipObj.optString("displayName").ifEmpty { null } }
                    )
                }
            }

            val devicesList = mutableListOf<AdonisDeviceConfig>()
            val devicesArray = root.optJSONArray("devices")
            if (devicesArray != null) {
                for (i in 0 until devicesArray.length()) {
                    val devObj = devicesArray.getJSONObject(i)
                    val name = devObj.optString("name").ifEmpty { "Intercom ${i + 1}" }
                    val address = devObj.optString("address").ifEmpty { devObj.optString("sip") }
                    if (address.isNotEmpty()) {
                        val type = devObj.optString("type", "device_type_video_intercom")
                        val method = devObj.optString("method", devObj.optString("actions_method_type", "method_dtmf_sip_info"))
                        val actionsList = mutableListOf<AdonisActionConfig>()
                        val actionsArray = devObj.optJSONArray("actions")
                        if (actionsArray != null) {
                            for (j in 0 until actionsArray.length()) {
                                val actObj = actionsArray.getJSONObject(j)
                                val actType = actObj.optString("type", "action_type_open_door")
                                val actCode = actObj.optString("code", "#")
                                val actMethod = actObj.optString("method", "").trim().takeIf { it.isNotEmpty() }
                                val actIcon = Action.cleanIcon(actObj.optString("icon", ""))
                                val actLabel = if (actObj.has("label") && !actObj.isNull("label")) actObj.optString("label").trim().take(40) else null
                                actionsList.add(AdonisActionConfig(actType, actCode, actMethod, actIcon, actLabel))
                            }
                        }
                        if (actionsList.isEmpty()) {
                            actionsList.add(AdonisActionConfig())
                        }
                        val altAddress = devObj.optString("alternative_address").ifEmpty { devObj.optString("alternativeAddress").ifEmpty { null } }
                        devicesList.add(
                            AdonisDeviceConfig(
                                name = name,
                                address = address,
                                type = type,
                                method = method,
                                actions = actionsList,
                                alternativeAddress = altAddress
                            )
                        )
                    }
                }
            }

            val webhook = WebhookConfig.fromLinkJson(root)
            WebhookConfig.lastRejectionReason?.let { Log.w("$TAG Ignoring the link's webhooks: $it") }

            AdonisConfig(
                sip = sipConfig,
                devices = devicesList,
                webhook = webhook,
                siteName = root.optString("site_name").trim().take(80).ifEmpty { null },
                siteId = org.linhome.sites.SiteRegistry.validSiteId(root.optString("site_id", "")).also { id ->
                    if (id == null && root.optString("site_id", "").isNotBlank()) Log.w("$TAG Ignoring the link's site_id: not [a-z0-9_-]{1,64}")
                }
            )
        } catch (e: Exception) {
            Log.e("$TAG Error parsing JSON config: $e")
            null
        }
    }

    fun formatSipAddress(rawAddress: String, fallbackDomain: String?): String {
        var formattedAddress = rawAddress.trim()
        if (!formattedAddress.startsWith("sip:", ignoreCase = true) && !formattedAddress.startsWith("sips:", ignoreCase = true)) {
            formattedAddress = "sip:$formattedAddress"
        }
        if (!formattedAddress.contains("@")) {
            val domain = fallbackDomain?.takeIf { it.isNotBlank() }
                ?: LinhomeAccount.get()?.params?.domain
                ?: "local"
            formattedAddress = "$formattedAddress@$domain"
        }
        return formattedAddress
    }

    /** Each entry of a door's alternative list formatted like a single address, rejoined with ", ". */
    fun formatAlternativeAddresses(raw: String?, fallbackDomain: String?): String? =
        SipAddressList.normalize(raw) { formatSipAddress(it, fallbackDomain) }

    fun findMatchingExistingDevice(dev: AdonisDeviceConfig, fallbackDomain: String?): Device? {
        val formattedAddress = formatSipAddress(dev.address, fallbackDomain)
        DeviceStore.findDeviceByAddress(formattedAddress)?.let { return it }
        SipAddressList.split(dev.alternativeAddress).forEach { rawAlt ->
            DeviceStore.findDeviceByAddress(formatSipAddress(rawAlt, fallbackDomain))?.let { return it }
        }
        return DeviceStore.devices.firstOrNull {
            it.name.trim().equals(dev.name.trim(), ignoreCase = true)
        }
    }

    private fun mapDeviceType(type: String): String = when (type.lowercase().trim()) {
        "camera", "security_camera", "device_security_camera", "device_type_camera", "device_type_security_camera" -> "device_security_camera"
        "internal_unit", "monitor", "device_internal_unit", "device_type_internal_unit" -> "device_internal_unit"
        "audio", "audio_intercom", "device_audio_intercom", "device_type_audio_intercom" -> "device_audio_intercom"
        else -> "device_video_intercom"
    }

    private fun mapMethod(method: String): String = when (method.lowercase().trim()) {
        "rfc2833", "rfc4733", "method_dtmf_rfc_4733", "rfc_4733", "rfc_2833", "dtmf" -> "method_dtmf_rfc_4733"
        "sip_message", "sipmessage", "method_sip_message", "message" -> "method_sip_message"
        else -> "method_dtmf_sip_info"
    }

    /** The app's action type for a link's (`light`, `action_type_lightup`, ... -> `action_lightup`); also its text key. */
    fun mapActionType(type: String): String = when (type.lowercase().trim()) {
        "open_gate", "gate", "gate_open", "action_open_gate", "action_type_open_gate" -> "action_open_gate"
        "lightup", "light", "light_up", "action_lightup", "action_type_lightup" -> "action_lightup"
        "unlock", "action_unlock", "action_type_unlock" -> "action_unlock"
        "open_garage", "garage", "action_open_garage", "action_type_open_garage" -> "action_open_garage"
        else -> "action_open_door"
    }

    private fun mapActions(actions: List<AdonisActionConfig>): List<Action> {
        val mapped = actions.map { act -> Action(mapActionType(act.type), act.code, act.method, act.icon, act.label) }
        return mapped.ifEmpty { listOf(Action("action_open_door", "#")) }
    }

    /** The account the phone has now, for the import screen's comparison; null when there is none. */
    private fun currentSip(): CurrentSip? {
        val account = LinhomeAccount.get() ?: return null
        val params = account.params ?: return null
        val identity = params.identityAddress ?: return null
        val username = identity.username ?: return null
        val domain = identity.domain ?: return null
        val proxy = params.routesAddresses?.firstOrNull()?.let { route ->
            val host = route.domain ?: return@let null
            if (route.port > 0) "$host:${route.port}" else host
        }
        val transport = params.transport?.name?.lowercase()
        val password = runCatching { coreContext.core.findAuthInfo(null, username, domain)?.password }.getOrNull()
        return CurrentSip(username, domain, proxy, transport, password?.takeIf { it.isNotEmpty() })
    }

    /** Compares [config] with what the phone has: what the import screen shows and pre-selects. */
    fun buildImportPlan(config: AdonisConfig): ImportPlan {
        val sip = config.sip?.let { ImportPlan.compareSip(it, currentSip()) }
        val devices = config.devices.mapIndexed { index, dev ->
            val match = findMatchingExistingDevice(dev, config.sip?.domain)?.let { existing ->
                CurrentDevice(
                    existing.name, existing.address, existing.alternativeAddress,
                    existing.actionsMethodType ?: corePreferences.defaultActionsMethodType ?: "",
                    existing.actions.orEmpty().map { (it.type ?: "") to it.vcardValue() },
                    existing.type
                )
            }
            ImportPlan.compareDevice(
                index, dev, match,
                formattedAddress = { formatSipAddress(it, config.sip?.domain) },
                mappedMethod = mapMethod(dev.method),
                mappedActions = mapActions(dev.actions).map { (it.type ?: "") to it.vcardValue() },
                mappedType = mapDeviceType(dev.type)
            )
        }
        // The link's site: its webhooks are compared with that site's connection (none for a new site).
        val site = Webhooks.resolveLink(config.siteId, config.webhook, linkHasSip = config.sip != null)
        val webhook = ImportPlan.compareWebhook(config.webhook, site.existing?.let { Webhooks.config(it.id) }, linkHasSip = config.sip != null)
        return ImportPlan(sip, devices, webhook, site, phoneHasSites = Webhooks.siteList().isNotEmpty())
    }

    /** Applies the parts of [config] that [selection] keeps (the import screen). */
    fun applySelection(
        context: Context,
        config: AdonisConfig,
        selection: ImportSelection,
        onComplete: ((Boolean, String) -> Unit)? = null
    ) = applyConfig(context, config, overwriteExistingDevices = true, onComplete = onComplete, selection = selection)

    fun applyConfig(
        context: Context,
        config: AdonisConfig,
        overwriteExistingDevices: Boolean = false,
        onComplete: ((Boolean, String) -> Unit)? = null,
        selection: ImportSelection? = null
    ) {
        GlobalScope.launch(Dispatchers.Main) {
            try {
                // Doors already on the phone join the upgraded site first (if still pending), so the mapping below wins.
                org.linhome.sites.Sites.onDoorsRead(DeviceStore.devices.map { it.address }, settled = true)
                // Which site this link is for: a new one, or a known one whose connection alone it replaces.
                val linkSite = Webhooks.resolveLink(config.siteId, config.webhook, linkHasSip = config.sip != null)
                var siteId: String? = null

                // SIP account Configuration (always overwrites existing account once approved)
                var sipConfigured = false
                config.sip?.takeIf { selection == null || selection.sip }?.let { sip ->
                    Log.i("$TAG Configuring SIP account for ${sip.username}@${sip.domain}")
                    val core = coreContext.core
                    // Clean up any existing non-push accounts without stopping the core
                    core.accountList.toList().forEach { account ->
                        if (account.params?.idkey != LinhomeAccount.PUSH_GW_ID_KEY) {
                            account.params.clone().also { newParams ->
                                newParams.expires = 0
                                account.params = newParams
                            }
                            account.refreshRegister()
                            core.removeAccount(account)
                        }
                    }
                    core.clearAllAuthInfo()
                    // A new account: clean its dead devices on the server at its first registration, not a day later.
                    org.linhome.linphonecore.LinhomeDeviceCleanup.resetSchedule(core.config)

                    val cleanDomain = sip.domain.trim()
                    val cleanUsername = sip.username.trim()
                    val transportType = when (sip.transport?.lowercase()?.trim()) {
                        "tcp" -> TransportType.Tcp
                        "tls" -> TransportType.Tls
                        "dtls" -> TransportType.Dtls
                        else -> TransportType.Udp
                    }

                    // Use AccountCreator so AuthInfo, Account, and credentials are saved and persisted
                    val accountCreator = core.createAccountCreator(corePreferences.sipAccountDefaultValuesPath)
                    accountCreator.username = cleanUsername
                    accountCreator.password = sip.password
                    accountCreator.domain = cleanDomain
                    accountCreator.transport = transportType

                    val account = accountCreator.createAccountInCore()
                    if (account != null) {
                        // Always registered: a paused phone declines calls when they arrive (see LinhomeAccount.applyRegistration).
                        account.params.clone().also { newParams ->
                            newParams.isRegisterEnabled = true
                            newParams.expires = sip.expires
                            newParams.transport = transportType
                            newParams.pushNotificationAllowed = true
                            if (!sip.proxy.isNullOrBlank()) {
                                val cleanProxy = sip.proxy.trim().removePrefix("sip:").removePrefix("sips:")
                                val proxyTransport = when (transportType) {
                                    TransportType.Tls -> "tls"
                                    TransportType.Tcp -> "tcp"
                                    TransportType.Dtls -> "dtls"
                                    else -> "udp"
                                }
                                val routeUri = (if (transportType == TransportType.Tls) "sips:" else "sip:") + cleanProxy + ";transport=" + proxyTransport
                                Factory.instance().createAddress(routeUri)?.also { routeAddr ->
                                    newParams.setRoutesAddresses(arrayOf(routeAddr))
                                }
                            }
                            account.params = newParams
                        }
                        core.defaultAccount = account
                        account.refreshRegister()
                        sipConfigured = true
                        SiteInfo.setName(context, config.siteName)
                        org.linhome.linphonecore.RegistrationMonitor.reset(account.state)

                        if (LinhomeAccount.pushGateway() != null) {
                            LinhomeAccount.linkProxiesWithPushAccount(androidx.lifecycle.MutableLiveData())
                        }
                        Log.i("$TAG SIP account created successfully and registration refreshed")
                        // A link with an account replaces its site's webhooks (or clears them when it has none);
                        // a devices-only link leaves them alone. Other sites keep theirs.
                        // On the import screen they are their own choice (below).
                        if (selection == null) siteId = Webhooks.applyLink(linkSite, config.webhook, applyWebhook = true, siteName = config.siteName)?.id
                    } else {
                        Log.e("$TAG Failed to create account in core using AccountCreator")
                    }
                }

                // The import screen's webhook choice (a link with a SIP account carries them, or their absence).
                if (selection != null && selection.webhook && config.sip != null) {
                    siteId = Webhooks.applyLink(linkSite, config.webhook, applyWebhook = true, siteName = config.siteName)?.id
                }
                // Webhooks not taken: the site is still recorded (a link with an account), or re-keyed and renamed
                // (a known site); a devices-only link for a site this phone doesn't know adds none.
                if (siteId == null && (config.sip != null || linkSite.existing != null)) {
                    siteId = Webhooks.applyLink(linkSite, null, applyWebhook = false, siteName = config.siteName)?.id
                }

                // Device(s) Configuration (additive by default; overwrites only if explicitly approved)
                var devicesAddedCount = 0
                var devicesUpdatedCount = 0
                var devicesSkippedCount = 0
                for ((index, dev) in config.devices.withIndex()) {
                    if (selection != null && index !in selection.devices) continue
                    val formattedAddress = formatSipAddress(dev.address, config.sip?.domain)
                    val existingDevice = findMatchingExistingDevice(dev, config.sip?.domain)

                    if (existingDevice != null && !overwriteExistingDevices) {
                        Log.i("$TAG Skipping existing device '${dev.name}' ($formattedAddress) because overwrite was not approved")
                        if (siteId != null) Webhooks.mapDoor(existingDevice.address, siteId)
                        devicesSkippedCount++
                        continue
                    }
                    // The door's site: the link's, else (no site in the link) the one it already had.
                    val doorSiteId = siteId ?: existingDevice?.let { Webhooks.siteForDoor(it.address)?.id }

                    val mappedType = mapDeviceType(dev.type)
                    val mappedMethod = mapMethod(dev.method)
                    val actionsList = ArrayList(mapActions(dev.actions))

                    if (existingDevice != null) {
                        DeviceStore.removeDevice(existingDevice)
                        devicesUpdatedCount++
                    } else {
                        devicesAddedCount++
                    }

                    val formattedAltAddress = formatAlternativeAddresses(dev.alternativeAddress, config.sip?.domain)

                    val newDevice = Device(
                        mappedType,
                        dev.name,
                        formattedAddress,
                        mappedMethod,
                        actionsList,
                        false,
                        formattedAltAddress
                    )
                    DeviceStore.persistDevice(newDevice)
                    if (existingDevice != null && org.linhome.sites.SiteRegistry.doorKey(existingDevice.address) != org.linhome.sites.SiteRegistry.doorKey(formattedAddress)) {
                        Webhooks.mapDoor(existingDevice.address, null)
                    }
                    if (doorSiteId != null) Webhooks.mapDoor(formattedAddress, doorSiteId)
                }
                // A new site (switch on) may be the first one taking calls again: register if so.
                if (siteId != null || sipConfigured) org.linhome.entities.LinhomeAccount.applyRegistration()

                val totalChangedDevices = devicesAddedCount + devicesUpdatedCount
                if (totalChangedDevices > 0) {
                    DeviceStore.saveLocalDevices()
                    DeviceStore.readDevicesFromFriends()
                    DeviceStore.mutableDevices?.postValue(DeviceStore.devices)
                }

                val successMsg = Texts.get("adonis_autoconfig_success", totalChangedDevices.toString())
                Toast.makeText(context, successMsg, Toast.LENGTH_LONG).show()
                Log.i("$TAG Auto-configuration applied successfully (sip: $sipConfigured, added: $devicesAddedCount, updated: $devicesUpdatedCount, skipped: $devicesSkippedCount)")
                onComplete?.invoke(true, successMsg)

            } catch (e: Exception) {
                Log.e("$TAG Failed to apply auto-configuration: $e")
                val errorMsg = Texts.get("adonis_autoconfig_error", e.message ?: "Unknown error")
                Toast.makeText(context, errorMsg, Toast.LENGTH_LONG).show()
                onComplete?.invoke(false, errorMsg)
            }
        }
    }

}
