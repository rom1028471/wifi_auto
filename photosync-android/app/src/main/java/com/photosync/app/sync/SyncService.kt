package com.photosync.app.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.photosync.app.MainActivity
import com.photosync.app.PhotoSyncApplication
import com.photosync.app.R
import kotlinx.coroutines.*

class SyncService : Service() {

    companion object {
        const val CHANNEL_ID = "photosync_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.photosync.START_SYNC"
        const val ACTION_STOP = "com.photosync.STOP_SYNC"

        private var isRunning = false

        fun isRunning(): Boolean = isRunning

        private const val TAG = "SyncService"

        fun start(context: Context) {
            android.util.Log.i(TAG, "start() called, isRunning=$isRunning")
            if (isRunning) {
                android.util.Log.i(TAG, "start() - already running, skipping")
                return
            }
            val intent = Intent(context, SyncService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                android.util.Log.i(TAG, "start() - service started successfully")
            } catch (e: Exception) {
                android.util.Log.e(TAG, "start() - FAILED: ${e.message}", e)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SyncService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var syncJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSync()
            ACTION_STOP -> stopSync()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startSync() {
        android.util.Log.i(TAG, "startSync() called, isRunning=$isRunning")
        if (isRunning) {
            android.util.Log.i(TAG, "startSync() - already running")
            return
        }
        isRunning = true
        android.util.Log.i(TAG, "startSync() - starting background sync")

        // Получаем WakeLock чтобы телефон не засыпал во время синхронизации
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "PhotoSync::SyncWakeLock"
        ).apply {
            acquire(30 * 60 * 1000L) // Максимум 30 минут
        }

        // Запускаем foreground service
        startForeground(NOTIFICATION_ID, createNotification("Подготовка...", 0, 0))

        // Запускаем синхронизацию
        syncJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                performSync()
            } catch (e: CancellationException) {
                // Отмена — нормально
            } catch (e: Exception) {
                showCompletionNotification("Ошибка: ${e.message}")
            } finally {
                stopSync()
            }
        }
    }

    private suspend fun performSync() {
        android.util.Log.i(TAG, "performSync() started")
        val app = application as PhotoSyncApplication
        val prefs = app.prefs
        val database = app.database

        if (!prefs.isConfigured()) {
            android.util.Log.w(TAG, "performSync() - server not configured")
            showCompletionNotification("Сервер не настроен")
            return
        }
        android.util.Log.i(TAG, "performSync() - server configured: ${prefs.getBaseUrl()}")

        val syncManager = SyncManager(
            context = applicationContext,
            activity = null,  // Null для фонового режима
            contentResolver = contentResolver,
            prefs = prefs,
            database = database
        )

        // ВАЖНО: Загружаем сохранённый фильтр из настроек
        val savedMediaType = com.photosync.app.model.SyncFilter.MediaType.entries.getOrElse(prefs.filterMediaType) {
            com.photosync.app.model.SyncFilter.MediaType.ALL
        }
        val savedDateRange = com.photosync.app.model.SyncFilter.DateRange.entries.getOrElse(prefs.filterDateRange) {
            com.photosync.app.model.SyncFilter.DateRange.ALL
        }
        val filter = com.photosync.app.model.SyncFilter(savedMediaType, savedDateRange)
        syncManager.setFilter(filter)
        android.util.Log.i(TAG, "performSync() - filter: mediaType=${savedMediaType}, dateRange=${savedDateRange}")

        var lastProgress = 0
        var totalFiles = 0

        syncManager.setProgressCallback { current, total, fileName, uploadedBytes, totalBytes ->
            lastProgress = current
            totalFiles = total
            val uploadedMB = uploadedBytes / (1024 * 1024)
            val totalMB = totalBytes / (1024 * 1024)
            updateNotification("$fileName ($uploadedMB/$totalMB МБ)", current, total)
        }

        syncManager.setLogCallback { message ->
            // Отправляем лог в UI если приложение открыто
            app.emitBackgroundLog(message)
        }

        android.util.Log.i(TAG, "performSync() - calling syncManager.sync()")
        val result = syncManager.sync()
        android.util.Log.i(TAG, "performSync() - sync completed: uploaded=${result.uploaded}, failed=${result.failed}")

        val message = when {
            result.uploaded > 0 -> "Загружено ${result.uploaded} файлов"
            result.failed > 0 -> "Ошибки: ${result.failed}"
            else -> "Новых файлов нет"
        }
        showCompletionNotification(message)
    }

    private fun stopSync() {
        syncJob?.cancel()
        syncJob = null

        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null

        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Синхронизация PhotoSync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Уведомления о синхронизации фото"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String, current: Int, total: Int): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, SyncService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PhotoSync")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stopPendingIntent)

        if (total > 0) {
            builder.setProgress(total, current, false)
            val percent = if (total > 0) (current * 100 / total) else 0
            builder.setSubText("$percent%")
        } else {
            builder.setProgress(0, 0, true)
        }

        return builder.build()
    }

    private fun updateNotification(text: String, current: Int, total: Int) {
        val notification = createNotification(text, current, total)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun showCompletionNotification(message: String) {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PhotoSync")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID + 1, notification)
    }

    override fun onDestroy() {
        stopSync()
        super.onDestroy()
    }
}
