package com.photosync.app

import android.app.Application
import android.util.Log
import com.photosync.app.data.AppDatabase
import com.photosync.app.sync.WifiMonitorService
import com.photosync.app.util.SecurePrefs
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class PhotoSyncApplication : Application() {

    companion object {
        private const val TAG = "PhotoSyncApp"
    }

    lateinit var database: AppDatabase
        private set

    lateinit var prefs: SecurePrefs
        private set

    // SharedFlow для передачи логов из фоновой синхронизации в UI
    private val _backgroundLogs = MutableSharedFlow<String>(extraBufferCapacity = 100)
    val backgroundLogs: SharedFlow<String> = _backgroundLogs.asSharedFlow()

    fun emitBackgroundLog(message: String) {
        _backgroundLogs.tryEmit(message)
    }

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(this)
        prefs = SecurePrefs(this)

        // Автозапуск сервиса мониторинга Wi-Fi если включена автосинхронизация
        if (prefs.autoSyncEnabled && prefs.isConfigured()) {
            Log.d(TAG, "Starting WifiMonitorService on app startup")
            WifiMonitorService.start(this)
        }
    }
}
