package com.photosync.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.photosync.app.api.ApiClient
import com.photosync.app.databinding.ActivitySettingsBinding
import com.photosync.app.sync.SyncWorker
import com.photosync.app.sync.WifiMonitorService
import com.photosync.app.util.SecurePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: SecurePrefs

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            updateCurrentWifiDisplay()
            // После получения ACCESS_FINE_LOCATION запрашиваем фоновый доступ
            requestBackgroundLocationIfNeeded()
        }
    }

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Toast.makeText(this, "Фоновый доступ к местоположению получен", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Без фонового доступа автосинхронизация может работать нестабильно", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = (application as PhotoSyncApplication).prefs

        setupToolbar()
        loadSettings()
        setupListeners()
        updateAutoSyncSectionsVisibility()
        updateAutoDeleteSectionsVisibility()
        updateCurrentWifiDisplay()
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            finish()
        }
    }

    private var selectedWifiSsid: String = ""

    private fun loadSettings() {
        binding.serverAddressInput.setText(prefs.serverHost)
        binding.serverPortInput.setText(prefs.serverPort.toString())
        binding.apiKeyInput.setText(prefs.apiKey)

        binding.sourceCameraCheckbox.isChecked = prefs.sourceCamera
        binding.sourceScreenshotsCheckbox.isChecked = prefs.sourceScreenshots
        binding.sourceDownloadsCheckbox.isChecked = prefs.sourceDownloads

        binding.allowDeleteSwitch.isChecked = prefs.allowDelete

        // Auto-sync settings
        binding.autoSyncSwitch.isChecked = prefs.autoSyncEnabled
        selectedWifiSsid = prefs.homeWifiSsid
        updateSelectedWifiDisplay()
        binding.syncOnlyChargingSwitch.isChecked = prefs.syncOnlyWhenCharging

        // Auto-delete settings
        binding.autoDeleteSwitch.isChecked = prefs.autoDeleteEnabled
        binding.deleteAfterDaysSlider.value = prefs.deleteAfterDays.toFloat()
        binding.deleteAfterDaysValue.text = prefs.deleteAfterDays.toString()

        // Compression settings
        binding.compressImagesSwitch.isChecked = prefs.compressImages
        binding.compressionQualitySlider.value = prefs.compressionQuality.toFloat()
        binding.compressionQualityValue.text = "${prefs.compressionQuality}%"
        updateCompressionSectionVisibility()
    }

    private fun setupListeners() {
        binding.testConnectionButton.setOnClickListener {
            testConnection()
        }

        binding.saveButton.setOnClickListener {
            saveSettings()
        }

        // Auto-sync toggle
        binding.autoSyncSwitch.setOnCheckedChangeListener { _, _ ->
            updateAutoSyncSectionsVisibility()
        }

        // Use current Wi-Fi button
        binding.useCurrentWifiButton.setOnClickListener {
            useCurrentWifi()
        }

        // Clear Wi-Fi selection
        binding.clearWifiButton.setOnClickListener {
            selectedWifiSsid = ""
            updateSelectedWifiDisplay()
        }

        // Click on selected Wi-Fi card to show options
        binding.selectedWifiCard.setOnClickListener {
            showWifiSelectionDialog()
        }

        // Allow delete toggle affects auto-delete visibility
        binding.allowDeleteSwitch.setOnCheckedChangeListener { _, _ ->
            updateAutoDeleteSectionsVisibility()
        }

        // Auto-delete toggle
        binding.autoDeleteSwitch.setOnCheckedChangeListener { _, _ ->
            updateAutoDeleteSectionsVisibility()
        }

        // Delete after days slider
        binding.deleteAfterDaysSlider.addOnChangeListener { _, value, _ ->
            binding.deleteAfterDaysValue.text = value.toInt().toString()
        }

        // Compression toggle
        binding.compressImagesSwitch.setOnCheckedChangeListener { _, _ ->
            updateCompressionSectionVisibility()
        }

        // Compression quality slider
        binding.compressionQualitySlider.addOnChangeListener { _, value, _ ->
            binding.compressionQualityValue.text = "${value.toInt()}%"
        }
    }

    private fun updateAutoSyncSectionsVisibility() {
        val enabled = binding.autoSyncSwitch.isChecked
        binding.wifiSsidSection.visibility = if (enabled) View.VISIBLE else View.GONE
        binding.chargingSection.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun updateAutoDeleteSectionsVisibility() {
        val allowDelete = binding.allowDeleteSwitch.isChecked
        binding.autoDeleteSection.visibility = if (allowDelete) View.VISIBLE else View.GONE

        val autoDeleteEnabled = binding.autoDeleteSwitch.isChecked && allowDelete
        binding.deleteAfterDaysSection.visibility = if (autoDeleteEnabled) View.VISIBLE else View.GONE
    }

    private fun updateCompressionSectionVisibility() {
        val enabled = binding.compressImagesSwitch.isChecked
        binding.compressionQualitySection.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun updateSelectedWifiDisplay() {
        if (selectedWifiSsid.isNotBlank()) {
            binding.selectedWifiName.text = selectedWifiSsid
            binding.selectedWifiHint.text = "Нажмите чтобы изменить"
            binding.clearWifiButton.visibility = View.VISIBLE
        } else {
            binding.selectedWifiName.text = "Не выбрана"
            binding.selectedWifiHint.text = "Нажмите чтобы выбрать сеть"
            binding.clearWifiButton.visibility = View.GONE
        }
    }

    private fun updateCurrentWifiDisplay() {
        val ssid = getCurrentWifiSsid()
        if (ssid != null && ssid != selectedWifiSsid) {
            binding.currentWifiCard.visibility = View.VISIBLE
            binding.currentWifiName.text = ssid
        } else {
            binding.currentWifiCard.visibility = View.GONE
        }
    }

    private fun getCurrentWifiSsid(): String? {
        // Check location permission (required for getting SSID on Android 8.1+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val hasPermission = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!hasPermission) {
                return null
            }
        }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiInfo = wifiManager.connectionInfo
        val ssid = wifiInfo?.ssid

        // SSID is quoted on some devices
        return ssid?.removePrefix("\"")?.removeSuffix("\"")?.takeIf {
            it.isNotBlank() && it != "<unknown ssid>"
        }
    }

    private fun useCurrentWifi() {
        // Check and request location permission if needed
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val hasPermission = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!hasPermission) {
                locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                return
            }
        }

        val ssid = getCurrentWifiSsid()
        if (ssid != null) {
            selectedWifiSsid = ssid
            updateSelectedWifiDisplay()
            updateCurrentWifiDisplay()
            Toast.makeText(this, "Выбрана сеть: $ssid", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Wi-Fi не подключён", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showWifiSelectionDialog() {
        val currentSsid = getCurrentWifiSsid()

        val options = mutableListOf<String>()
        if (currentSsid != null) {
            options.add("Текущая сеть: $currentSsid")
        }
        options.add("Ввести вручную...")
        if (selectedWifiSsid.isNotBlank()) {
            options.add("Очистить выбор")
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Выберите Wi-Fi сеть")
            .setItems(options.toTypedArray()) { _, which ->
                when {
                    currentSsid != null && which == 0 -> {
                        selectedWifiSsid = currentSsid
                        updateSelectedWifiDisplay()
                        updateCurrentWifiDisplay()
                    }
                    (currentSsid != null && which == 1) || (currentSsid == null && which == 0) -> {
                        showManualSsidInput()
                    }
                    else -> {
                        selectedWifiSsid = ""
                        updateSelectedWifiDisplay()
                        updateCurrentWifiDisplay()
                    }
                }
            }
            .show()
    }

    private fun showManualSsidInput() {
        val input = android.widget.EditText(this)
        input.setText(selectedWifiSsid)
        input.hint = "Название сети (SSID)"

        val padding = (16 * resources.displayMetrics.density).toInt()
        input.setPadding(padding, padding, padding, padding)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Введите название сети")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val ssid = input.text.toString().trim()
                if (ssid.isNotBlank()) {
                    selectedWifiSsid = ssid
                    updateSelectedWifiDisplay()
                    updateCurrentWifiDisplay()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun testConnection() {
        val host = binding.serverAddressInput.text.toString().trim()
        val portStr = binding.serverPortInput.text.toString().trim()
        val apiKey = binding.apiKeyInput.text.toString().trim()

        if (host.isBlank()) {
            Toast.makeText(this, "Введите адрес сервера", Toast.LENGTH_SHORT).show()
            return
        }

        if (apiKey.isBlank()) {
            Toast.makeText(this, "Введите API ключ", Toast.LENGTH_SHORT).show()
            return
        }

        val port = portStr.toIntOrNull() ?: 8743

        binding.testConnectionButton.isEnabled = false
        binding.testConnectionButton.text = "Проверка..."

        lifecycleScope.launch {
            try {
                // Всегда используем HTTPS
                val actualPort = if (port == 8743) 8744 else port
                val baseUrl = "https://$host:$actualPort"
                val success = withContext(Dispatchers.IO) {
                    checkConnection(baseUrl, apiKey)
                }

                if (success) {
                    // Автосохранение при успешном подключении
                    prefs.serverHost = host
                    prefs.serverPort = actualPort
                    prefs.apiKey = apiKey
                    prefs.useHttps = true  // Всегда HTTPS

                    Toast.makeText(
                        this@SettingsActivity,
                        "Подключено и сохранено!",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        this@SettingsActivity,
                        getString(R.string.connection_failed, "Неверный API ключ"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.connection_failed, e.message),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.testConnectionButton.isEnabled = true
                binding.testConnectionButton.text = getString(R.string.btn_test_connection)
            }
        }
    }

    private suspend fun checkConnection(baseUrl: String, apiKey: String): Boolean {
        ApiClient.reset()
        val api = ApiClient.getService(baseUrl, apiKey)

        val healthResponse = api.health()
        if (!healthResponse.isSuccessful) {
            throw Exception("Сервер недоступен: ${healthResponse.code()}")
        }

        val authResponse = api.verifyAuth()
        return authResponse.isSuccessful && authResponse.body()?.valid == true
    }

    // Флаг для отслеживания показа диалогов
    private var pendingDialogsCount = 0
    private var settingsSaved = false

    private fun saveSettings() {
        val host = binding.serverAddressInput.text.toString().trim()
        val portStr = binding.serverPortInput.text.toString().trim()
        val apiKey = binding.apiKeyInput.text.toString().trim()

        if (host.isBlank()) {
            Toast.makeText(this, "Введите адрес сервера", Toast.LENGTH_SHORT).show()
            return
        }

        if (apiKey.isBlank()) {
            Toast.makeText(this, "Введите API ключ", Toast.LENGTH_SHORT).show()
            return
        }

        val port = portStr.toIntOrNull() ?: 8743

        prefs.serverHost = host
        prefs.serverPort = port
        prefs.apiKey = apiKey

        prefs.sourceCamera = binding.sourceCameraCheckbox.isChecked
        prefs.sourceScreenshots = binding.sourceScreenshotsCheckbox.isChecked
        prefs.sourceDownloads = binding.sourceDownloadsCheckbox.isChecked

        prefs.allowDelete = binding.allowDeleteSwitch.isChecked

        // Auto-sync settings
        prefs.autoSyncEnabled = binding.autoSyncSwitch.isChecked
        prefs.homeWifiSsid = selectedWifiSsid
        prefs.syncOnlyWhenCharging = binding.syncOnlyChargingSwitch.isChecked

        // Auto-delete settings
        prefs.autoDeleteEnabled = binding.autoDeleteSwitch.isChecked
        prefs.deleteAfterDays = binding.deleteAfterDaysSlider.value.toInt()

        // Compression settings
        prefs.compressImages = binding.compressImagesSwitch.isChecked
        prefs.compressionQuality = binding.compressionQualitySlider.value.toInt()

        // Всегда HTTPS
        prefs.useHttps = true

        ApiClient.reset()

        Toast.makeText(this, getString(R.string.settings_saved), Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        settingsSaved = true

        // Настройка автосинхронизации
        if (prefs.autoSyncEnabled && prefs.isConfigured()) {
            // Запускаем WorkManager как резервный механизм
            SyncWorker.schedulePeriodicSync(this)
            // Запускаем постоянный сервис мониторинга Wi-Fi
            WifiMonitorService.start(this)

            // Показываем диалоги последовательно, finish() вызовется после закрытия всех
            pendingDialogsCount = 0
            showPermissionDialogsSequentially()
        } else {
            SyncWorker.cancelPeriodicSync(this)
            WifiMonitorService.stop(this)
            finish()
        }
    }

    private fun showPermissionDialogsSequentially() {
        // Сначала проверяем нужно ли разрешение на местоположение
        if (needsLocationPermission()) {
            showLocationPermissionDialog {
                // После диалога местоположения проверяем батарею
                checkBatteryOptimizationDialog {
                    finishIfReady()
                }
            }
        } else {
            // Местоположение не нужно или уже есть, проверяем батарею
            checkBatteryOptimizationDialog {
                finishIfReady()
            }
        }
    }

    private fun needsLocationPermission(): Boolean {
        if (selectedWifiSsid.isBlank()) return false

        return ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) != PackageManager.PERMISSION_GRANTED
    }

    private fun showLocationPermissionDialog(onComplete: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Разрешение на местоположение")
            .setMessage(
                "Для определения текущей Wi-Fi сети необходимо разрешение на доступ к местоположению.\n\n" +
                "Это требование Android для получения названия сети (SSID)."
            )
            .setPositiveButton("Разрешить") { _, _ ->
                locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                onComplete()
            }
            .setNegativeButton("Позже") { _, _ ->
                onComplete()
            }
            .setCancelable(false)
            .show()
    }

    private fun checkBatteryOptimizationDialog(onComplete: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                AlertDialog.Builder(this)
                    .setTitle("Оптимизация батареи")
                    .setMessage(
                        "Для надёжной работы автосинхронизации рекомендуется отключить оптимизацию батареи для PhotoSync.\n\n" +
                        "Это позволит приложению работать в фоне и отслеживать подключение к Wi-Fi."
                    )
                    .setPositiveButton("Настроить") { _, _ ->
                        requestBatteryOptimizationExemption()
                        onComplete()
                    }
                    .setNegativeButton("Позже") { _, _ ->
                        onComplete()
                    }
                    .setCancelable(false)
                    .show()
                return
            }
        }
        onComplete()
    }

    private fun finishIfReady() {
        if (settingsSaved) {
            finish()
        }
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (e: Exception) {
                // Если прямой запрос не работает, открываем общие настройки батареи
                try {
                    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    startActivity(intent)
                    Toast.makeText(this, "Найдите PhotoSync в списке и отключите оптимизацию", Toast.LENGTH_LONG).show()
                } catch (e2: Exception) {
                    Toast.makeText(this, "Откройте настройки батареи вручную", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun requestBackgroundLocationIfNeeded() {
        // На Android 10+ нужен ACCESS_BACKGROUND_LOCATION для работы в фоне
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasBackgroundLocation = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!hasBackgroundLocation && selectedWifiSsid.isNotBlank()) {
                AlertDialog.Builder(this)
                    .setTitle("Фоновый доступ к местоположению")
                    .setMessage(
                        "Для определения Wi-Fi сети в фоновом режиме выберите \"Разрешить в любом режиме\" в настройках разрешений.\n\n" +
                        "Без этого автосинхронизация по конкретной сети работать не будет."
                    )
                    .setPositiveButton("Настроить") { _, _ ->
                        backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    }
                    .setNegativeButton("Позже", null)
                    .show()
            }
        }
    }
}
