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
import org.linhome.claim.ClaimContract
import org.linhome.claim.Claims
import org.linhome.store.DisabledDoors
import org.linhome.store.DoorAudio
import org.linhome.webhooks.ConfigReports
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
import org.linphone.core.Address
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
    val alternativeAddress: String? = null,
    /** The pair door's address as the link sends it (`pair`), see [PairDoors]; null for none. */
    val pair: String? = null,
    /**
     * A camera door's signalling URL (`webrtc`, https only), or a SIP door's preview camera's (`preview_webrtc`: played
     * on its ringing screen, [org.linhome.ui.camera.DoorPreview]); null otherwise.
     */
    val webrtc: String? = null,
    /** `zoom_area`, stored form (see [ZoomArea]); null for none. */
    val zoomArea: String? = null,
    /** `start_zoomed`: the picture opens on [zoomArea]. */
    val startZoomed: Boolean = false
) {
    /** A camera door (from the link's `cameras`): a live view, never a SIP call. */
    val isCamera: Boolean get() = CameraAddress.isCamera(address)
}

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
    val source: ImportSource? = null,
    /**
     * The link has a `cameras` list (even an empty one): it is the site's whole list of camera doors for this person,
     * so a camera door of the site that is not in it goes. A link without the list (an older Adonis) leaves the
     * phone's camera doors alone. The cameras themselves are in [devices], after the SIP doors.
     */
    val camerasListed: Boolean = false,
    /** The setup has a `devices` list: one without it says nothing about the site's SIP doors. */
    val devicesListed: Boolean = false,
    /**
     * The setup exactly as the site sent it (its JSON), kept once applied for the site's `config_report`
     * ([org.linhome.webhooks.ConfigReports]); null for a link made of query parameters. Holds secrets: never log it.
     */
    val setupJson: String? = null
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

    /** [key]'s text, trimmed; null when missing, JSON null or blank. */
    private fun optText(obj: JSONObject, key: String): String? =
        if (obj.has(key) && !obj.isNull(key)) obj.optString(key).trim().ifEmpty { null } else null

    /** A door's or camera's `actions`, as listed (empty when none). */
    private fun parseActions(obj: JSONObject): List<AdonisActionConfig> {
        val actionsArray = obj.optJSONArray("actions") ?: return emptyList()
        val actionsList = mutableListOf<AdonisActionConfig>()
        for (j in 0 until actionsArray.length()) {
            val actObj = actionsArray.getJSONObject(j)
            val actType = actObj.optString("type", "action_type_open_door")
            val actCode = actObj.optString("code", "#")
            val actMethod = actObj.optString("method", "").trim().takeIf { it.isNotEmpty() }
            val actIcon = Action.cleanIcon(actObj.optString("icon", ""))
            val actLabel = if (actObj.has("label") && !actObj.isNull("label")) actObj.optString("label").trim().take(40) else null
            actionsList.add(AdonisActionConfig(actType, actCode, actMethod, actIcon, actLabel))
        }
        return actionsList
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
                        val actionsList = parseActions(devObj).toMutableList()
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
                                alternativeAddress = altAddress,
                                pair = optText(devObj, "pair"),
                                webrtc = optText(devObj, "preview_webrtc")?.let { url ->
                                    WebhookConfig.normalizedHttpsUrl(url).also { if (it == null) Log.w("$TAG Ignoring door $address's preview_webrtc: not an https:// URL") }
                                },
                                zoomArea = ZoomArea.parse(devObj.opt("zoom_area"))?.toString(),
                                startZoomed = ZoomArea.parseStartZoomed(devObj.opt("start_zoomed"))
                            )
                        )
                    }
                }
            }

            // Camera doors: their own list, which apps before it ignore (a camera never becomes a broken SIP door).
            val camerasArray = root.optJSONArray("cameras")
            if (camerasArray != null) {
                for (i in 0 until camerasArray.length()) {
                    val camObj = camerasArray.optJSONObject(i) ?: continue
                    val address = CameraAddress.normalize(optText(camObj, "address"))
                    if (address == null) {
                        Log.w("$TAG Ignoring a camera without a camera: address")
                        continue
                    }
                    val webrtc = optText(camObj, "webrtc")?.let { url ->
                        WebhookConfig.normalizedHttpsUrl(url).also { if (it == null) Log.w("$TAG Ignoring camera $address's webrtc: not an https:// URL") }
                    }
                    devicesList.add(
                        AdonisDeviceConfig(
                            name = optText(camObj, "name") ?: "Camera ${i + 1}",
                            address = address,
                            type = CameraAddress.LINK_TYPE,
                            // Only the buttons it lists: no implicit open-door button on a camera.
                            actions = parseActions(camObj),
                            pair = optText(camObj, "pair"),
                            webrtc = webrtc,
                            zoomArea = ZoomArea.parse(camObj.opt("zoom_area"))?.toString(),
                            startZoomed = ZoomArea.parseStartZoomed(camObj.opt("start_zoomed"))
                        )
                    )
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
                },
                camerasListed = camerasArray != null,
                devicesListed = devicesArray != null,
                setupJson = jsonString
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

    /** A door's address as stored: a camera's `camera:<id>` as it is, a SIP door's as [formatSipAddress] makes it. */
    fun formatDoorAddress(rawAddress: String, fallbackDomain: String?): String =
        CameraAddress.normalize(rawAddress) ?: formatSipAddress(rawAddress, fallbackDomain)

    /** A link's `pair`, stored like the address it names (see [formatDoorAddress]); null for none. */
    fun formatPairAddress(raw: String?, fallbackDomain: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let { formatDoorAddress(it, fallbackDomain) }

    fun findMatchingExistingDevice(dev: AdonisDeviceConfig, fallbackDomain: String?): Device? {
        if (dev.isCamera) {
            // A camera door only ever replaces a camera door: by its address, else by its name.
            val cameras = DeviceStore.devices.filter { it.isCamera() }
            return cameras.firstOrNull { PairDoors.sameAddress(it.address, dev.address) }
                ?: cameras.firstOrNull { it.name.trim().equals(dev.name.trim(), ignoreCase = true) }
        }
        val formattedAddress = formatSipAddress(dev.address, fallbackDomain)
        DeviceStore.findDeviceByAddress(formattedAddress)?.let { return it }
        SipAddressList.split(dev.alternativeAddress).forEach { rawAlt ->
            DeviceStore.findDeviceByAddress(formatSipAddress(rawAlt, fallbackDomain))?.let { return it }
        }
        return DeviceStore.sipDoors().firstOrNull {
            it.name.trim().equals(dev.name.trim(), ignoreCase = true)
        }
    }

    /**
     * The camera doors of the link's site that its `cameras` list no longer has (only when the link has the list):
     * the import removes them. In the phone's order, so the import screen and the import agree.
     */
    fun camerasToRemove(config: AdonisConfig, siteId: String?): List<Device> {
        if (!config.camerasListed || siteId == null) return emptyList()
        val listed = config.devices.filter { it.isCamera }.map { it.address }
        return DeviceStore.devices.filter { device ->
            device.isCamera() &&
                Webhooks.siteForDoor(device.address)?.id == siteId &&
                listed.none { PairDoors.sameAddress(it, device.address) } &&
                config.devices.filter { it.isCamera }.none { findMatchingExistingDevice(it, null)?.id == device.id }
        }
    }

    fun mapDeviceType(type: String): String = when (type.lowercase().trim()) {
        "camera_stream", CameraAddress.LINK_TYPE, CameraAddress.DEVICE_TYPE -> CameraAddress.DEVICE_TYPE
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
        "switch_door", PairDoors.SWITCH_TYPE, "action_type_switch_door" -> PairDoors.SWITCH_TYPE
        else -> "action_open_door"
    }

    /** The app's buttons for a link's; a SIP door without any gets the open-door button, a camera door none. */
    fun mapActions(actions: List<AdonisActionConfig>, camera: Boolean = false): List<Action> {
        val mapped = actions.map { act ->
            val type = mapActionType(act.type)
            // The switch button is the app's own: no method, nothing sent with it.
            if (type == PairDoors.SWITCH_TYPE) Action(type, act.code.trim().ifEmpty { PairDoors.SWITCH_CODE }, null, act.icon, act.label)
            else Action(type, act.code, act.method, act.icon, act.label)
        }
        return if (camera) mapped else mapped.ifEmpty { listOf(Action("action_open_door", "#")) }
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
        // Linphone keeps the HA1 hash, not the password, once the account is saved: both are read, never logged.
        val auth = runCatching { coreContext.core.findAuthInfo(null, username, domain) }.getOrNull()
        return CurrentSip(
            username, domain, proxy, transport,
            password = auth?.password?.takeIf { it.isNotEmpty() },
            ha1 = auth?.ha1?.takeIf { it.isNotEmpty() },
            realm = auth?.realm?.takeIf { it.isNotEmpty() },
            algorithm = auth?.algorithm?.takeIf { it.isNotEmpty() }
        )
    }

    /** Compares [config] with what the phone has: what the import screen shows and pre-selects. */
    fun buildImportPlan(config: AdonisConfig): ImportPlan {
        val sip = config.sip?.let { ImportPlan.compareSip(it, currentSip()) }
        val domain = config.sip?.domain
        val devices = config.devices.mapIndexed { index, dev ->
            val match = findMatchingExistingDevice(dev, domain)?.let(::currentDevice)
            ImportPlan.compareDevice(
                index, dev, match,
                formattedAddress = { formatDoorAddress(it, domain) },
                mappedMethod = mapMethod(dev.method),
                mappedActions = mapActions(dev.actions, dev.isCamera).map { (it.type ?: "") to it.vcardValue() },
                mappedType = mapDeviceType(dev.type),
                mappedPair = formatPairAddress(dev.pair, domain)
            )
        }
        // The link's site: its webhooks are compared with that site's connection (none for a new site).
        val site = Webhooks.resolveLink(config.siteId, config.webhook, linkHasSip = config.sip != null)
        // Its camera doors that the link no longer lists go (after the link's own doors, so indexes stay put).
        val removed = camerasToRemove(config, site.existing?.id).mapIndexed { i, camera ->
            ImportPlan.removedCamera(config.devices.size + i, currentDevice(camera))
        }
        val webhook = ImportPlan.compareWebhook(config.webhook, site.existing?.let { Webhooks.config(it.id) }, linkHasSip = config.sip != null)
        return ImportPlan(sip, devices + removed, webhook, site, phoneHasSites = Webhooks.siteList().isNotEmpty())
    }

    private fun currentDevice(existing: Device) = CurrentDevice(
        existing.name, existing.address, existing.alternativeAddress,
        existing.actionsMethodType ?: corePreferences.defaultActionsMethodType ?: "",
        existing.actions.orEmpty().map { (it.type ?: "") to it.vcardValue() },
        existing.type,
        existing.pairAddress,
        existing.webrtcUrl,
        existing.zoomArea,
        existing.startZoomed
    )

    private fun transportType(transport: String?): TransportType = when (transport?.lowercase()?.trim()) {
        "tcp" -> TransportType.Tcp
        "tls" -> TransportType.Tls
        "dtls" -> TransportType.Dtls
        else -> TransportType.Udp
    }

    /** The account's route through [proxy] (`host` or `host:port`); null for none. */
    private fun proxyRoute(proxy: String?, transportType: TransportType): Address? {
        if (proxy.isNullOrBlank()) return null
        val cleanProxy = proxy.trim().removePrefix("sip:").removePrefix("sips:")
        val proxyTransport = when (transportType) {
            TransportType.Tls -> "tls"
            TransportType.Tcp -> "tcp"
            TransportType.Dtls -> "dtls"
            else -> "udp"
        }
        val scheme = if (transportType == TransportType.Tls) "sips:" else "sip:"
        return Factory.instance().createAddress("$scheme$cleanProxy;transport=$proxyTransport")
    }

    /** [config] in the form the phone's doors are stored in, for [SettingsMerge]. */
    private fun setupOf(config: AdonisConfig, fallbackDomain: String?): SettingsMerge.Setup {
        val domain = config.sip?.domain ?: fallbackDomain
        val doors = config.devices.map { dev ->
            val actions = mapActions(dev.actions, dev.isCamera)
            SettingsMerge.Door(
                CurrentDevice(
                    name = dev.name,
                    address = formatDoorAddress(dev.address, domain),
                    alternativeAddress = if (dev.isCamera) null else formatAlternativeAddresses(dev.alternativeAddress, domain),
                    method = mapMethod(dev.method),
                    actions = actions.map { (it.type ?: "") to it.vcardValue() },
                    type = mapDeviceType(dev.type),
                    pair = formatPairAddress(dev.pair, domain),
                    webrtc = dev.webrtc,
                    zoomArea = dev.zoomArea,
                    startZoomed = dev.startZoomed && dev.zoomArea != null
                ),
                actions,
                sentAddress = dev.address
            )
        }
        return SettingsMerge.Setup(config.sip, doors, config.webhook, config.devicesListed, config.camerasListed)
    }

    /**
     * Applies a pushed [config] without asking, as [SettingsMerge] decides: what the person changed on the phone stays.
     * Null when the setup needs the person, or a door could not be saved: then the import screen is the way. Main
     * thread, in one go (nothing else runs there meanwhile). The caller has checked that now is a good time
     * ([org.linhome.webhooks.AutoApply]) and that the doors are loaded.
     */
    fun applyPushed(context: Context, config: AdonisConfig): Claims.Pushed.Applied? {
        org.linhome.sites.Sites.onDoorsRead(DeviceStore.devices.map { it.address }, settled = true)
        val linkSite = Webhooks.resolveLink(config.siteId, config.webhook, linkHasSip = config.sip != null)
        val known = linkSite.existing
        val webhook = Webhooks.config(known?.id)
        // The push came over that site's webhooks; a setup that names another site is not its to apply.
        if (known == null || webhook?.host == null || !webhook.host.equals(config.claimUrl?.let(ClaimContract::hostOf), ignoreCase = true)) {
            Log.w("$TAG A pushed setup is not for the site that pushed it: asking")
            return null
        }
        val domain = config.sip?.domain
        val record = ConfigReports.lastApplied(context, known.id)?.let { (setup, skipped) ->
            val doors = skipped.optJSONArray("doors")
            SettingsMerge.Record(
                setupOf(setup, domain), skipped.optBoolean("sip"), skipped.optBoolean("webhook"),
                (0 until (doors?.length() ?: 0)).map { doors!!.optString(it) }
            )
        }
        val devices = DeviceStore.devices.toList()
        val phone = SettingsMerge.Phone(
            currentSip(),
            devices.map { device ->
                val site = Webhooks.siteForDoor(device.address)
                SettingsMerge.PhoneDoor(
                    SettingsMerge.Door(currentDevice(device), device.actions.orEmpty().toList()),
                    when {
                        // A server's own list is not the app's to change.
                        device.isRemotelyProvisionned -> SettingsMerge.Owner.OTHER_SITE
                        site == null -> SettingsMerge.Owner.NO_SITE
                        site.id == known.id -> SettingsMerge.Owner.THIS_SITE
                        else -> SettingsMerge.Owner.OTHER_SITE
                    }
                )
            },
            webhook
        )
        val changes = when (val result = SettingsMerge.merge(record, phone, setupOf(config, domain))) {
            is SettingsMerge.Ask -> {
                Log.i("$TAG A pushed setup of ${known.id} needs the person: ${result.reason}")
                return null
            }
            is SettingsMerge.Apply -> result
        }

        // The doors first: one that can't be saved stops here, with the account and the webhooks as they were.
        if (!writeDoors(changes, devices, known.id)) return null
        changes.sip?.let(::updateAccount)
        val site = Webhooks.applyLink(
            linkSite, changes.webhook, applyWebhook = changes.webhook != null, siteName = config.siteName, keepQueued = true
        ) ?: known
        val skipped = JSONObject().put("sip", changes.skippedSip).put("webhook", changes.skippedWebhook).put("doors", JSONArray(changes.skippedDoors))
        ConfigReports.recordApplied(context, site.id, config, skipped, pushed = true)
        Log.i(
            "$TAG Pushed setup of ${site.id} applied (account: ${changes.sip != null}, webhooks: ${changes.webhook != null}, " +
                "doors written: ${changes.writes.map { it.door.stored.name to it.differences }}, removed: ${changes.removals.size})"
        )
        return Claims.Pushed.Applied(site.displayName, changes.noticeable)
    }

    /** False when a door doesn't read back. [devices]: the phone's doors, as [changes] numbers them. */
    private fun writeDoors(changes: SettingsMerge.Apply, devices: List<Device>, siteId: String): Boolean {
        if (changes.writes.isEmpty() && changes.removals.isEmpty()) return true
        val added = mutableListOf<Device>()
        changes.writes.forEach { write ->
            val door = write.door.stored
            val device = write.replaces?.let { devices[it] }
            if (device == null) {
                added += Device(
                    door.type, door.name, door.address, door.method, ArrayList(write.door.actions), false,
                    door.alternativeAddress, door.pair, door.webrtc, door.zoomArea, door.startZoomed
                )
            } else {
                val oldAddress = device.address
                device.type = door.type
                device.name = door.name
                device.actionsMethodType = door.method
                device.actions = ArrayList(write.door.actions)
                device.alternativeAddress = door.alternativeAddress
                device.pairAddress = door.pair
                device.webrtcUrl = door.webrtc
                device.zoomArea = door.zoomArea
                device.startZoomed = door.startZoomed
                if (!PairDoors.sameAddress(oldAddress, door.address)) {
                    device.moveTo(door.address)
                    Webhooks.mapDoor(oldAddress, null)
                    DisabledDoors.move(oldAddress, door.address)
                    DoorAudio.move(oldAddress, door.address)
                }
            }
            Webhooks.mapDoor(door.address, siteId)
        }
        val removed = changes.removals.map { devices[it] }
        val saved = DeviceStore.saveChanges(added, removed)
        removed.forEach { Webhooks.mapDoor(it.address, null) }
        return saved
    }

    /** New values for the account the phone has: it stays the same account, and registers again with them. */
    private fun updateAccount(update: SettingsMerge.SipUpdate) {
        val core = coreContext.core
        val account = LinhomeAccount.get() ?: return
        val identity = account.params?.identityAddress ?: return
        update.newPassword?.let { password ->
            val old = core.findAuthInfo(null, identity.username ?: return, identity.domain)
            val new = Factory.instance().createAuthInfo(identity.username!!, old?.userid, password, null, null, identity.domain)
            old?.let(core::removeAuthInfo)
            core.addAuthInfo(new)
        }
        if (update.connectionChanged) {
            account.params.clone().also { params ->
                val transport = transportType(update.transport)
                params.transport = transport
                params.expires = update.expires
                params.setRoutesAddresses(proxyRoute(update.proxy, transport)?.let { arrayOf(it) } ?: emptyArray())
                account.params = params
            }
        }
        account.refreshRegister()
        Log.i("$TAG The account has new values (password: ${update.newPassword != null}, connection: ${update.connectionChanged})")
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
                // Read before anything changes, as the import screen read it (same order, same indexes).
                val removedCameras = camerasToRemove(config, linkSite.existing?.id)
                // What the person left out on the import screen, for the site's config_report: compared before anything changes.
                val skippedParts = org.linhome.webhooks.ConfigReport.skipped(
                    selection?.let { runCatching { buildImportPlan(config) }.getOrNull() }, selection
                )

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
                    val transportType = transportType(sip.transport)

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
                            proxyRoute(sip.proxy, transportType)?.also { route -> newParams.setRoutesAddresses(arrayOf(route)) }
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
                // The doors written here, by name and address: each must read back (see below).
                val written = mutableListOf<Pair<String, String>>()
                for ((index, dev) in config.devices.withIndex()) {
                    if (selection != null && index !in selection.devices) continue
                    val formattedAddress = formatDoorAddress(dev.address, config.sip?.domain)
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
                    val actionsList = ArrayList(mapActions(dev.actions, dev.isCamera))

                    if (existingDevice != null) {
                        DeviceStore.removeDevice(existingDevice)
                        devicesUpdatedCount++
                    } else {
                        devicesAddedCount++
                    }

                    val formattedAltAddress = if (dev.isCamera) null else formatAlternativeAddresses(dev.alternativeAddress, config.sip?.domain)

                    val newDevice = Device(
                        mappedType,
                        dev.name,
                        formattedAddress,
                        mappedMethod,
                        actionsList,
                        false,
                        formattedAltAddress,
                        formatPairAddress(dev.pair, config.sip?.domain),
                        dev.webrtc,
                        dev.zoomArea,
                        dev.startZoomed && dev.zoomArea != null
                    )
                    DeviceStore.persistDevice(newDevice)
                    written += dev.name to formattedAddress
                    if (existingDevice != null && org.linhome.sites.SiteRegistry.doorKey(existingDevice.address) != org.linhome.sites.SiteRegistry.doorKey(formattedAddress)) {
                        Webhooks.mapDoor(existingDevice.address, null)
                    }
                    if (doorSiteId != null) Webhooks.mapDoor(formattedAddress, doorSiteId)
                }
                // Camera doors the site no longer lists for this person: only through the import screen, when ticked.
                var devicesRemovedCount = 0
                if (selection != null) {
                    removedCameras.forEachIndexed { i, camera ->
                        if (config.devices.size + i !in selection.devices) return@forEachIndexed
                        Log.i("$TAG Removing camera door '${camera.name}' (${camera.address}): no longer in the site's list")
                        DeviceStore.removeDevice(camera)
                        Webhooks.mapDoor(camera.address, null)
                        devicesRemovedCount++
                    }
                }
                // A new site (switch on) may be the first one taking calls again: register if so.
                if (siteId != null || sipConfigured) org.linhome.entities.LinhomeAccount.applyRegistration()

                val totalChangedDevices = devicesAddedCount + devicesUpdatedCount
                if (totalChangedDevices > 0 || devicesRemovedCount > 0) {
                    DeviceStore.saveLocalDevices()
                    DeviceStore.readDevicesFromFriends()
                    DeviceStore.mutableDevices?.postValue(DeviceStore.devices)
                }

                // A door that doesn't read back is gone from the phone: say so, never "applied".
                val lost = written.filter { (_, address) -> DeviceStore.findByDoorAddress(address) == null }.map { it.first }
                if (lost.isNotEmpty()) {
                    Log.e("$TAG Doors written but not read back: $lost")
                    val errorMsg = Texts.get("adonis_autoconfig_doors_lost", lost.joinToString(", "))
                    Toast.makeText(context, errorMsg, Toast.LENGTH_LONG).show()
                    onComplete?.invoke(false, errorMsg)
                    return@launch
                }

                // What the site sent, for its config_report (only a site's own link: one with its site).
                if (siteId != null) {
                    org.linhome.webhooks.ConfigReports.recordApplied(
                        context, siteId!!, config, skippedParts, pushed = org.linhome.webhooks.PollMessages.wasPushed(context, config.claimUrl)
                    )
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
