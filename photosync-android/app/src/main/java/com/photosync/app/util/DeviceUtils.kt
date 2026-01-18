package com.photosync.app.util

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.util.UUID

object DeviceUtils {

    private const val PREF_NAME = "device_prefs"
    private const val KEY_DEVICE_ID = "device_id"

    /**
     * Получает уникальный идентификатор устройства.
     * Генерируется один раз при первом запуске и сохраняется.
     */
    fun getDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        var deviceId = prefs.getString(KEY_DEVICE_ID, null)

        if (deviceId == null) {
            // Генерируем новый ID на основе Android ID и случайного UUID
            val androidId = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ANDROID_ID
            ) ?: ""

            deviceId = if (androidId.isNotBlank()) {
                // Используем Android ID как основу
                UUID.nameUUIDFromBytes(androidId.toByteArray()).toString()
            } else {
                // Генерируем случайный UUID
                UUID.randomUUID().toString()
            }

            prefs.edit().putString(KEY_DEVICE_ID, deviceId).apply()
        }

        return deviceId
    }

    /**
     * Получает имя устройства для отображения
     */
    fun getDeviceName(): String {
        val manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val model = Build.MODEL

        return if (model.startsWith(manufacturer, ignoreCase = true)) {
            model
        } else {
            "$manufacturer $model"
        }
    }

    /**
     * Получает модель устройства
     */
    fun getModel(): String = Build.MODEL

    /**
     * Получает производителя устройства
     */
    fun getManufacturer(): String = Build.MANUFACTURER

    /**
     * Получает версию Android
     */
    fun getAndroidVersion(): String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    /**
     * Получает версию приложения
     */
    fun getAppVersion(context: Context): String {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            packageInfo.versionName ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }
    }
}
