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

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.linhome.BuildConfig
import org.linhome.LinhomeApplication
import org.linhome.store.DeviceStore
import org.linhome.store.DisabledDoors
import org.linhome.utils.AdonisConfig
import org.linhome.utils.AdonisProvisioner
import org.linphone.core.tools.Log
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * When the phone sends its [ConfigReport] to a site, and what it keeps for it: the last setup of each site it applied
 * ([recordApplied]: the setup as the site sent it, kept in the app's private storage like the SIP account itself, so
 * that what changed on the phone since can be told later), and when each site last got a report.
 *
 * A report goes to a site right after one of its setups is applied, then about once a day and after an app update
 * ([reportDue], from the background check and from the app's start). A site that doesn't take it (an older Adonis,
 * 404) is not sent it again for [UNSUPPORTED_BACKOFF_MS], nor before its next setup.
 */
object ConfigReports {
    private const val PREFS = "adonis_config_reports"
    const val REPORT_INTERVAL_MS = 24 * 3600_000L
    const val UNSUPPORTED_BACKOFF_MS = 7 * 24 * 3600_000L

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * A setup of [siteId] was applied: keep it (with what the import screen's [selection] left out) and report at once.
     * Main thread. A setup with no JSON of its own (an `adonis://configure` link with query parameters) is not kept.
     */
    fun recordApplied(context: Context, siteId: String, config: AdonisConfig, skipped: JSONObject, pushed: Boolean) {
        val json = config.setupJson ?: return
        val received = JSONObject()
            .put("at", now())
            .put("source", if (pushed) "pushed" else config.source?.name?.lowercase() ?: "link")
            .put("skipped", skipped)
            .put("setup", json)
        prefs(context).edit()
            .putString(receivedKey(siteId), received.toString())
            .remove(unsupportedKey(siteId))
            .apply()
        Webhooks.launchOnMain { report(context, siteId, ConfigReport.REASON_APPLIED) }
    }

    /** The setup last applied from [siteId] as it came, with what was left out of it; null when none is recorded. */
    fun lastApplied(context: Context, siteId: String): Pair<AdonisConfig, JSONObject>? {
        val stored = prefs(context).getString(receivedKey(siteId), null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val config = AdonisProvisioner.parseJson(stored.optString("setup", "")) ?: return null
        return config to (stored.optJSONObject("skipped") ?: JSONObject())
    }

    /** Every site whose report is due (a day old, or from another app version). Main thread. */
    suspend fun reportDue(context: Context) {
        val prefs = prefs(context)
        val nowMs = System.currentTimeMillis()
        Webhooks.siteList().forEach { site ->
            if (prefs.getLong(unsupportedKey(site.id), 0L) > nowMs) return@forEach
            val reason = when {
                prefs.getString(versionKey(site.id), null) != BuildConfig.VERSION_NAME -> ConfigReport.REASON_APP_UPDATED
                nowMs - prefs.getLong(sentKey(site.id), 0L) >= REPORT_INTERVAL_MS -> ConfigReport.REASON_DAILY
                else -> return@forEach
            }
            report(context, site.id, reason)
        }
    }

    /** One report to [siteId] now. Main thread. */
    suspend fun report(context: Context, siteId: String, reason: String) {
        val body = try {
            build(context, siteId, reason)
        } catch (e: Exception) {
            Log.w("[ConfigReports] Can't build the report for $siteId: ${e.javaClass.simpleName}")
            return
        }
        val outcome = Webhooks.reportConfig(siteId, body) ?: return
        val editor = prefs(context).edit()
        when (outcome) {
            WebhookEngine.ReportOutcome.SENT -> editor
                .putLong(sentKey(siteId), System.currentTimeMillis())
                .putString(versionKey(siteId), BuildConfig.VERSION_NAME)
            WebhookEngine.ReportOutcome.UNSUPPORTED -> editor
                .putLong(unsupportedKey(siteId), System.currentTimeMillis() + UNSUPPORTED_BACKOFF_MS)
            WebhookEngine.ReportOutcome.FAILED -> return
        }
        editor.apply()
    }

    private fun build(context: Context, siteId: String, reason: String): JSONObject {
        val stored = prefs(context).getString(receivedKey(siteId), null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val setupJson = stored?.optString("setup", "")?.ifEmpty { null }
        val config = setupJson?.let { AdonisProvisioner.parseJson(it) }
        val received = stored?.let {
            JSONObject()
                .put("at", it.optString("at"))
                .put("source", it.optString("source"))
                .put("skipped", it.optJSONObject("skipped") ?: JSONObject())
                .put("setup", ConfigReport.sanitizedSetup(setupJson) ?: JSONObject.NULL)
        }
        val localChanges = config?.let { ConfigReport.localChanges(AdonisProvisioner.buildImportPlan(it)) } ?: JSONArray()
        val prefs = LinhomeApplication.corePreferences
        val site = Webhooks.siteList().firstOrNull { it.id == siteId }
        val disabled = DeviceStore.devices
            .filter { Webhooks.siteForDoor(it.address)?.id == siteId && DisabledDoors.isDisabled(it) }
            .map { it.name }
        val app = ConfigReport.appSettings(
            ConfigReport.AppSettings(
                callsEnabled = prefs.appEnabled,
                siteCallsEnabled = site?.callsEnabled ?: true,
                autoCloseEnabled = prefs.silentAcceptTimerEnabled,
                autoCloseSeconds = prefs.silentAcceptTimerSeconds,
                backgroundMode = prefs.keepServiceAlive,
                notifyAnsweredElsewhere = prefs.notifyAnsweredElsewhere,
                showLatestSnapshot = prefs.showLatestSnapshot,
                saveCallVideos = prefs.saveCallVideos,
                autoApplySettings = prefs.autoApplySettings,
                disabledDoors = disabled
            )
        )
        return ConfigReport.body(reason, received, localChanges, ConfigReport.webhook(Webhooks.config(siteId)), app)
    }

    private fun now(): String = OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    private fun receivedKey(siteId: String) = "received:$siteId"
    private fun sentKey(siteId: String) = "sent_at:$siteId"
    private fun versionKey(siteId: String) = "sent_version:$siteId"
    private fun unsupportedKey(siteId: String) = "unsupported_until:$siteId"
}
