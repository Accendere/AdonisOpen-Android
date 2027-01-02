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

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.linhome.LinhomeApplication
import org.linphone.core.tools.Log
import java.util.concurrent.TimeUnit

/**
 * The background check: every site that lets the app poll is asked once ([Webhooks.pollAllInBackground]), so what a
 * site pushed (a `config_update`: "new settings") reaches a phone whose app is not on the screen.
 *
 * Two clocks ask, and a check that is already running is shared ([WebhookEngine.pollNow]):
 * - an alarm about every [ALARM_INTERVAL_MINUTES] minutes ([AlarmReceiver]), allowed while the phone dozes (Android
 *   then lets such an alarm fire about every 9 minutes at most, so this is the shortest that keeps its pace);
 * - WorkManager about every [INTERVAL_MINUTES] minutes (its shortest periodic interval), as the fallback when the
 *   alarm is lost (the app was force-stopped, or updated).
 */
object BackgroundPoll {
    const val INTERVAL_MINUTES = 15L
    const val ALARM_INTERVAL_MINUTES = 10L
    private const val WORK_NAME = "adonis_open_background_poll"
    private const val TIMEOUT_MS = 20_000L
    private const val ALARM_REQUEST_CODE = 7399

    fun schedule(context: Context) {
        try {
            val request = PeriodicWorkRequestBuilder<Worker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        } catch (e: Exception) {
            Log.w("[BackgroundPoll] Can't schedule the background check: $e")
        }
        scheduleAlarm(context)
    }

    /** The next alarm, [ALARM_INTERVAL_MINUTES] from now; it replaces any alarm already set. */
    private fun scheduleAlarm(context: Context) {
        try {
            val app = context.applicationContext
            val alarms = app.getSystemService(AlarmManager::class.java) ?: return
            val intent = PendingIntent.getBroadcast(
                app, ALARM_REQUEST_CODE, Intent(app, AlarmReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val at = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(ALARM_INTERVAL_MINUTES)
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, intent)
        } catch (e: Exception) {
            Log.w("[BackgroundPoll] Can't set the background check alarm: $e")
        }
    }

    private suspend fun check(trigger: String) {
        val answered = withContext(Dispatchers.Main) { Webhooks.pollAllInBackground(TIMEOUT_MS) }
        Log.i("[BackgroundPoll] Background check ($trigger): $answered site(s) answered")
        withContext(Dispatchers.Main) {
            // What an earlier check left waiting (a call, a site that didn't answer), then this one's.
            PollMessages.resume(LinhomeApplication.instance)
            PollMessages.awaitChecks()
        }
        // The daily config_report rides along (ConfigReports): nothing when none is due.
        withContext(Dispatchers.Main) { ConfigReports.reportDue(LinhomeApplication.instance) }
    }

    class Worker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            check("work")
            return Result.success()
        }
    }

    /** The alarm: one check, then the next alarm. Starting the app process for it also sets up [Webhooks]. */
    class AlarmReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            scheduleAlarm(context)
            val pending = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
                try {
                    check("alarm")
                } catch (e: Exception) {
                    Log.w("[BackgroundPoll] Background check failed: $e")
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
