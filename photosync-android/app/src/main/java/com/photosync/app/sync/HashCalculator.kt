package com.photosync.app.sync

import android.content.ContentResolver
import android.net.Uri
import java.io.FileNotFoundException
import java.security.MessageDigest

class HashCalculator(private val contentResolver: ContentResolver) {

    companion object {
        private const val BUFFER_SIZE = 8192
        private const val LARGE_FILE_THRESHOLD = 10L * 1024 * 1024
    }

    /**
     * Вычисляет SHA-256 хеш файла.
     * Возвращает null если файл недоступен.
     */
    fun calculate(uri: Uri, size: Long): String? {
        return try {
            val inputStream = contentResolver.openInputStream(uri)
            if (inputStream == null) {
                return null
            }

            val digest = MessageDigest.getInstance("SHA-256")
            val limit = if (size > LARGE_FILE_THRESHOLD) LARGE_FILE_THRESHOLD else size

            inputStream.use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                var bytesRead: Long = 0

                while (bytesRead < limit) {
                    val toRead = minOf(BUFFER_SIZE.toLong(), limit - bytesRead).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    digest.update(buffer, 0, read)
                    bytesRead += read
                }
            }

            if (size > LARGE_FILE_THRESHOLD) {
                digest.update(size.toString().toByteArray())
            }

            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: FileNotFoundException) {
            null
        } catch (e: SecurityException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Вычисляет SHA-256 хеш из массива байтов.
     * Используется для сжатых изображений.
     */
    fun calculateFromBytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
