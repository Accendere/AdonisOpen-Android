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
package org.linhome.webhooks

import org.json.JSONArray
import org.json.JSONObject
import org.linhome.utils.ImportChange
import org.linhome.utils.ImportPlan
import org.linhome.utils.ImportSelection
import java.security.MessageDigest

/**
 * `config_report`: what this phone runs for one site, so the site can tell whether the phone has the settings it
 * would hand out now (Adonis `docs/features/adonis-open-webhooks.md`, "config_report"). The body, over the common one:
 *
 * - `reason`: why now: `applied` (a setup of this site was just applied), `daily`, `app_updated`;
 * - `received`: the last setup of this site the phone applied, or null when it has none recorded (applied before
 *   this version): `at`, `source` (scanned, claim, pushed, pairing, link), `setup` (the setup exactly as the site sent
 *   it, its secrets replaced by [secretHash]: the site compares it with what it would send now) and `skipped` (what
 *   the person left unticked on the import screen: `sip`, `webhook`, `doors` by address);
 * - `local_changes`: how the phone differs from that setup now ([localChanges]: what importing it again would
 *   change): unticked parts and edits made on the phone. These are the person's own, never something to fix;
 * - `webhook`: the connection in use (`events`, `poll_mode`, `polling_interval`, `edited_locally`);
 * - `app`: the app's own settings ([appSettings]).
 *
 * Nothing secret is sent: the SIP password and the webhook token only as [secretHash].
 */
object ConfigReport {
    const val REASON_APPLIED = "applied"
    const val REASON_DAILY = "daily"
    const val REASON_APP_UPDATED = "app_updated"

    /** `sha256:` and the first 16 hex digits of the SHA-256 of [value] (UTF-8): enough to tell two values apart. */
    fun secretHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return "sha256:" + digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * [setupJson] (a setup as the site sent it) with its secrets replaced by [secretHash]: `sip.password` (or `pass`),
     * the same at the top level for a flat setup, and `webhook_token`. Null when it isn't a JSON object.
     */
    fun sanitizedSetup(setupJson: String?): JSONObject? {
        val root = runCatching { JSONObject(setupJson ?: return null) }.getOrNull() ?: return null
        hashSecrets(root, listOf("password", "pass", "webhook_token"))
        root.optJSONObject("sip")?.let { hashSecrets(it, listOf("password", "pass")) }
        return root
    }

    private fun hashSecrets(obj: JSONObject, keys: List<String>) {
        keys.forEach { key ->
            val value = obj.opt(key)
            if (value is String && value.isNotEmpty()) obj.put(key, secretHash(value))
        }
    }

    /**
     * `received.skipped`: what the person left out on the import screen: the parts of [plan] (built before applying)
     * that would have changed something and that [selection] did not keep. A part that was already the same on the
     * phone is not ticked by default and left out of nothing. Nothing for a setup applied without the screen.
     */
    fun skipped(plan: ImportPlan?, selection: ImportSelection?): JSONObject {
        val skipped = JSONObject().put("sip", false).put("webhook", false).put("doors", JSONArray())
        if (plan == null || selection == null) return skipped
        skipped.put("sip", plan.sip != null && plan.sip.change != ImportChange.UNCHANGED && !selection.sip)
        skipped.put("webhook", plan.webhook != null && plan.webhook.change != ImportChange.UNCHANGED && !selection.webhook)
        val doors = plan.devices
            .filter { it.change != ImportChange.UNCHANGED && it.change != ImportChange.REMOVED && it.index !in selection.devices }
            .map { it.incoming.address }
        return skipped.put("doors", JSONArray(doors))
    }

    /**
     * `local_changes`: what importing the recorded setup again would change ([plan], as the import screen compares
     * it), one entry per part: `{"part": "sip"|"door"|"webhook", "change": "new"|"changed"|"removed",
     * "differences": [...]}`, doors with their `name` and `address`. A door `new` here is one the phone doesn't have.
     */
    fun localChanges(plan: ImportPlan): JSONArray {
        val changes = JSONArray()
        plan.sip?.takeIf { it.change != ImportChange.UNCHANGED }?.let {
            changes.put(entry("sip", it.change, it.differences))
        }
        plan.devices.filter { it.change != ImportChange.UNCHANGED }.forEach {
            val door = entry("door", it.change, it.differences).put("name", it.incoming.name).put("address", it.incoming.address)
            // Buttons are no secret: both sides, so the site can tell what differs.
            it.actionsNow?.let { now -> door.put("actions_phone", JSONArray(now)) }
            it.actionsSetup?.let { setup -> door.put("actions_setup", JSONArray(setup)) }
            changes.put(door)
        }
        plan.webhook?.takeIf { it.change != ImportChange.UNCHANGED }?.let {
            changes.put(entry("webhook", it.change, it.differences).put("edited_locally", it.replacesLocalEdits))
        }
        return changes
    }

    private fun entry(part: String, change: ImportChange, differences: List<String>) = JSONObject()
        .put("part", part)
        .put("change", change.name.lowercase())
        .put("differences", JSONArray(differences))

    /** `webhook`: the connection in use, without its token. */
    fun webhook(config: WebhookConfig?): JSONObject? = config?.let {
        JSONObject()
            .put("events", it.events?.sorted()?.let(::JSONArray) ?: JSONObject.NULL)
            .put("poll_mode", it.pollMode.wireName)
            .put("polling_interval", it.pollingIntervalSeconds)
            .put("edited_locally", it.editedLocally)
    }

    /** The app's own settings, as the person set them. */
    data class AppSettings(
        val callsEnabled: Boolean,
        val siteCallsEnabled: Boolean,
        val autoCloseEnabled: Boolean,
        val autoCloseSeconds: Int,
        val backgroundMode: Boolean,
        val notifyAnsweredElsewhere: Boolean,
        val showLatestSnapshot: Boolean,
        val saveCallVideos: Boolean,
        val autoApplySettings: Boolean,
        /** This site's doors switched off on the phone, by name. */
        val disabledDoors: List<String>
    )

    fun appSettings(settings: AppSettings): JSONObject = JSONObject()
        .put("calls_enabled", settings.callsEnabled)
        .put("site_calls_enabled", settings.siteCallsEnabled)
        .put("auto_close", JSONObject().put("enabled", settings.autoCloseEnabled).put("seconds", settings.autoCloseSeconds))
        .put("background_mode", settings.backgroundMode)
        .put("notify_answered_elsewhere", settings.notifyAnsweredElsewhere)
        .put("show_latest_snapshot", settings.showLatestSnapshot)
        .put("save_call_videos", settings.saveCallVideos)
        .put("auto_apply_settings", settings.autoApplySettings)
        .put("disabled_doors", JSONArray(settings.disabledDoors.sorted()))

    /** The report's fields (the common ones, device id and app version among them, are the engine's). */
    fun body(reason: String, received: JSONObject?, localChanges: JSONArray, webhook: JSONObject?, app: JSONObject): JSONObject =
        JSONObject()
            .put("reason", reason)
            .put("received", received ?: JSONObject.NULL)
            .put("local_changes", localChanges)
            .put("webhook", webhook ?: JSONObject.NULL)
            .put("app", app)
}
