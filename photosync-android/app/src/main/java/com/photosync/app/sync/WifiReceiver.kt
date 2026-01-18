package com.photosync.app.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import com.photosync.app.PhotoSyncApplication

class WifiReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "WifiReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "Received broadcast: ${intent.action}")

        if (!isWifiConnected(context)) {
            Log.d(TAG, "Wi-Fi not connected")
            return
        }

        val app = context.applicationContext as? PhotoSyncApplication ?: return
        val prefs = app.prefs

        // Проверяем, включена ли автосинхронизация
        if (!prefs.autoSyncEnabled) {
            Log.d(TAG, "Auto-sync disabled")
            return
        }

        // Проверяем, настроен ли сервер
        if (!prefs.isConfigured()) {
            Log.d(TAG, "Server not configured")
            return
        }

        // Проверяем, это домашняя сеть
        val currentSsid = getCurrentWifiSsid(context)
        val homeSsid = prefs.homeWifiSsid

        Log.d(TAG, "Current SSID: $currentSsid, Home SSID: $homeSsid")

        if (homeSsid.isNotBlank() && currentSsid != homeSsid) {
            Log.d(TAG, "Not home network, skipping")
            return
        }

        // Проверяем зарядку, если включена опция
        if (prefs.syncOnlyWhenCharging && !isCharging(context)) {
            Log.d(TAG, "Not charging, skipping")
            return
        }

        // Проверяем, не запущен ли уже сервис
        if (SyncService.isRunning()) {
            Log.d(TAG, "Sync already running")
            return
        }

        // Запускаем синхронизацию
        Log.d(TAG, "Starting auto-sync")
        SyncService.start(context)
    }

    private fun isWifiConnected(context: Context): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } else {
            @Suppress("DEPRECATION")
            val networkInfo = connectivityManager.activeNetworkInfo
            networkInfo?.type == ConnectivityManager.TYPE_WIFI && networkInfo.isConnected
        }
    }

    private fun isCharging(context: Context): Boolean {
        val batteryStatus = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
               status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun getCurrentWifiSsid(context: Context): String {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

        return try {
            @Suppress("DEPRECATION")
            val info = wifiManager.connectionInfo
            val ssid = info.ssid?.replace("\"", "") ?: ""
            // Проверяем на unknown ssid
            if (ssid == "<unknown ssid>") "" else ssid
        } catch (e: Exception) {
            Log.e(TAG, "Error getting SSID", e)
            ""
        }
    }
}
