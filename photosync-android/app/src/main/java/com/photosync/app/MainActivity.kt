package com.photosync.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.photosync.app.api.ApiClient
import com.photosync.app.databinding.ActivityMainBinding
import com.photosync.app.model.SyncFilter
import com.photosync.app.sync.DeleteRequestHandler
import com.photosync.app.sync.SyncManager
import com.photosync.app.sync.SyncWorker
import com.photosync.app.sync.WifiMonitorService
import com.photosync.app.util.SecurePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class MainActivity : AppCompatActivity(), DeleteRequestHandler {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SecurePrefs
    private lateinit var syncManager: SyncManager

    private val logEntries = mutableListOf<String>()
    private val maxLogEntries = 100

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private var deleteResultContinuation: Continuation<Boolean>? = null
    private var syncJob: Job? = null
    private var isSyncing = false
    private var backgroundLogJob: Job? = null

    private val permissionLauncher: ActivityResultLauncher<Array<String>> =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val allGranted = permissions.values.all { it }
            if (allGranted) {
                log("Разрешения получены")
                onPermissionsGranted()
            } else {
                log("Разрешения отклонены")
                Toast.makeText(this, getString(R.string.permissions_required), Toast.LENGTH_LONG).show()
            }
        }

    private val settingsLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            checkConnectionAndUpdateUI()
        }

    private val deleteLauncher: ActivityResultLauncher<IntentSenderRequest> =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            deleteResultContinuation?.resume(result.resultCode == Activity.RESULT_OK)
            deleteResultContinuation = null
        }

    // Лаунчер для выбора нескольких фото/видео через системную галерею
    private val pickMediaLauncher: ActivityResultLauncher<PickVisualMediaRequest> =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) { uris ->
            if (uris.isNotEmpty()) {
                log("Выбрано файлов: ${uris.size}")
                syncSelectedFiles(uris)
            } else {
                log("Выбор отменён")
            }
        }

    // Список выбранных URI для синхронизации
    private var selectedUris: List<Uri> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val app = application as PhotoSyncApplication
        prefs = app.prefs
        syncManager = SyncManager(this, contentResolver, prefs, app.database)

        setupUI()
        setupSyncManager()
        checkPermissions()
    }

    private fun setupUI() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_settings -> {
                    openSettings()
                    true
                }
                else -> false
            }
        }

        binding.syncButton.setOnClickListener {
            startSync()
        }

        binding.pauseButton.setOnClickListener {
            togglePause()
        }

        binding.cancelButton.setOnClickListener {
            cancelSync()
        }

        binding.deleteButton.setOnClickListener {
            deleteSyncedFiles()
        }

        binding.autoSyncButton.setOnClickListener {
            toggleAutoSync()
        }

        // Долгое нажатие - принудительный запуск фоновой синхронизации
        binding.autoSyncButton.setOnLongClickListener {
            if (prefs.isConfigured()) {
                log("Принудительный запуск фоновой синхронизации...")
                Toast.makeText(this, "Запуск фоновой синхронизации", Toast.LENGTH_SHORT).show()
                com.photosync.app.sync.SyncService.start(this)
            } else {
                Toast.makeText(this, "Сначала настройте сервер", Toast.LENGTH_SHORT).show()
            }
            true
        }

        setupFilterChips()
        updateAutoSyncButtonState()
        updateFileCounts(0, 0)
        log("PhotoSync запущен")
    }

    private fun setupFilterChips() {
        // Тип медиа
        binding.chipAll.setOnClickListener { applyFilter(mediaType = SyncFilter.MediaType.ALL) }
        binding.chipPhotos.setOnClickListener { applyFilter(mediaType = SyncFilter.MediaType.PHOTOS) }
        binding.chipVideos.setOnClickListener { applyFilter(mediaType = SyncFilter.MediaType.VIDEOS) }

        // Диапазон дат
        binding.chipToday.setOnClickListener { applyFilter(dateRange = SyncFilter.DateRange.TODAY) }
        binding.chipWeek.setOnClickListener { applyFilter(dateRange = SyncFilter.DateRange.WEEK) }
        binding.chipMonth.setOnClickListener { applyFilter(dateRange = SyncFilter.DateRange.MONTH) }

        // Кнопка выбора файлов
        binding.chipSelect.setOnClickListener { openMediaPicker() }

        // Загружаем сохранённый фильтр
        loadSavedFilter()
    }

    private fun loadSavedFilter() {
        val savedMediaType = SyncFilter.MediaType.entries.getOrElse(prefs.filterMediaType) { SyncFilter.MediaType.ALL }
        val savedDateRange = SyncFilter.DateRange.entries.getOrElse(prefs.filterDateRange) { SyncFilter.DateRange.ALL }
        val savedFilter = SyncFilter(savedMediaType, savedDateRange)
        syncManager.setFilter(savedFilter)
        updateFilterChipsState(savedFilter)
    }

    private fun applyFilter(
        mediaType: SyncFilter.MediaType? = null,
        dateRange: SyncFilter.DateRange? = null
    ) {
        val currentFilter = syncManager.getFilter()

        val newMediaType = mediaType ?: currentFilter.mediaType
        val newDateRange = dateRange ?: currentFilter.dateRange

        // Если кликнули на уже активный фильтр даты — сбрасываем на ALL
        val finalDateRange = if (dateRange != null && dateRange == currentFilter.dateRange) {
            SyncFilter.DateRange.ALL
        } else {
            newDateRange
        }

        // Если кликнули на уже активный фильтр типа — сбрасываем на ALL
        val finalMediaType = if (mediaType != null && mediaType == currentFilter.mediaType && mediaType != SyncFilter.MediaType.ALL) {
            SyncFilter.MediaType.ALL
        } else {
            newMediaType
        }

        val newFilter = SyncFilter(finalMediaType, finalDateRange)
        syncManager.setFilter(newFilter)

        // Сохраняем фильтр в настройки
        prefs.filterMediaType = finalMediaType.ordinal
        prefs.filterDateRange = finalDateRange.ordinal

        // Обновляем визуальное состояние чипов
        updateFilterChipsState(newFilter)

        // Пересчитываем файлы
        refreshFileCounts()
    }

    private fun updateFilterChipsState(filter: SyncFilter) {
        binding.chipAll.isChecked = filter.mediaType == SyncFilter.MediaType.ALL
        binding.chipPhotos.isChecked = filter.mediaType == SyncFilter.MediaType.PHOTOS
        binding.chipVideos.isChecked = filter.mediaType == SyncFilter.MediaType.VIDEOS

        binding.chipToday.isChecked = filter.dateRange == SyncFilter.DateRange.TODAY
        binding.chipWeek.isChecked = filter.dateRange == SyncFilter.DateRange.WEEK
        binding.chipMonth.isChecked = filter.dateRange == SyncFilter.DateRange.MONTH
    }

    private fun refreshFileCounts() {
        lifecycleScope.launch {
            val quickCount = syncManager.quickCount()
            binding.filesToSyncText.text = "Файлов на устройстве: $quickCount"

            if (prefs.isConfigured()) {
                val (toSync, deletable) = syncManager.countFilesToSync()
                updateFileCounts(toSync, deletable)
            }
        }
    }

    private fun setupSyncManager() {
        syncManager.setLogCallback { message ->
            runOnUiThread {
                log(message)
            }
        }

        syncManager.setProgressCallback { current, total, fileName, uploadedBytes, totalBytes ->
            runOnUiThread {
                updateProgress(current, total, fileName, uploadedBytes, totalBytes)
            }
        }
    }

    private fun checkPermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        val notGranted = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (notGranted.isNotEmpty()) {
            log("Запрос разрешений...")
            permissionLauncher.launch(notGranted.toTypedArray())
        } else {
            onPermissionsGranted()
        }
    }

    private fun onPermissionsGranted() {
        // Запрашиваем разрешение на уведомления для Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
        }

        if (!prefs.isConfigured()) {
            showConfigureServerDialog()
        } else {
            checkConnectionAndUpdateUI()
            // Запускаем автосинхронизацию если включена
            startAutoSyncServicesIfEnabled()
        }
    }

    private fun startAutoSyncServicesIfEnabled() {
        if (prefs.autoSyncEnabled && prefs.isConfigured()) {
            WifiMonitorService.start(this)
            SyncWorker.schedulePeriodicSync(this)
            log("Автосинхронизация активирована")
        }
    }

    private fun showConfigureServerDialog() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.configure_server_title))
            .setMessage(getString(R.string.configure_server_message))
            .setPositiveButton(getString(R.string.btn_open_settings)) { _, _ ->
                openSettings()
            }
            .setCancelable(false)
            .show()
    }

    private fun openSettings() {
        val intent = Intent(this, SettingsActivity::class.java)
        settingsLauncher.launch(intent)
    }

    private fun checkConnectionAndUpdateUI() {
        // Показать адрес сервера
        if (prefs.isConfigured()) {
            binding.serverInfoText.text = prefs.serverHost
            binding.serverInfoText.visibility = View.VISIBLE
        } else {
            binding.serverInfoText.visibility = View.GONE
        }

        lifecycleScope.launch {
            log("Проверка подключения...")
            val connected = checkConnection()
            updateConnectionStatus(connected)

            if (connected) {
                // Загружаем статистику сервера
                loadServerStats()

                // Сначала быстрый подсчёт
                val quickCount = syncManager.quickCount()
                binding.filesToSyncText.text = "Файлов на устройстве: $quickCount"

                log("Подсчёт файлов для синхронизации...")
                val (toSync, deletable) = syncManager.countFilesToSync()
                updateFileCounts(toSync, deletable)
            } else {
                binding.serverStatsCard.visibility = View.GONE
            }
        }
    }

    private fun loadServerStats() {
        lifecycleScope.launch {
            try {
                val stats = withContext(Dispatchers.IO) {
                    val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)
                    api.stats()
                }

                if (stats.isSuccessful && stats.body() != null) {
                    val s = stats.body()!!
                    binding.serverStatsCard.visibility = View.VISIBLE
                    binding.serverFilesCount.text = formatNumber(s.total_files)
                    binding.serverSizeText.text = formatSize(s.total_size_mb)
                    binding.serverPhotosCount.text = formatNumber(s.photo_count)
                    binding.serverVideosCount.text = formatNumber(s.video_count)
                }
            } catch (e: Exception) {
                // Не показываем карточку статистики при ошибке
                binding.serverStatsCard.visibility = View.GONE
            }
        }
    }

    private fun formatNumber(n: Int): String {
        return when {
            n >= 1000 -> String.format("%,d", n)
            else -> n.toString()
        }
    }

    private fun formatSize(mb: Long): String {
        return when {
            mb >= 1024 -> String.format("%.1f ГБ", mb / 1024.0)
            else -> "$mb МБ"
        }
    }

    private suspend fun checkConnection(): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!prefs.isConfigured()) return@withContext false

            val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)
            val healthResponse = api.health()

            if (!healthResponse.isSuccessful) return@withContext false

            val authResponse = api.verifyAuth()
            return@withContext authResponse.isSuccessful && authResponse.body()?.valid == true
        } catch (e: Exception) {
            return@withContext false
        }
    }

    private fun updateConnectionStatus(connected: Boolean) {
        if (connected) {
            binding.statusIndicator.setBackgroundResource(R.drawable.ic_status_connected)
            binding.statusText.text = getString(R.string.status_connected)
            binding.syncButton.isEnabled = true
            log("Подключено к серверу")
        } else {
            binding.statusIndicator.setBackgroundResource(R.drawable.ic_status_disconnected)
            binding.statusText.text = getString(R.string.status_disconnected)
            binding.syncButton.isEnabled = false
            log("Нет подключения")
        }
    }

    private fun updateFileCounts(toSync: Int, synced: Int) {
        binding.filesToSyncText.text = getString(R.string.files_to_sync, toSync)
        // synced - количество синхронизированных файлов которые можно удалить
        binding.filesDeletableText.text = getString(R.string.files_deletable, synced)
    }

    private fun startSync() {
        if (!prefs.isConfigured()) {
            showConfigureServerDialog()
            return
        }

        isSyncing = true
        binding.syncButton.text = "Синхронизация..."
        binding.syncButton.isEnabled = false
        binding.deleteButton.visibility = View.GONE
        binding.pauseButton.visibility = View.VISIBLE
        binding.cancelButton.visibility = View.VISIBLE
        binding.progressSection.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.progressText.text = "Подготовка..."
        binding.currentFileText.text = ""
        binding.progressPercent.text = ""
        binding.progressSizeText.text = ""

        syncJob = lifecycleScope.launch {
            try {
                val result = syncManager.sync()

                hideProgress()
                binding.deleteButton.visibility = View.VISIBLE

                val message = "Загружено: ${result.uploaded}, ошибок: ${result.failed}"
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()

                // Обновить счётчики
                val (toSync, deletable) = syncManager.countFilesToSync()
                updateFileCounts(toSync, deletable)

            } catch (e: kotlinx.coroutines.CancellationException) {
                // Отмена — это не ошибка, просто скрываем прогресс
                hideProgress()
                binding.deleteButton.visibility = View.VISIBLE
            } catch (e: Exception) {
                hideProgress()
                binding.deleteButton.visibility = View.VISIBLE
                log("Ошибка: ${e.message}")
                Toast.makeText(this@MainActivity, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun togglePause() {
        if (syncManager.isPaused()) {
            syncManager.resume()
            binding.pauseButton.text = "Пауза"
        } else {
            syncManager.pause()
            binding.pauseButton.text = "Продолжить"
        }
    }

    private fun cancelSync() {
        syncManager.cancel()
        syncJob?.cancel()
        hideProgress()
        log("Синхронизация отменена")
    }

    private fun hideProgress() {
        isSyncing = false
        binding.syncButton.text = getString(R.string.btn_sync)
        binding.syncButton.isEnabled = true
        binding.pauseButton.visibility = View.GONE
        binding.cancelButton.visibility = View.GONE
        binding.progressSection.visibility = View.GONE
        binding.pauseButton.text = "Пауза"
    }

    private fun updateProgress(current: Int, total: Int, fileName: String, uploadedBytes: Long, totalBytes: Long) {
        binding.progressBar.isIndeterminate = false
        binding.progressBar.max = total
        binding.progressBar.progress = current

        val percent = if (total > 0) (current * 100 / total) else 0
        binding.progressPercent.text = "$percent%"
        binding.progressText.text = "Загрузка $current из $total"
        binding.currentFileText.text = fileName

        // Отображение размера
        val uploadedMB = uploadedBytes / (1024.0 * 1024.0)
        val totalMB = totalBytes / (1024.0 * 1024.0)
        binding.progressSizeText.text = "Загружено: %.1f МБ из %.1f МБ".format(uploadedMB, totalMB)
    }

    private fun log(message: String) {
        val timestamp = timeFormat.format(Date())
        val entry = "$timestamp — $message"

        logEntries.add(entry)
        if (logEntries.size > maxLogEntries) {
            logEntries.removeAt(0)
        }

        binding.logText.text = logEntries.joinToString("\n")

        binding.logScrollView.post {
            binding.logScrollView.fullScroll(View.FOCUS_DOWN)
        }
    }

    override suspend fun launchDeleteRequest(intentSender: IntentSender): Boolean {
        return suspendCoroutine { continuation ->
            deleteResultContinuation = continuation
            val request = IntentSenderRequest.Builder(intentSender).build()
            deleteLauncher.launch(request)
        }
    }

    private fun openMediaPicker() {
        if (!prefs.isConfigured()) {
            showConfigureServerDialog()
            return
        }

        // Определяем тип медиа для выбора на основе текущего фильтра
        val mediaType = when (syncManager.getFilter().mediaType) {
            SyncFilter.MediaType.PHOTOS -> ActivityResultContracts.PickVisualMedia.ImageOnly
            SyncFilter.MediaType.VIDEOS -> ActivityResultContracts.PickVisualMedia.VideoOnly
            else -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
        }

        log("Открытие галереи...")
        pickMediaLauncher.launch(PickVisualMediaRequest(mediaType))
    }

    private fun syncSelectedFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return

        selectedUris = uris
        isSyncing = true
        binding.syncButton.text = "Синхронизация..."
        binding.syncButton.isEnabled = false
        binding.deleteButton.visibility = View.GONE
        binding.pauseButton.visibility = View.VISIBLE
        binding.cancelButton.visibility = View.VISIBLE
        binding.progressSection.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.progressText.text = "Подготовка выбранных файлов..."
        binding.currentFileText.text = ""
        binding.progressPercent.text = ""
        binding.progressSizeText.text = ""

        syncJob = lifecycleScope.launch {
            try {
                val result = syncManager.syncSelectedUris(uris)

                hideProgress()
                binding.deleteButton.visibility = View.VISIBLE

                val message = "Загружено: ${result.uploaded}, ошибок: ${result.failed}"
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()

                // Обновить счётчики
                val (toSync, deletable) = syncManager.countFilesToSync()
                updateFileCounts(toSync, deletable)

            } catch (e: kotlinx.coroutines.CancellationException) {
                hideProgress()
                binding.deleteButton.visibility = View.VISIBLE
            } catch (e: Exception) {
                hideProgress()
                binding.deleteButton.visibility = View.VISIBLE
                log("Ошибка: ${e.message}")
                Toast.makeText(this@MainActivity, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun deleteSyncedFiles() {
        if (!prefs.isConfigured()) {
            showConfigureServerDialog()
            return
        }

        binding.deleteButton.isEnabled = false
        binding.deleteButton.text = "Подсчёт..."

        lifecycleScope.launch {
            try {
                // Подсчитываем синхронизированные файлы напрямую
                val syncedCount = syncManager.countSyncedFiles()

                binding.deleteButton.isEnabled = true
                binding.deleteButton.text = "Удалить"

                if (syncedCount == 0) {
                    Toast.makeText(this@MainActivity, "Нет синхронизированных файлов для удаления", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                // Подтверждение удаления
                withContext(Dispatchers.Main) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Удаление файлов")
                        .setMessage("Удалить $syncedCount синхронизированных файлов с устройства?\n\nЭти файлы уже сохранены на сервере.")
                        .setPositiveButton("Удалить") { _, _ ->
                            performDelete()
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                }
            } catch (e: Exception) {
                binding.deleteButton.isEnabled = true
                binding.deleteButton.text = "Удалить"
                log("Ошибка подсчёта: ${e.message}")
            }
        }
    }

    private fun performDelete() {
        binding.deleteButton.isEnabled = false
        binding.deleteButton.text = "Удаление..."

        lifecycleScope.launch {
            try {
                log("Удаление синхронизированных файлов...")
                val deletedCount = syncManager.deleteSyncedFiles(this@MainActivity)

                binding.deleteButton.isEnabled = true
                binding.deleteButton.text = "Удалить"

                if (deletedCount > 0) {
                    Toast.makeText(this@MainActivity, "Удалено: $deletedCount файлов", Toast.LENGTH_LONG).show()
                    log("Удалено файлов: $deletedCount")
                } else {
                    Toast.makeText(this@MainActivity, "Файлы не удалены", Toast.LENGTH_SHORT).show()
                }

                // Обновить счётчики
                val (toSync, deletable) = syncManager.countFilesToSync()
                updateFileCounts(toSync, deletable)

            } catch (e: Exception) {
                binding.deleteButton.isEnabled = true
                binding.deleteButton.text = "Удалить"
                log("Ошибка удаления: ${e.message}")
                Toast.makeText(this@MainActivity, "Ошибка: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun toggleAutoSync() {
        if (!prefs.isConfigured()) {
            showConfigureServerDialog()
            return
        }

        val newState = !prefs.autoSyncEnabled
        prefs.autoSyncEnabled = newState

        if (newState) {
            // Включаем автосинхронизацию
            WifiMonitorService.start(this)
            SyncWorker.schedulePeriodicSync(this)
            log("Автосинхронизация включена")
            Toast.makeText(this, "Автосинхронизация включена", Toast.LENGTH_SHORT).show()
        } else {
            // Выключаем автосинхронизацию
            WifiMonitorService.stop(this)
            SyncWorker.cancelPeriodicSync(this)
            log("Автосинхронизация выключена")
            Toast.makeText(this, "Автосинхронизация выключена", Toast.LENGTH_SHORT).show()
        }

        updateAutoSyncButtonState()
    }

    private fun updateAutoSyncButtonState() {
        val isEnabled = prefs.autoSyncEnabled
        val isServiceRunning = WifiMonitorService.isRunning()

        if (isEnabled) {
            binding.autoSyncButton.text = "Авто: вкл"
            binding.autoSyncButton.setIconResource(android.R.drawable.ic_media_pause)
        } else {
            binding.autoSyncButton.text = "Авто"
            binding.autoSyncButton.setIconResource(android.R.drawable.ic_popup_sync)
        }
    }

    override fun onResume() {
        super.onResume()
        if (prefs.isConfigured() && !isSyncing) {
            checkConnectionAndUpdateUI()
        }
        updateAutoSyncButtonState()

        // Подписываемся на логи от фоновой синхронизации
        startBackgroundLogCollection()
    }

    override fun onPause() {
        super.onPause()
        // Отписываемся от логов когда activity уходит в фон
        backgroundLogJob?.cancel()
        backgroundLogJob = null
    }

    private fun startBackgroundLogCollection() {
        backgroundLogJob?.cancel()
        backgroundLogJob = lifecycleScope.launch {
            val app = application as PhotoSyncApplication
            app.backgroundLogs.collect { message ->
                log("[фон] $message")
            }
        }
    }
}
