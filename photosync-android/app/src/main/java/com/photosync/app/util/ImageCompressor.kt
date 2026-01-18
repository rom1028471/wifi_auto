package com.photosync.app.util

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.ByteArrayOutputStream

/**
 * Утилита для сжатия изображений перед отправкой на сервер.
 * Позволяет экономить трафик и место на сервере.
 */
class ImageCompressor(
    private val contentResolver: ContentResolver
) {

    companion object {
        // Максимальный размер стороны изображения
        const val DEFAULT_MAX_DIMENSION = 2048

        // Качество JPEG (0-100)
        const val DEFAULT_QUALITY = 85

        // Минимальный размер файла для сжатия (500 КБ)
        const val MIN_SIZE_FOR_COMPRESSION = 500 * 1024L
    }

    data class CompressionResult(
        val bytes: ByteArray,
        val originalSize: Long,
        val compressedSize: Long,
        val wasCompressed: Boolean
    ) {
        val savedBytes: Long get() = originalSize - compressedSize
        val compressionRatio: Float get() = if (originalSize > 0) compressedSize.toFloat() / originalSize else 1f
    }

    /**
     * Сжимает изображение если это имеет смысл.
     * Возвращает оригинал если:
     * - Файл меньше MIN_SIZE_FOR_COMPRESSION
     * - Это не изображение (видео и т.д.)
     * - Сжатие не уменьшило размер
     */
    fun compressIfNeeded(
        uri: Uri,
        mimeType: String,
        originalSize: Long,
        maxDimension: Int = DEFAULT_MAX_DIMENSION,
        quality: Int = DEFAULT_QUALITY
    ): CompressionResult? {
        // Сжимаем только JPEG и PNG
        if (!mimeType.startsWith("image/") ||
            mimeType == "image/gif" ||
            mimeType == "image/webp") {
            return null
        }

        // Не сжимаем маленькие файлы
        if (originalSize < MIN_SIZE_FOR_COMPRESSION) {
            return null
        }

        try {
            // Читаем размеры изображения без загрузки в память
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }

            contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, options)
            }

            val imageWidth = options.outWidth
            val imageHeight = options.outHeight

            if (imageWidth <= 0 || imageHeight <= 0) {
                return null
            }

            // Вычисляем коэффициент масштабирования
            val scaleFactor = calculateScaleFactor(imageWidth, imageHeight, maxDimension)

            // Если изображение уже достаточно маленькое и это JPEG — не сжимаем
            if (scaleFactor == 1 && mimeType == "image/jpeg") {
                return null
            }

            // Загружаем изображение с учётом масштабирования
            val loadOptions = BitmapFactory.Options().apply {
                inSampleSize = scaleFactor
            }

            val bitmap = contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, loadOptions)
            } ?: return null

            // Сжимаем в JPEG
            val outputStream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, outputStream)
            bitmap.recycle()

            val compressedBytes = outputStream.toByteArray()

            // Проверяем что сжатие действительно уменьшило размер
            if (compressedBytes.size >= originalSize) {
                return null
            }

            return CompressionResult(
                bytes = compressedBytes,
                originalSize = originalSize,
                compressedSize = compressedBytes.size.toLong(),
                wasCompressed = true
            )

        } catch (e: Exception) {
            return null
        }
    }

    /**
     * Вычисляет коэффициент масштабирования (должен быть степенью 2)
     */
    private fun calculateScaleFactor(width: Int, height: Int, maxDimension: Int): Int {
        val maxSide = maxOf(width, height)
        var scaleFactor = 1

        while (maxSide / scaleFactor > maxDimension) {
            scaleFactor *= 2
        }

        return scaleFactor
    }
}
