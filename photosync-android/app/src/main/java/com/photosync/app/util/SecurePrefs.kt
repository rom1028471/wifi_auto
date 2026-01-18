package com.photosync.app.util

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class SecurePrefs(context: Context) {

    companion object {
        private const val ENCRYPTED_PREFS_NAME = "photosync_secure_prefs"
        private const val REGULAR_PREFS_NAME = "photosync_prefs"

        private const val KEY_SERVER_HOST = "server_host"
        private const val KEY_SERVER_PORT = "server_port"
        private const val KEY_API_KEY = "api_key"

        private const val KEY_SOURCE_CAMERA = "source_camera"
        private const val KEY_SOURCE_SCREENSHOTS = "source_screenshots"
        private const val KEY_SOURCE_DOWNLOADS = "source_downloads"
        private const val KEY_ALLOW_DELETE = "allow_delete"

        // Автосинхронизация
        private const val KEY_AUTO_SYNC_ENABLED = "auto_sync_enabled"
        private const val KEY_HOME_WIFI_SSID = "home_wifi_ssid"
        private const val KEY_SYNC_ONLY_CHARGING = "sync_only_charging"
        private const val KEY_DELETE_AFTER_DAYS = "delete_after_days"
        private const val KEY_AUTO_DELETE_ENABLED = "auto_delete_enabled"

        // Сжатие
        private const val KEY_COMPRESS_IMAGES = "compress_images"
        private const val KEY_COMPRESSION_QUALITY = "compression_quality"

        // HTTPS
        private const val KEY_USE_HTTPS = "use_https"

        // Фильтры
        private const val KEY_FILTER_MEDIA_TYPE = "filter_media_type"
        private const val KEY_FILTER_DATE_RANGE = "filter_date_range"

        private const val DEFAULT_PORT = 8743
        private const val DEFAULT_PORT_HTTPS = 8744
        private const val DEFAULT_DELETE_DAYS = 14
        private const val DEFAULT_COMPRESSION_QUALITY = 85
    }

    private val encryptedPrefs: SharedPreferences
    private val regularPrefs: SharedPreferences

    init {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        encryptedPrefs = EncryptedSharedPreferences.create(
            context,
            ENCRYPTED_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )

        regularPrefs = context.getSharedPreferences(REGULAR_PREFS_NAME, Context.MODE_PRIVATE)
    }

    // === Настройки сервера ===

    var serverHost: String
        get() = encryptedPrefs.getString(KEY_SERVER_HOST, "") ?: ""
        set(value) = encryptedPrefs.edit().putString(KEY_SERVER_HOST, value).apply()

    var serverPort: Int
        get() = encryptedPrefs.getInt(KEY_SERVER_PORT, DEFAULT_PORT)
        set(value) = encryptedPrefs.edit().putInt(KEY_SERVER_PORT, value).apply()

    var apiKey: String
        get() = encryptedPrefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = encryptedPrefs.edit().putString(KEY_API_KEY, value).apply()

    // === Источники медиа ===

    var sourceCamera: Boolean
        get() = regularPrefs.getBoolean(KEY_SOURCE_CAMERA, true)
        set(value) = regularPrefs.edit().putBoolean(KEY_SOURCE_CAMERA, value).apply()

    var sourceScreenshots: Boolean
        get() = regularPrefs.getBoolean(KEY_SOURCE_SCREENSHOTS, false)
        set(value) = regularPrefs.edit().putBoolean(KEY_SOURCE_SCREENSHOTS, value).apply()

    var sourceDownloads: Boolean
        get() = regularPrefs.getBoolean(KEY_SOURCE_DOWNLOADS, false)
        set(value) = regularPrefs.edit().putBoolean(KEY_SOURCE_DOWNLOADS, value).apply()

    // === Автосинхронизация ===

    var autoSyncEnabled: Boolean
        get() = regularPrefs.getBoolean(KEY_AUTO_SYNC_ENABLED, false)
        set(value) = regularPrefs.edit().putBoolean(KEY_AUTO_SYNC_ENABLED, value).apply()

    var homeWifiSsid: String
        get() = regularPrefs.getString(KEY_HOME_WIFI_SSID, "") ?: ""
        set(value) = regularPrefs.edit().putString(KEY_HOME_WIFI_SSID, value).apply()

    var syncOnlyWhenCharging: Boolean
        get() = regularPrefs.getBoolean(KEY_SYNC_ONLY_CHARGING, false)
        set(value) = regularPrefs.edit().putBoolean(KEY_SYNC_ONLY_CHARGING, value).apply()

    // === Удаление файлов ===

    var allowDelete: Boolean
        get() = regularPrefs.getBoolean(KEY_ALLOW_DELETE, false)
        set(value) = regularPrefs.edit().putBoolean(KEY_ALLOW_DELETE, value).apply()

    var autoDeleteEnabled: Boolean
        get() = regularPrefs.getBoolean(KEY_AUTO_DELETE_ENABLED, false)
        set(value) = regularPrefs.edit().putBoolean(KEY_AUTO_DELETE_ENABLED, value).apply()

    var deleteAfterDays: Int
        get() = regularPrefs.getInt(KEY_DELETE_AFTER_DAYS, DEFAULT_DELETE_DAYS)
        set(value) = regularPrefs.edit().putInt(KEY_DELETE_AFTER_DAYS, value).apply()

    // === Сжатие изображений ===

    var compressImages: Boolean
        get() = regularPrefs.getBoolean(KEY_COMPRESS_IMAGES, true)
        set(value) = regularPrefs.edit().putBoolean(KEY_COMPRESS_IMAGES, value).apply()

    var compressionQuality: Int
        get() = regularPrefs.getInt(KEY_COMPRESSION_QUALITY, DEFAULT_COMPRESSION_QUALITY)
        set(value) = regularPrefs.edit().putInt(KEY_COMPRESSION_QUALITY, value).apply()

    // === HTTPS ===

    var useHttps: Boolean
        get() = regularPrefs.getBoolean(KEY_USE_HTTPS, false)
        set(value) = regularPrefs.edit().putBoolean(KEY_USE_HTTPS, value).apply()

    // === Фильтры ===

    var filterMediaType: Int
        get() = regularPrefs.getInt(KEY_FILTER_MEDIA_TYPE, 0) // 0 = ALL
        set(value) = regularPrefs.edit().putInt(KEY_FILTER_MEDIA_TYPE, value).apply()

    var filterDateRange: Int
        get() = regularPrefs.getInt(KEY_FILTER_DATE_RANGE, 0) // 0 = ALL
        set(value) = regularPrefs.edit().putInt(KEY_FILTER_DATE_RANGE, value).apply()

    // === Утилиты ===

    fun isConfigured(): Boolean {
        return serverHost.isNotBlank() && apiKey.isNotBlank()
    }

    fun getBaseUrl(): String {
        val protocol = if (useHttps) "https" else "http"
        val port = if (useHttps && serverPort == DEFAULT_PORT) DEFAULT_PORT_HTTPS else serverPort
        return "$protocol://$serverHost:$port"
    }
}
