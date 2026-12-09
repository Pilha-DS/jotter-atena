/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Jotter
 *
 * Jotter is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Jotter is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Jotter.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.jotter.jobs

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.openappslabs.jotter.data.sync.SyncEngine
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit

/**
 * One sync round on WorkManager, for when the app process is not alive.
 *
 * The in-process loop ([SyncEngine.start]) only runs while Android keeps the
 * process: when it is frozen or killed, nothing pulls the notes written on the
 * desktop, and the user had to open Jotter to see them. WorkManager restarts
 * the process for this worker, so the pull happens on schedule instead.
 *
 * The round itself is the same as the app's: it probes the local daemon, wakes
 * it when the screen is in front, and lets a failed round fall to the next
 * tick — no retry loop here, the periodic schedule is the retry.
 */
class SyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val engine = EntryPointAccessors
            .fromApplication(applicationContext, SyncWorkerEntryPoint::class.java)
            .syncEngine()
        return runCatching {
            engine.syncNow()
            Result.success()
        }.onFailure {
            // A throttled or broken daemon must not turn into a WorkManager
            // backoff storm; the next periodic tick is soon enough.
            Log.w(TAG, "background sync failed: ${it.message}")
        }.getOrDefault(Result.success())
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface SyncWorkerEntryPoint {
        fun syncEngine(): SyncEngine
    }

    companion object {
        private const val TAG = "JotterSyncWorker"
        private const val UNIQUE_NAME = "jotter-atena-sync"

        /** WorkManager's floor; the fast cadence lives in the app process. */
        private const val INTERVAL_MINUTES = 15L

        /** Idempotent: called once from `Application.onCreate`. */
        fun schedulePeriodic(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SyncWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES).build()
            )
        }
    }
}
