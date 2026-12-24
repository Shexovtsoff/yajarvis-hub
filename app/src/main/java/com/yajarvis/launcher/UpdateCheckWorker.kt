package com.yajarvis.launcher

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
import java.util.concurrent.TimeUnit

class UpdateCheckWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = SecretStore(applicationContext)
        val saved = store.loadSavedSpeakers()
        if (saved.isEmpty()) return@withContext Result.success()

        val updated = saved.map { item ->
            val online = SpeakerApi.probePanel(item.ip, item.port)
            if (!online) return@map item.copy(online = false)

            val houseName = SpeakerApi.fetchHouseName(item.baseUrl)
            if (houseName != null) store.setCachedHouseName(item.id, houseName)
            val info = SpeakerApi.fetchUpdates(item.baseUrl)
            val merged = item.copy(
                online = true,
                houseName = houseName ?: item.houseName,
                coreUpdateVersion = info?.coreUpdateVersion ?: item.coreUpdateVersion,
                pluginUpdateCount = info?.pluginUpdates?.size ?: item.pluginUpdateCount,
            )
            if (info != null) {
                UpdateNotifier.handleUpdates(applicationContext, store, merged, info)
            }
            merged
        }
        store.saveSpeakers(updated)
        Result.success()
    }

    companion object {
        private const val WORK_NAME = "yajarvis_update_check"

        fun schedule(context: Context, enabled: Boolean, intervalMinutes: Int = 30) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val minutes = intervalMinutes.coerceIn(15, 180).toLong()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<UpdateCheckWorker>(minutes, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }
}
