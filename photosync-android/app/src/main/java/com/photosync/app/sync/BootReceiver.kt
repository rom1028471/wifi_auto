package com.photosync.app.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.photosync.app.PhotoSyncApplication

/**
 * Приёмник для запуска сервисов после перезагрузки устройства
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Log.d(TAG, "Boot completed, starting PhotoSync services")

            val app = context.applicationContext as? PhotoSyncApplication ?: return
            val prefs = app.prefs

            if (prefs.autoSyncEnabled && prefs.isConfigured()) {
                // Запускаем сервис мониторинга Wi-Fi
                WifiMonitorService.start(context)
                // Настраиваем WorkManager
                SyncWorker.schedulePeriodicSync(context)
                Log.d(TAG, "Auto-sync services started")
            }
        }
    }
}
