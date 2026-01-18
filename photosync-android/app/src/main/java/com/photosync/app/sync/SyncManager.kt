package com.photosync.app.sync

import android.app.Activity
import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.content.Context
import com.photosync.app.api.ApiClient
import com.photosync.app.api.DeviceRegisterRequest
import com.photosync.app.api.SyncCheckRequest
import com.photosync.app.data.AppDatabase
import com.photosync.app.data.SyncedFile
import com.photosync.app.model.MediaFile
import com.photosync.app.model.SyncFilter
import com.photosync.app.util.DeviceUtils
import com.photosync.app.util.ImageCompressor
import com.photosync.app.util.SecurePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean

data class SyncResult(
    val uploaded: Int,
    val deleted: Int,
    val failed: Int,
    val skipped: Int = 0
)

class SyncManager(
    private val context: Context,
    private val activity: Activity?,  // Nullable для фонового режима
    private val contentResolver: ContentResolver,
    private val prefs: SecurePrefs,
    private val database: AppDatabase
) {

    // Альтернативный конструктор для обратной совместимости
    constructor(
        activity: Activity?,
        contentResolver: ContentResolver,
        prefs: SecurePrefs,
        database: AppDatabase
    ) : this(
        context = activity?.applicationContext ?: throw IllegalArgumentException("Activity required"),
        activity = activity,
        contentResolver = contentResolver,
        prefs = prefs,
        database = database
    )

    companion object {
        private const val MAX_RETRIES = 3
        private val RETRY_DELAYS = listOf(1000L, 3000L, 5000L)
    }

    private val mediaScanner = MediaScanner(contentResolver, prefs)
    private val hashCalculator = HashCalculator(contentResolver)
    private val imageCompressor = ImageCompressor(contentResolver)
    private val deviceId: String by lazy { DeviceUtils.getDeviceId(context) }

    private var logCallback: ((String) -> Unit)? = null
    private var progressCallback: ((Int, Int, String, Long, Long) -> Unit)? = null  // current, total, fileName, uploadedBytes, totalBytes

    // Управление паузой
    private val isPaused = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)

    private val rfc3339Format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun setLogCallback(callback: (String) -> Unit) {
        logCallback = callback
    }

    fun setProgressCallback(callback: (Int, Int, String, Long, Long) -> Unit) {
        progressCallback = callback
    }

    fun setFilter(filter: SyncFilter) {
        mediaScanner.filter = filter
    }

    fun getFilter(): SyncFilter = mediaScanner.filter

    fun pause() {
        isPaused.set(true)
        log("Синхронизация приостановлена")
    }

    fun resume() {
        isPaused.set(false)
        log("Синхронизация возобновлена")
    }

    fun cancel() {
        isCancelled.set(true)
        isPaused.set(false)
        log("Синхронизация отменена")
    }

    fun isPaused(): Boolean = isPaused.get()

    private fun log(message: String) {
        logCallback?.invoke(message)
    }

    private fun updateProgress(current: Int, total: Int, fileName: String, uploadedBytes: Long, totalBytes: Long) {
        progressCallback?.invoke(current, total, fileName, uploadedBytes, totalBytes)
    }

    private suspend fun waitIfPaused() {
        while (isPaused.get() && !isCancelled.get()) {
            delay(200)
        }
    }

    /**
     * Регистрирует устройство на сервере
     */
    suspend fun registerDevice(): Boolean = withContext(Dispatchers.IO) {
        try {
            val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)
            val request = DeviceRegisterRequest(
                id = deviceId,
                name = DeviceUtils.getDeviceName(),
                model = DeviceUtils.getModel(),
                manufacturer = DeviceUtils.getManufacturer(),
                android_version = DeviceUtils.getAndroidVersion(),
                app_version = DeviceUtils.getAppVersion(context)
            )
            val response = api.registerDevice(request)
            response.isSuccessful && response.body()?.success == true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun sync(): SyncResult = withContext(Dispatchers.IO) {
        isPaused.set(false)
        isCancelled.set(false)

        val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)

        // Регистрируем устройство при каждой синхронизации
        registerDevice()

        log("Сканирование файлов...")
        val allMediaFiles = mediaScanner.scan()
        log("Найдено в MediaStore: ${allMediaFiles.size}")

        if (allMediaFiles.isEmpty()) {
            log("Нет файлов для синхронизации")
            return@withContext SyncResult(0, 0, 0, 0)
        }

        // Вычисление хешей с пропуском недоступных файлов
        log("Вычисление хешей...")
        var hashCount = 0
        var skippedCount = 0
        val mediaFiles = mutableListOf<MediaFile>()

        for (file in allMediaFiles) {
            if (isCancelled.get()) {
                log("Отменено пользователем")
                return@withContext SyncResult(0, 0, 0, skippedCount)
            }
            waitIfPaused()

            val hash = hashCalculator.calculate(file.uri, file.size)
            if (hash != null) {
                file.hash = hash
                mediaFiles.add(file)
            } else {
                skippedCount++
            }

            hashCount++
            if (hashCount % 20 == 0) {
                log("Хеши: $hashCount/${allMediaFiles.size} (пропущено: $skippedCount)")
            }
        }

        log("Доступно файлов: ${mediaFiles.size}, недоступно: $skippedCount")

        if (mediaFiles.isEmpty()) {
            log("Нет доступных файлов")
            return@withContext SyncResult(0, 0, 0, skippedCount)
        }

        log("Проверка с сервером...")
        val hashes = mediaFiles.mapNotNull { it.hash }

        // Передаём настройку количества дней для автоудаления
        val deleteAfterDays = if (prefs.autoDeleteEnabled) prefs.deleteAfterDays else 0
        val checkResponse = api.syncCheck(SyncCheckRequest(deviceId, hashes, deleteAfterDays))

        if (!checkResponse.isSuccessful) {
            throw Exception("Ошибка сервера: ${checkResponse.code()}")
        }

        val syncCheckResult = checkResponse.body()!!
        val missing = syncCheckResult.missing.toSet()
        val deletable = syncCheckResult.deletable.toSet()

        val toUpload = mediaFiles.filter { it.hash in missing }
        val totalBytes = toUpload.sumOf { it.size }
        val totalMB = totalBytes / (1024.0 * 1024.0)
        log("К загрузке: ${toUpload.size} (%.1f МБ), можно удалить: ${deletable.size}".format(totalMB))

        var uploaded = 0
        var failed = 0
        var uploadedBytes = 0L

        toUpload.forEachIndexed { index, file ->
            if (isCancelled.get()) {
                log("Отменено пользователем")
                return@withContext SyncResult(uploaded, 0, failed, skippedCount)
            }
            waitIfPaused()

            updateProgress(index + 1, toUpload.size, file.name, uploadedBytes, totalBytes)

            try {
                val success = uploadFileWithRetry(file)
                if (success) {
                    database.syncedFileDao().insert(
                        SyncedFile(
                            mediaStoreId = file.id,
                            fileHash = file.hash!!,
                            syncedAt = System.currentTimeMillis()
                        )
                    )
                    uploaded++
                    uploadedBytes += file.size
                    log("OK: ${file.name}")
                } else {
                    failed++
                    log("FAIL: ${file.name}")
                }
            } catch (e: Exception) {
                failed++
                log("ERR ${file.name}: ${e.message?.take(50)}")
            }
        }

        var deleted = 0
        // Удаляем файлы только если включено удаление И автоудаление
        val shouldDelete = prefs.allowDelete && prefs.autoDeleteEnabled && deletable.isNotEmpty()
        if (shouldDelete) {
            val toDelete = mediaFiles.filter { it.hash in deletable }
            if (toDelete.isNotEmpty()) {
                log("Удаление ${toDelete.size} файлов (старше ${prefs.deleteAfterDays} дней на сервере)...")
                deleted = deleteFiles(toDelete)
                if (deleted > 0) {
                    log("Удалено: $deleted")
                }
            }
        }

        log("Готово! Загружено: $uploaded, ошибок: $failed")
        SyncResult(uploaded, deleted, failed, skippedCount)
    }

    private suspend fun uploadFileWithRetry(file: MediaFile): Boolean {
        var lastException: Exception? = null

        for (attempt in 0 until MAX_RETRIES) {
            if (isCancelled.get()) return false

            try {
                val success = uploadFile(file)
                if (success) return true
            } catch (e: Exception) {
                lastException = e
                if (attempt < MAX_RETRIES - 1) {
                    val delayMs = RETRY_DELAYS[attempt]
                    delay(delayMs)
                }
            }
        }
        return false
    }

    private suspend fun uploadFile(file: MediaFile): Boolean = withContext(Dispatchers.IO) {
        val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)

        // original_hash — хеш оригинального файла, используется для дедупликации
        val originalHash = file.hash!!

        // Пробуем сжать изображение если включено
        var bytes: ByteArray
        var actualMimeType = file.mimeType.ifBlank { "application/octet-stream" }
        var actualFilename = file.name

        if (prefs.compressImages && file.mimeType.startsWith("image/")) {
            val compressed = imageCompressor.compressIfNeeded(
                file.uri,
                file.mimeType,
                file.size,
                quality = prefs.compressionQuality
            )

            if (compressed != null) {
                bytes = compressed.bytes
                actualMimeType = "image/jpeg"
                // Меняем расширение на .jpg если было сжато
                actualFilename = file.name.substringBeforeLast('.') + ".jpg"
                val savedKB = compressed.savedBytes / 1024
                log("  Сжато: ${file.name} (−${savedKB} КБ)")
            } else {
                // Сжатие не нужно или не удалось — загружаем оригинал
                val inputStream = contentResolver.openInputStream(file.uri)
                    ?: throw Exception("Файл недоступен")
                bytes = inputStream.use { it.readBytes() }
            }
        } else {
            // Сжатие отключено или не изображение
            val inputStream = contentResolver.openInputStream(file.uri)
                ?: throw Exception("Файл недоступен")
            bytes = inputStream.use { it.readBytes() }
        }

        val mediaType = actualMimeType.toMediaType()
        val requestFile = bytes.toRequestBody(mediaType)
        val filePart = MultipartBody.Part.createFormData("file", actualFilename, requestFile)

        // Отправляем original_hash — хеш оригинала для дедупликации
        val originalHashBody = originalHash.toRequestBody("text/plain".toMediaType())
        val filenameBody = actualFilename.toRequestBody("text/plain".toMediaType())

        val createdAtDate = Date(file.dateCreated * 1000)
        val createdAtStr = rfc3339Format.format(createdAtDate)
        val createdAtBody = createdAtStr.toRequestBody("text/plain".toMediaType())

        val deviceIdBody = deviceId.toRequestBody("text/plain".toMediaType())
        val response = api.upload(filePart, originalHashBody, filenameBody, createdAtBody, deviceIdBody)

        if (response.isSuccessful) {
            return@withContext response.body()?.success == true
        } else {
            throw Exception("HTTP ${response.code()}")
        }
    }

    private suspend fun deleteFiles(files: List<MediaFile>): Int = withContext(Dispatchers.Main) {
        if (files.isEmpty()) return@withContext 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val uris = files.map { it.uri }
                val deleteRequest = MediaStore.createDeleteRequest(contentResolver, uris)

                val resultLauncher = (activity as? DeleteRequestHandler)
                if (resultLauncher != null) {
                    val result = resultLauncher.launchDeleteRequest(deleteRequest.intentSender)
                    if (result) {
                        withContext(Dispatchers.IO) {
                            database.syncedFileDao().deleteByHashes(files.mapNotNull { it.hash })
                        }
                        return@withContext files.size
                    }
                }
            } catch (e: Exception) {
                log("Ошибка удаления: ${e.message}")
            }
        } else {
            var deletedCount = 0
            for (file in files) {
                try {
                    val deleted = contentResolver.delete(file.uri, null, null) > 0
                    if (deleted) {
                        deletedCount++
                        withContext(Dispatchers.IO) {
                            database.syncedFileDao().deleteByHashes(listOf(file.hash!!))
                        }
                    }
                } catch (e: Exception) {
                    // ignore
                }
            }
            return@withContext deletedCount
        }
        return@withContext 0
    }

    /**
     * Подсчёт файлов: (toSync, synced)
     * toSync - файлы которые нужно синхронизировать
     * synced - файлы которые уже синхронизированы (можно удалить)
     */
    suspend fun countFilesToSync(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        try {
            val allFiles = mediaScanner.scan()
            if (allFiles.isEmpty()) return@withContext Pair(0, 0)

            // Быстрый подсчёт — хешируем только доступные файлы
            val mediaFiles = mutableListOf<MediaFile>()
            for (file in allFiles) {
                val hash = hashCalculator.calculate(file.uri, file.size)
                if (hash != null) {
                    file.hash = hash
                    mediaFiles.add(file)
                }
            }

            if (mediaFiles.isEmpty()) return@withContext Pair(0, 0)

            val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)
            val hashes = mediaFiles.mapNotNull { it.hash }
            val response = api.syncCheck(SyncCheckRequest(deviceId, hashes, 0))

            if (response.isSuccessful) {
                val body = response.body()!!
                val toSync = body.missing.size
                // synced = всего файлов - нужно синхронизировать
                val synced = mediaFiles.size - toSync
                return@withContext Pair(toSync, synced)
            }
        } catch (e: Exception) {
            // Ошибка подсчёта — вернём 0
        }
        return@withContext Pair(0, 0)
    }

    /**
     * Быстрый подсчёт файлов без хеширования (только сканирование)
     */
    suspend fun quickCount(): Int = withContext(Dispatchers.IO) {
        try {
            mediaScanner.scan().size
        } catch (e: Exception) {
            0
        }
    }

    /**
     * Подсчёт файлов которые уже синхронизированы (есть на сервере)
     */
    suspend fun countSyncedFiles(): Int = withContext(Dispatchers.IO) {
        try {
            val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)

            val allFiles = mediaScanner.scan()
            if (allFiles.isEmpty()) return@withContext 0

            val mediaFiles = mutableListOf<MediaFile>()
            for (file in allFiles) {
                val hash = hashCalculator.calculate(file.uri, file.size)
                if (hash != null) {
                    file.hash = hash
                    mediaFiles.add(file)
                }
            }

            if (mediaFiles.isEmpty()) return@withContext 0

            val hashes = mediaFiles.mapNotNull { it.hash }
            val response = api.syncCheck(SyncCheckRequest(deviceId, hashes, 0))

            if (response.isSuccessful) {
                val body = response.body()!!
                // Синхронизированные = все - missing
                return@withContext mediaFiles.size - body.missing.size
            }
        } catch (e: Exception) {
            log("Ошибка подсчёта: ${e.message}")
        }
        return@withContext 0
    }

    /**
     * Синхронизация выбранных файлов по URI (из системного picker)
     */
    suspend fun syncSelectedUris(uris: List<Uri>): SyncResult = withContext(Dispatchers.IO) {
        isPaused.set(false)
        isCancelled.set(false)

        val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)

        log("Подготовка ${uris.size} выбранных файлов...")

        // Конвертируем URI в MediaFile
        val mediaFiles = mutableListOf<MediaFile>()
        var skippedCount = 0

        for ((index, uri) in uris.withIndex()) {
            if (isCancelled.get()) {
                return@withContext SyncResult(0, 0, 0, skippedCount)
            }
            waitIfPaused()

            try {
                val fileInfo = getFileInfoFromUri(uri)
                if (fileInfo != null) {
                    val hash = hashCalculator.calculate(uri, fileInfo.size)
                    if (hash != null) {
                        fileInfo.hash = hash
                        mediaFiles.add(fileInfo)
                    } else {
                        skippedCount++
                    }
                } else {
                    skippedCount++
                }
            } catch (e: Exception) {
                skippedCount++
            }

            if ((index + 1) % 10 == 0) {
                log("Обработано: ${index + 1}/${uris.size}")
            }
        }

        log("Готово к загрузке: ${mediaFiles.size}, пропущено: $skippedCount")

        if (mediaFiles.isEmpty()) {
            return@withContext SyncResult(0, 0, 0, skippedCount)
        }

        // Проверяем с сервером какие файлы уже есть
        val hashes = mediaFiles.mapNotNull { it.hash }
        val checkResponse = api.syncCheck(SyncCheckRequest(deviceId, hashes, 0))

        if (!checkResponse.isSuccessful) {
            throw Exception("Ошибка сервера: ${checkResponse.code()}")
        }

        val missing = checkResponse.body()!!.missing.toSet()
        val toUpload = mediaFiles.filter { it.hash in missing }
        val alreadySynced = mediaFiles.size - toUpload.size

        if (alreadySynced > 0) {
            log("Уже синхронизировано: $alreadySynced из ${mediaFiles.size} файлов")
        }

        if (toUpload.isEmpty()) {
            log("Все выбранные файлы уже есть на сервере")
            return@withContext SyncResult(0, 0, 0, skippedCount)
        }

        val totalBytes = toUpload.sumOf { it.size }
        val totalMB = totalBytes / (1024.0 * 1024.0)
        log("К загрузке: ${toUpload.size} (%.1f МБ)".format(totalMB))

        var uploaded = 0
        var failed = 0
        var uploadedBytes = 0L

        toUpload.forEachIndexed { index, file ->
            if (isCancelled.get()) {
                return@withContext SyncResult(uploaded, 0, failed, skippedCount)
            }
            waitIfPaused()

            updateProgress(index + 1, toUpload.size, file.name, uploadedBytes, totalBytes)

            try {
                val success = uploadFileWithRetry(file)
                if (success) {
                    database.syncedFileDao().insert(
                        SyncedFile(
                            mediaStoreId = file.id,
                            fileHash = file.hash!!,
                            syncedAt = System.currentTimeMillis()
                        )
                    )
                    uploaded++
                    uploadedBytes += file.size
                    log("OK: ${file.name}")
                } else {
                    failed++
                    log("FAIL: ${file.name}")
                }
            } catch (e: Exception) {
                failed++
                log("ERR ${file.name}: ${e.message?.take(50)}")
            }
        }

        log("Готово! Загружено: $uploaded, ошибок: $failed")
        SyncResult(uploaded, 0, failed, skippedCount)
    }

    /**
     * Удаляет все синхронизированные файлы с устройства
     */
    suspend fun deleteSyncedFiles(deleteHandler: DeleteRequestHandler): Int = withContext(Dispatchers.IO) {
        try {
            val api = ApiClient.getService(prefs.getBaseUrl(), prefs.apiKey)

            // Сканируем все файлы
            val allFiles = mediaScanner.scan()
            if (allFiles.isEmpty()) return@withContext 0

            // Хешируем файлы
            val mediaFiles = mutableListOf<MediaFile>()
            for (file in allFiles) {
                val hash = hashCalculator.calculate(file.uri, file.size)
                if (hash != null) {
                    file.hash = hash
                    mediaFiles.add(file)
                }
            }

            if (mediaFiles.isEmpty()) return@withContext 0

            // Проверяем какие уже синхронизированы
            val hashes = mediaFiles.mapNotNull { it.hash }
            val response = api.syncCheck(SyncCheckRequest(deviceId, hashes, 0))

            if (!response.isSuccessful) return@withContext 0

            val body = response.body()!!
            // Файлы которых нет в missing — уже на сервере
            val missingSet = body.missing.toSet()
            val synced = mediaFiles.filter { it.hash !in missingSet }

            if (synced.isEmpty()) return@withContext 0

            log("Найдено синхронизированных файлов: ${synced.size}")

            // Удаляем файлы
            return@withContext deleteSyncedFilesInternal(synced, deleteHandler)
        } catch (e: Exception) {
            log("Ошибка: ${e.message}")
            return@withContext 0
        }
    }

    private suspend fun deleteSyncedFilesInternal(files: List<MediaFile>, deleteHandler: DeleteRequestHandler): Int = withContext(Dispatchers.Main) {
        if (files.isEmpty()) {
            log("deleteSyncedFilesInternal: no files to delete")
            return@withContext 0
        }

        log("deleteSyncedFilesInternal: deleting ${files.size} files, Android ${Build.VERSION.SDK_INT}")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ - используем createDeleteRequest для массового удаления
            try {
                val uris = files.map { it.uri }
                log("Creating delete request for ${uris.size} URIs")
                val deleteRequest = MediaStore.createDeleteRequest(contentResolver, uris)

                log("Launching delete request...")
                val result = deleteHandler.launchDeleteRequest(deleteRequest.intentSender)
                log("Delete request result: $result")

                if (result) {
                    withContext(Dispatchers.IO) {
                        database.syncedFileDao().deleteByHashes(files.mapNotNull { it.hash })
                    }
                    log("Files deleted successfully: ${files.size}")
                    return@withContext files.size
                } else {
                    log("User cancelled or delete failed")
                    return@withContext 0
                }
            } catch (e: Exception) {
                log("Ошибка удаления: ${e.message}")
                e.printStackTrace()
                return@withContext 0
            }
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            // Android 10 - нужно обрабатывать каждый файл через RecoverableSecurityException
            var deletedCount = 0
            val pendingDeletes = mutableListOf<MediaFile>()

            for (file in files) {
                try {
                    contentResolver.delete(file.uri, null, null)
                    deletedCount++
                    withContext(Dispatchers.IO) {
                        database.syncedFileDao().deleteByHashes(listOf(file.hash!!))
                    }
                    log("Deleted: ${file.name}")
                } catch (securityException: SecurityException) {
                    // На Android 10 получаем RecoverableSecurityException
                    val recoverableException = securityException as? android.app.RecoverableSecurityException
                    if (recoverableException != null) {
                        pendingDeletes.add(file)
                    } else {
                        log("Error deleting ${file.name}: ${securityException.message}")
                    }
                } catch (e: Exception) {
                    log("Error deleting ${file.name}: ${e.message}")
                }
            }

            // Если есть файлы требующие подтверждения - удаляем по одному с запросом
            for (file in pendingDeletes) {
                try {
                    contentResolver.delete(file.uri, null, null)
                } catch (securityException: SecurityException) {
                    val recoverableException = securityException as? android.app.RecoverableSecurityException
                    if (recoverableException != null) {
                        val intentSender = recoverableException.userAction.actionIntent.intentSender
                        log("Requesting permission to delete: ${file.name}")
                        val result = deleteHandler.launchDeleteRequest(intentSender)
                        if (result) {
                            // Пробуем удалить ещё раз после подтверждения
                            try {
                                contentResolver.delete(file.uri, null, null)
                                deletedCount++
                                withContext(Dispatchers.IO) {
                                    database.syncedFileDao().deleteByHashes(listOf(file.hash!!))
                                }
                                log("Deleted after permission: ${file.name}")
                            } catch (e: Exception) {
                                log("Still can't delete ${file.name}: ${e.message}")
                            }
                        } else {
                            log("User denied delete permission for ${file.name}")
                        }
                    }
                }
            }

            return@withContext deletedCount
        } else {
            // Android 9 и ниже - прямое удаление
            var deletedCount = 0
            for (file in files) {
                try {
                    val deleted = contentResolver.delete(file.uri, null, null) > 0
                    if (deleted) {
                        deletedCount++
                        withContext(Dispatchers.IO) {
                            database.syncedFileDao().deleteByHashes(listOf(file.hash!!))
                        }
                    }
                } catch (e: Exception) {
                    log("Error deleting ${file.name}: ${e.message}")
                }
            }
            return@withContext deletedCount
        }
    }

    private fun getFileInfoFromUri(uri: Uri): MediaFile? {
        var name = "unknown"
        var size = 0L
        var mimeType = ""

        // Пробуем получить информацию через ContentResolver
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)

                if (nameIndex >= 0) {
                    name = cursor.getString(nameIndex) ?: "unknown"
                }
                if (sizeIndex >= 0) {
                    size = cursor.getLong(sizeIndex)
                }
            }
        }

        mimeType = contentResolver.getType(uri) ?: ""

        if (size == 0L) {
            // Пробуем получить размер через openInputStream
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    size = input.available().toLong()
                }
            } catch (e: Exception) {
                return null
            }
        }

        if (size == 0L) return null

        return MediaFile(
            id = uri.hashCode().toLong(),
            uri = uri,
            path = uri.toString(),
            name = name,
            size = size,
            mimeType = mimeType,
            dateCreated = System.currentTimeMillis() / 1000
        )
    }
}

interface DeleteRequestHandler {
    suspend fun launchDeleteRequest(intentSender: android.content.IntentSender): Boolean
}
