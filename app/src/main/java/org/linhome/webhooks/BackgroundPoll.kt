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
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.linphone.core.tools.Log
import java.util.concurrent.TimeUnit

/**
 * The background check: about every [INTERVAL_MINUTES] minutes (Android's shortest periodic interval; it may run
 * later when the phone dozes), with a network, every site that lets the app poll is asked once
 * ([Webhooks.pollAllInBackground]). Without it, a site's `poll` messages (a `config_update`: "new settings") reached a
 * phone only while the app was on the screen, so a push waited until the person opened the app.
 */
object BackgroundPoll {
    const val INTERVAL_MINUTES = 15L
    private const val WORK_NAME = "adonis_open_background_poll"
    private const val TIMEOUT_MS = 20_000L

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
    }

    class Worker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            val answered = withContext(Dispatchers.Main) { Webhooks.pollAllInBackground(TIMEOUT_MS) }
            Log.i("[BackgroundPoll] Background check: $answered site(s) answered")
            return Result.success()
        }
    }
}
