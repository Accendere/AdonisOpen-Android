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

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.linhome.MainActivity
import org.linhome.R
import org.linhome.claim.ClaimContract
import org.linhome.claim.Claims
import org.linhome.customisation.Texts
import org.linphone.core.tools.Log
import java.net.URI

/** What a poll message asks for, read from its JSON (pure, for tests). */
sealed class PollMessage {
    /** New settings from the site: [claimUrl] is a claim bound to this phone; [summary] the site's one-liner. */
    data class ConfigUpdate(val id: String?, val claimUrl: String, val summary: String?) : PollMessage() {
        override fun toString() = "ConfigUpdate(id=$id, host=${ClaimContract.hostOf(claimUrl)}, summary=$summary)"
    }

    /**
     * The site switched this phone's door calls for it (its card, an admin, a schedule): [enabled] for the site whose
     * poll brought it, [by] who did it (a name to show), [at] when (ISO 8601, as sent).
     */
    /** [self]: the person changed it themselves (on the card), so the phone says nothing. */
    data class ReceiveCalls(val id: String?, val enabled: Boolean, val by: String?, val at: String?, val self: Boolean = false) : PollMessage()

    /**
     * Where [door] (its name on the phone) rings changed on the site (`routing_changed`, any cause, this phone's own
     * change included): [current] null is nowhere. [currentLabel] is a hint to show at once; the app asks `routing`
     * again for the full answer.
     */
    data class RoutingChanged(val id: String?, val door: String, val current: String?, val currentLabel: String?, val at: String?) : PollMessage()

    /** A type this app doesn't know, or a message it can't use: acknowledged and ignored. */
    data class Ignored(val id: String?, val why: String) : PollMessage()

    companion object {
        /**
         * Reads [json]. A `config_update` must carry an https claim URL on the same host as the webhooks
         * ([webhookHost]): the poll answer is authenticated, but a claim elsewhere is refused anyway.
         */
        fun parse(json: JSONObject, webhookHost: String?): PollMessage {
            val id = json.optString("id", "").ifEmpty { null }
            return when (val type = json.optString("type", "")) {
                "config_update" -> {
                    val claimUrl = ClaimContract.validate(json.optString("claim_url", ""))
                        ?: return Ignored(id, "config_update without a valid https claim_url")
                    val host = runCatching { URI(claimUrl).host?.lowercase() }.getOrNull()
                    if (webhookHost == null || host != webhookHost) {
                        return Ignored(id, "config_update claim on another host than the webhooks")
                    }
                    ConfigUpdate(id, claimUrl, json.optString("summary", "").trim().ifEmpty { null })
                }
                "receive_calls" -> {
                    // Only a real JSON boolean: a missing or odd value must never switch calls on or off.
                    val enabled = json.opt("enabled") as? Boolean
                        ?: return Ignored(id, "receive_calls without a boolean 'enabled'")
                    ReceiveCalls(
                        id, enabled,
                        json.optString("by", "").trim().ifEmpty { null }?.take(80),
                        json.optString("at", "").trim().ifEmpty { null },
                        json.opt("self") == true
                    )
                }
                "routing_changed" -> {
                    fun field(key: String): String? =
                        if (!json.has(key) || json.isNull(key)) null else json.opt(key)?.toString()?.trim()?.ifEmpty { null }
                    val door = field("door") ?: return Ignored(id, "routing_changed without a door")
                    RoutingChanged(id, door, field("current"), field("current_label"), field("at"))
                }
                else -> Ignored(id, "unknown type '$type'")
            }
        }
    }
}

/**
 * Handles what `poll` brought (Adonis `docs/features/adonis-open-webhooks.md`, "poll messages").
 * The engine has already queued every id for acknowledgement.
 *
 * `routing_changed`: where one of the person's doors rings changed; the Doors screen shows the hint at once and
 * asks the site again ([DoorRoutings]).
 *
 * `receive_calls`: the site switched this phone's door calls for it (see [Webhooks.applyReceiveCalls]); a quiet
 * notification says so, and by whom.
 *
 * `config_update`: applied without asking when the person lets it ([AutoApply]; a quiet notification says so when they
 * can notice it), once no call is on; it stays pending until then, also across a restart ([resume]). When the setting
 * is off, or the setup needs the person ([org.linhome.utils.SettingsMerge.Ask]): unless the phone already has exactly
 * those settings ([Claims.settleIfNothingChanges]), a notification "<site> has new settings"; tapping it opens the
 * claim (fetch, import screen, confirm), exactly as an `adonis://claim` link. Pushed claims are remembered so that
 * dismissing the import screen tells the site ([wasPushed], [Claims.decline][org.linhome.claim.Claims.decline]), and
 * with them the site's summary of what changed, which the import screen shows on top ([pushedSummary]).
 *
 * Each site (the claim URL's host) has its own pending push and its own notification ([notificationIdFor]): two sites
 * pushing close together give two notifications, and settling one leaves the other alone.
 */
object PollMessages {
    private const val CHANNEL_ID = "adonis_open_site_updates"
    /** The first of the config-update notification ids; each site gets its own above it ([notificationIdFor]). */
    private const val CONFIG_UPDATE_NOTIFICATION_BASE = 7400
    private const val CONFIG_UPDATE_NOTIFICATION_SPAN = 4096
    private const val RECEIVE_CALLS_NOTIFICATION_ID = 7342
    private const val PREFS = "adonis_poll_messages"

    /** After a call ends: switching to the pair door hangs up and calls again within a moment. */
    private const val RESUME_DELAY_MS = 5_000L

    /** A site that doesn't answer is asked again at the next checks; the person is told after this many. */
    private const val TRIES_BEFORE_TELLING = 3

    /** [host] is the webhook host of the site whose poll brought [messages], [siteId] that site. Main thread. */
    fun handle(context: Context, messages: List<JSONObject>, host: String?, siteId: String?) {
        messages.forEach { json ->
            when (val message = PollMessage.parse(json, host)) {
                is PollMessage.ConfigUpdate -> {
                    Log.i("[PollMessages] $message")
                    remember(context, message.claimUrl, message.summary)
                    offer(context, message.claimUrl, fresh = true)
                }
                is PollMessage.ReceiveCalls -> {
                    Log.i("[PollMessages] $message for site $siteId")
                    val site = siteId?.let { Webhooks.applyReceiveCalls(it, message.enabled) }
                    if (site == null) {
                        Log.w("[PollMessages] receive_calls for an unknown site, ignored")
                    } else if (!message.self) {
                        notifyReceiveCalls(context, site.displayName, message)
                    }
                }
                is PollMessage.RoutingChanged -> {
                    Log.i("[PollMessages] $message for site $siteId")
                    if (siteId != null) DoorRoutings.onRoutingChanged(siteId, message.door, message.current, message.currentLabel)
                }
                is PollMessage.Ignored -> Log.w("[PollMessages] Ignoring message ${message.id}: ${message.why}")
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val checks = mutableListOf<Job>()

    /** One pushed setup at a time: each reads the phone as the one before left it. */
    private val oneAtATime = Mutex()
    private val underWay = mutableSetOf<String>()
    private var resumeJob: Job? = null

    /** Applies, asks about or leaves waiting the setup pushed as [claimUrl] ([AutoApply.step]). Main thread. */
    private fun offer(context: Context, claimUrl: String, fresh: Boolean) {
        if (!underWay.add(claimUrl)) return
        track(scope.launch {
            try {
                oneAtATime.withLock { decide(context, claimUrl, fresh) }
            } finally {
                underWay -= claimUrl
            }
        })
    }

    private suspend fun decide(context: Context, claimUrl: String, fresh: Boolean) {
        if (!wasPushed(context, claimUrl)) return
        val host = ClaimContract.hostOf(claimUrl)
        when (val step = AutoApply.step(AutoApply.enabled, AutoApply.busy(), told(context, claimUrl), fresh)) {
            AutoApply.Step.NOTHING -> {}
            AutoApply.Step.WAIT -> Log.i("[PollMessages] New settings from $host wait: a call or an editor is open")
            // A notification only when the pushed setup would change something: one the phone already has (applied from
            // a link or a QR code meanwhile) is settled quietly. When the site can't be asked, the person is told too.
            AutoApply.Step.ASK ->
                if (!Claims.settleIfNothingChanges(context, claimUrl)) tell(context, claimUrl, AutoApply.Told.SETTING_OFF)
            AutoApply.Step.APPLY -> {
                val result = Claims.applyPushed(context, claimUrl)
                Log.i("[PollMessages] New settings from $host ($step): ${result.javaClass.simpleName}")
                when (result) {
                    is Claims.Pushed.Applied -> {
                        val summary = pushedSummary(context, claimUrl)
                        settled(context, claimUrl)
                        if (result.noticeable) notifyConfigApplied(context, host, result.siteName, summary)
                    }
                    Claims.Pushed.Gone -> settled(context, claimUrl)
                    Claims.Pushed.NotNow -> {}
                    Claims.Pushed.NoAnswer -> {
                        val prefs = prefs(context)
                        val tries = prefs.getInt(triesKey(claimUrl), 0) + 1
                        prefs.edit().putInt(triesKey(claimUrl), tries).apply()
                        // Still tried after that: answered later, it is applied and this notification goes.
                        if (tries == TRIES_BEFORE_TELLING) notifyConfigUpdate(context, claimUrl)
                    }
                    Claims.Pushed.NeedsThem -> tell(context, claimUrl, AutoApply.Told.NEEDS_THEM)
                }
            }
        }
    }

    private fun tell(context: Context, claimUrl: String, why: AutoApply.Told) {
        // Applied or dismissed, or replaced by a newer push, meanwhile.
        if (!wasPushed(context, claimUrl)) return
        prefs(context).edit().putString(toldKey(claimUrl), why.name).apply()
        notifyConfigUpdate(context, claimUrl)
    }

    private fun told(context: Context, claimUrl: String): AutoApply.Told =
        prefs(context).getString(toldKey(claimUrl), null)?.let { name -> AutoApply.Told.values().firstOrNull { it.name == name } }
            ?: AutoApply.Told.NO

    /** Looks again at every pushed setup not settled yet. Main thread. */
    fun resume(context: Context) {
        val app = context.applicationContext
        pushed(app).forEach { offer(app, it, fresh = false) }
    }

    /** [resume] in a few seconds (asked again meanwhile: a few seconds after that). Main thread. */
    fun resumeSoon(context: Context) {
        val app = context.applicationContext
        if (pushed(app).isEmpty()) return
        resumeJob?.cancel()
        resumeJob = scope.launch {
            delay(RESUME_DELAY_MS)
            resume(app)
        }
    }

    /** A setup was just applied: what was pushed and is now on the phone needs no notification any more. */
    fun recheckPushed(context: Context) {
        pushed(context).forEach { url ->
            track(scope.launch { oneAtATime.withLock { if (wasPushed(context, url)) Claims.settleIfNothingChanges(context, url) } })
        }
    }

    /** Waits for the checks under way, so a background check doesn't end before its notification is up. */
    suspend fun awaitChecks() {
        checks.toList().joinAll()
    }

    private fun track(job: Job) {
        checks.removeAll { it.isCompleted }
        checks += job
    }

    /** Whether [claimUrl] came from a pushed `config_update` (so dismissing it is reported). */
    fun wasPushed(context: Context, claimUrl: String?): Boolean =
        claimUrl != null && claimUrl in pushed(context)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun pushed(context: Context): Set<String> = prefs(context).getStringSet("pushed", emptySet())!!.toSet()

    /** What the site said changed in the pushed [claimUrl] (`config_update`'s summary), null when none or not pushed. */
    fun pushedSummary(context: Context, claimUrl: String?): String? {
        if (!wasPushed(context, claimUrl)) return null
        return prefs(context).getString(summaryKey(claimUrl!!), null)?.takeIf { it.isNotBlank() }
    }

    /** Done with [claimUrl] (applied or dismissed): forget it and clear its site's notification. */
    fun settled(context: Context, claimUrl: String?) {
        if (claimUrl == null) return
        val pushed = pushed(context)
        if (claimUrl in pushed) {
            prefs(context).edit().putStringSet("pushed", pushed - claimUrl).also { forget(it, claimUrl) }.apply()
            NotificationManagerCompat.from(context).cancel(notificationIdFor(ClaimContract.hostOf(claimUrl)))
        }
    }

    /**
     * [pushed] with [claimUrl] in place of the claim pushed before by the same site (the claim URL's host): only a
     * site's latest push matters, the site superseded its older ones; other sites' pushes stay.
     */
    fun withPush(pushed: Set<String>, claimUrl: String): Set<String> {
        val host = ClaimContract.hostOf(claimUrl)
        return pushed.filterNot { ClaimContract.hostOf(it) == host }.toSet() + claimUrl
    }

    /** The settings notification of the site at [host]: one per site, the same for every push of that site. */
    fun notificationIdFor(host: String): Int =
        CONFIG_UPDATE_NOTIFICATION_BASE + Math.floorMod(host.lowercase().hashCode(), CONFIG_UPDATE_NOTIFICATION_SPAN)

    private fun summaryKey(claimUrl: String) = "summary:$claimUrl"
    private fun toldKey(claimUrl: String) = "told:$claimUrl"
    private fun triesKey(claimUrl: String) = "tries:$claimUrl"

    private fun forget(editor: SharedPreferences.Editor, claimUrl: String) {
        editor.remove(summaryKey(claimUrl)).remove(toldKey(claimUrl)).remove(triesKey(claimUrl))
    }

    private fun remember(context: Context, claimUrl: String, summary: String?) {
        val before = pushed(context)
        val after = withPush(before, claimUrl)
        // "summary"/"summary_claim" were the single summary of versions before one-per-site.
        val editor = prefs(context).edit().putStringSet("pushed", after).remove("summary").remove("summary_claim")
        (before - after).forEach { forget(editor, it) }
        if (!summary.isNullOrBlank()) editor.putString(summaryKey(claimUrl), summary)
        // Written now: the message is acknowledged next, and the setup may wait for a call to end.
        editor.commit()
    }

    /**
     * Quiet (no sound, no vibration, low priority): the switch already changed, there is nothing to do, it only
     * explains why the phone's switch moved. A newer change replaces it.
     */
    private fun notifyReceiveCalls(context: Context, siteName: String, message: PollMessage.ReceiveCalls) {
        notifyQuietly(
            context, RECEIVE_CALLS_NOTIFICATION_ID,
            Texts.get(if (message.enabled) "site_receive_calls_on_title" else "site_receive_calls_off_title", siteName),
            message.by?.let { Texts.get("site_receive_calls_by", it) } ?: Texts.get("site_receive_calls_text")
        )
    }

    /** As quiet: the settings of the site at [host] are already applied. In the place of its "has new settings". */
    private fun notifyConfigApplied(context: Context, host: String, siteName: String, summary: String?) =
        notifyQuietly(context, notificationIdFor(host), Texts.get("site_updated_title", siteName), summary ?: Texts.get("site_updated_text"))

    private fun notifyQuietly(context: Context, id: Int, title: String, text: String) {
        val manager = NotificationManagerCompat.from(context)
        ensureChannel(manager)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_door)
            .setContentTitle(title)
            .setContentText(text)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        try {
            manager.notify(id, notification)
        } catch (e: SecurityException) {
            Log.w("[PollMessages] Can't show a notice (no permission)")
        }
    }

    private fun ensureChannel(manager: NotificationManagerCompat) {
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(Texts.get("site_updates_channel_name"))
                .build()
        )
    }

    private fun notifyConfigUpdate(context: Context, claimUrl: String) {
        val manager = NotificationManagerCompat.from(context)
        ensureChannel(manager)
        // The claim URL travels inside the app only (explicit intent to our own activity).
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse("adonis://claim").buildUpon().appendQueryParameter("url", claimUrl).build()
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val site = ClaimContract.hostOf(claimUrl)
        val id = notificationIdFor(site)
        val pending = PendingIntent.getActivity(
            context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_door)
            .setContentTitle(Texts.get("site_updates_title", site))
            .setContentText(pushedSummary(context, claimUrl) ?: Texts.get("site_updates_text"))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        try {
            manager.notify(id, notification)
        } catch (e: SecurityException) {
            Log.w("[PollMessages] Can't show the settings notification (no permission)")
        }
    }
}
