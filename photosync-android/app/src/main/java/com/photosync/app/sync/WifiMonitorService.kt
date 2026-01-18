package com.photosync.app.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import android.util.Log
import com.photosync.app.MainActivity
import com.photosync.app.PhotoSyncApplication
import com.photosync.app.R

/**
 * Foreground Service для мониторинга Wi-Fi подключений.
 * Работает постоянно когда включена автосинхронизация.
 * Использует минимум ресурсов - только следит за сетью.
 */
class WifiMonitorService : Service() {

    companion object {
        private const val TAG = "WifiMonitorService"
        const val CHANNEL_ID = "photosync_monitor_channel"
        const val NOTIFICATION_ID = 1002
        const val ACTION_START = "com.photosync.START_MONITOR"
        const val ACTION_STOP = "com.photosync.STOP_MONITOR"

        private var isRunning = false

        fun isRunning(): Boolean = isRunning

        fun start(context: Context) {
            Log.i(TAG, "start() called")
            val app = context.applicationContext as? PhotoSyncApplication ?: run {
                Log.e(TAG, "start() - app is null!")
                return
            }
            val prefs = app.prefs

            // Запускаем только если автосинхронизация включена
            if (!prefs.autoSyncEnabled || !prefs.isConfigured()) {
                Log.i(TAG, "start() - auto-sync disabled or not configured, stopping")
                stop(context)
                return
            }

            if (isRunning) {
                Log.i(TAG, "start() - already running, skipping")
                return
            }

            Log.i(TAG, "start() - starting WifiMonitorService...")
            val intent = Intent(context, WifiMonitorService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                Log.i(TAG, "start() - service started successfully")
            } catch (e: Exception) {
                Log.e(TAG, "start() - FAILED to start service: ${e.message}", e)
            }
        }

        fun stop(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, WifiMonitorService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun restartIfNeeded(context: Context) {
            val app = context.applicationContext as? PhotoSyncApplication ?: return
            val prefs = app.prefs

            if (prefs.autoSyncEnabled && prefs.isConfigured()) {
                start(context)
            } else {
                stop(context)
            }
        }
    }

    private lateinit var notificationManager: NotificationManager
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Для мониторинга зарядки
    private var chargingReceiver: BroadcastReceiver? = null

    // Handler для периодической проверки
    private var periodicCheckHandler: android.os.Handler? = null
    private var periodicCheckRunnable: Runnable? = null
    private val PERIODIC_CHECK_INTERVAL = 5 * 60 * 1000L // 5 минут

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startMonitoring()
            ACTION_STOP -> stopMonitoring()
        }
        return START_STICKY // Перезапускать сервис если система его убьёт
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startMonitoring() {
        Log.i(TAG, "startMonitoring() called, isRunning=$isRunning")
        if (isRunning) {
            Log.i(TAG, "startMonitoring() - already running, skipping")
            return
        }
        isRunning = true
        Log.i(TAG, "Starting Wi-Fi monitoring service")

        // Запускаем foreground service с низким приоритетом уведомления
        startForeground(NOTIFICATION_ID, createNotification("Мониторинг Wi-Fi"))

        // Регистрируем NetworkCallback для отслеживания Wi-Fi
        registerNetworkCallback()

        // Регистрируем receiver для отслеживания зарядки
        registerChargingReceiver()

        // Запускаем периодическую проверку (на случай если NetworkCallback не сработает)
        startPeriodicCheck()

        // Проверяем текущее состояние сразу
        checkAndSync()
    }

    private fun startPeriodicCheck() {
        periodicCheckHandler = android.os.Handler(android.os.Looper.getMainLooper())
        periodicCheckRunnable = object : Runnable {
            override fun run() {
                Log.i(TAG, "Periodic check triggered")
                checkAndSync()
                periodicCheckHandler?.postDelayed(this, PERIODIC_CHECK_INTERVAL)
            }
        }
        periodicCheckHandler?.postDelayed(periodicCheckRunnable!!, PERIODIC_CHECK_INTERVAL)
        Log.i(TAG, "Periodic check started (every ${PERIODIC_CHECK_INTERVAL / 60000} minutes)")
    }

    private fun stopPeriodicCheck() {
        periodicCheckRunnable?.let { periodicCheckHandler?.removeCallbacks(it) }
        periodicCheckHandler = null
        periodicCheckRunnable = null
    }

    private fun stopMonitoring() {
        stopPeriodicCheck()
        unregisterNetworkCallback()
        unregisterChargingReceiver()

        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun registerNetworkCallback() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, ">>> NetworkCallback: onAvailable - Wi-Fi connected!")
                // Wi-Fi подключился - ждём немного чтобы SSID стал доступен
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    checkAndSync()
                }, 2000) // 2 секунды задержки
            }

            override fun onLost(network: Network) {
                Log.i(TAG, ">>> NetworkCallback: onLost - Wi-Fi disconnected")
                // Wi-Fi отключился - ничего не делаем
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                Log.i(TAG, ">>> NetworkCallback: onCapabilitiesChanged")
                // Сеть изменилась - проверяем заново
                checkAndSync()
            }
        }

        try {
            connectivityManager?.registerNetworkCallback(request, networkCallback!!)
            Log.i(TAG, "NetworkCallback registered successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register NetworkCallback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        networkCallback?.let {
            try {
                connectivityManager?.unregisterNetworkCallback(it)
            } catch (e: Exception) {
                // Игнорируем
            }
        }
        networkCallback = null
    }

    private fun registerChargingReceiver() {
        chargingReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_POWER_CONNECTED -> checkAndSync()
                }
            }
        }

        val filter = IntentFilter(Intent.ACTION_POWER_CONNECTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(chargingReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(chargingReceiver, filter)
        }
    }

    private fun unregisterChargingReceiver() {
        chargingReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                // Игнорируем
            }
        }
        chargingReceiver = null
    }

    private fun checkAndSync() {
        Log.i(TAG, "======= checkAndSync() called =======")
        val app = application as? PhotoSyncApplication ?: run {
            Log.e(TAG, "Application is null")
            return
        }
        val prefs = app.prefs

        Log.i(TAG, "autoSyncEnabled=${prefs.autoSyncEnabled}, isConfigured=${prefs.isConfigured()}")
        if (!prefs.autoSyncEnabled || !prefs.isConfigured()) {
            Log.d(TAG, "Auto-sync disabled or not configured - SKIP")
            updateNotification("Автосинхронизация выключена")
            return
        }

        // Проверяем что есть Wi-Fi соединение
        val wifiConnected = isWifiConnected()
        Log.i(TAG, "Wi-Fi connected: $wifiConnected")
        if (!wifiConnected) {
            Log.d(TAG, "Wi-Fi not connected - SKIP")
            updateNotification("Ожидание Wi-Fi...")
            return
        }

        // Проверяем SSID только если целевая сеть указана
        val targetSsid = prefs.homeWifiSsid
        Log.i(TAG, "Target SSID: '$targetSsid' (blank=${targetSsid.isBlank()})")

        if (targetSsid.isNotBlank()) {
            val ssidResult = getCurrentWifiSsidResult()
            Log.i(TAG, "SSID result: $ssidResult, Target SSID: '$targetSsid'")

            when (ssidResult) {
                is SsidResult.NoPermission -> {
                    Log.w(TAG, "No location permission - SKIP")
                    updateNotification("Нет разрешения на местоположение")
                    return
                }
                is SsidResult.UnknownSsid -> {
                    Log.w(TAG, "Unknown SSID (Location off or no background permission) - SKIP")
                    updateNotification("Включите геолокацию для определения Wi-Fi")
                    return
                }
                is SsidResult.Error -> {
                    Log.w(TAG, "Error getting SSID - SKIP")
                    updateNotification("Ошибка определения Wi-Fi сети")
                    return
                }
                is SsidResult.Success -> {
                    val currentSsid = ssidResult.ssid
                    if (currentSsid != targetSsid) {
                        Log.d(TAG, "Wi-Fi SSID mismatch - SKIP")
                        updateNotification("Ожидание сети: $targetSsid")
                        return
                    }
                    Log.i(TAG, "SSID match OK")
                }
            }
        } else {
            Log.i(TAG, "No target SSID set - syncing on any Wi-Fi")
            updateNotification("Мониторинг Wi-Fi")
        }

        // Проверяем зарядку если требуется
        val chargingRequired = prefs.syncOnlyWhenCharging
        val isCurrentlyCharging = isCharging()
        Log.i(TAG, "Charging required: $chargingRequired, Currently charging: $isCurrentlyCharging")

        if (chargingRequired && !isCurrentlyCharging) {
            Log.d(TAG, "Not charging - SKIP")
            updateNotification("Ожидание зарядки...")
            return
        }

        // Не запускаем если синхронизация уже идёт
        val syncRunning = SyncService.isRunning()
        Log.i(TAG, "SyncService already running: $syncRunning")
        if (syncRunning) {
            Log.d(TAG, "Sync already running - SKIP")
            updateNotification("Синхронизация...")
            return
        }

        // Запускаем синхронизацию
        Log.i(TAG, "==> ALL CONDITIONS MET! Starting SyncService...")
        updateNotification("Запуск синхронизации...")
        SyncService.start(this)
    }

    private fun updateNotification(status: String) {
        if (isRunning) {
            notificationManager.notify(NOTIFICATION_ID, createNotification(status))
        }
    }

    private fun isWifiConnected(): Boolean {
        val network = connectivityManager?.activeNetwork ?: return false
        val capabilities = connectivityManager?.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    // Результат получения SSID
    private sealed class SsidResult {
        data class Success(val ssid: String) : SsidResult()
        object NoPermission : SsidResult()
        object UnknownSsid : SsidResult()  // Location выключен или нет фонового разрешения
        object Error : SsidResult()
    }

    private fun getCurrentWifiSsidResult(): SsidResult {
        // Проверяем разрешение на локацию (требуется для SSID на Android 8.1+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val hasPermission = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!hasPermission) {
                Log.w(TAG, "Location permission not granted, cannot get SSID")
                return SsidResult.NoPermission
            }
        }

        return try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val wifiInfo = wifiManager.connectionInfo
            val ssid = wifiInfo?.ssid
            val cleanSsid = ssid?.removePrefix("\"")?.removeSuffix("\"")

            when {
                cleanSsid.isNullOrBlank() -> SsidResult.Error
                cleanSsid == "<unknown ssid>" -> SsidResult.UnknownSsid
                else -> SsidResult.Success(cleanSsid)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting SSID", e)
            SsidResult.Error
        }
    }

    private fun getCurrentWifiSsid(): String? {
        return when (val result = getCurrentWifiSsidResult()) {
            is SsidResult.Success -> result.ssid
            else -> null
        }
    }

    private fun isCharging(): Boolean {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return batteryManager.isCharging
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Мониторинг PhotoSync",
                NotificationManager.IMPORTANCE_MIN // Минимальный приоритет - не беспокоит
            ).apply {
                description = "Отслеживание Wi-Fi для автосинхронизации"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, WifiMonitorService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PhotoSync")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Выкл", stopPendingIntent)
            .build()
    }

    override fun onDestroy() {
        stopMonitoring()
        super.onDestroy()
    }
}
