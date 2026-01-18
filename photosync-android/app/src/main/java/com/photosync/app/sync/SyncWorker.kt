package com.photosync.app.sync

import android.content.Context
import android.util.Log
import androidx.work.*
import com.photosync.app.PhotoSyncApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class SyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "SyncWorker"
        private const val UNIQUE_WORK_NAME = "photosync_auto_sync"

        fun schedulePeriodicSync(context: Context) {
            val app = context.applicationContext as? PhotoSyncApplication ?: return
            val prefs = app.prefs

            if (!prefs.autoSyncEnabled || !prefs.isConfigured()) {
                Log.d(TAG, "Auto-sync disabled or not configured, canceling work")
                WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED) // Wi-Fi only
                .apply {
                    if (prefs.syncOnlyWhenCharging) {
                        setRequiresCharging(true)
                    }
                }
                .build()

            val syncRequest = PeriodicWorkRequestBuilder<SyncWorker>(
                15, TimeUnit.MINUTES // Minimum interval
            )
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    1, TimeUnit.MINUTES
                )
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                syncRequest
            )

            Log.d(TAG, "Periodic sync scheduled")
        }

        fun cancelPeriodicSync(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
            Log.d(TAG, "Periodic sync canceled")
        }

        fun runSyncNow(context: Context) {
            val app = context.applicationContext as? PhotoSyncApplication ?: return
            val prefs = app.prefs

            if (!prefs.isConfigured()) {
                Log.d(TAG, "Server not configured")
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val syncRequest = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueue(syncRequest)
            Log.d(TAG, "One-time sync enqueued")
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        Log.d(TAG, "SyncWorker started")

        val app = applicationContext as? PhotoSyncApplication
        if (app == null) {
            Log.e(TAG, "Application context not available")
            return@withContext Result.failure()
        }

        val prefs = app.prefs

        if (!prefs.isConfigured()) {
            Log.d(TAG, "Server not configured")
            return@withContext Result.failure()
        }

        // Check Wi-Fi SSID if specified
        if (prefs.homeWifiSsid.isNotBlank()) {
            val currentSsid = getCurrentWifiSsid()
            if (currentSsid != prefs.homeWifiSsid) {
                Log.d(TAG, "Not on home Wi-Fi: current=$currentSsid, home=${prefs.homeWifiSsid}")
                return@withContext Result.retry()
            }
        }

        try {
            // Start foreground service for actual sync
            SyncService.start(applicationContext)
            return@withContext Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Sync failed", e)
            return@withContext Result.retry()
        }
    }

    private fun getCurrentWifiSsid(): String? {
        return try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE)
                as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val ssid = wifiManager.connectionInfo?.ssid
            ssid?.removePrefix("\"")?.removeSuffix("\"")?.takeIf {
                it.isNotBlank() && it != "<unknown ssid>"
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting SSID", e)
            null
        }
    }
}
