package com.photosync.app.sync

import android.content.ContentResolver
import android.content.ContentUris
import android.os.Build
import android.provider.MediaStore
import com.photosync.app.model.MediaFile
import com.photosync.app.model.SyncFilter
import com.photosync.app.util.SecurePrefs
import java.util.Calendar

class MediaScanner(
    private val contentResolver: ContentResolver,
    private val prefs: SecurePrefs
) {

    var filter: SyncFilter = SyncFilter.DEFAULT

    fun scan(): List<MediaFile> {
        val files = mutableListOf<MediaFile>()

        when (filter.mediaType) {
            SyncFilter.MediaType.ALL -> {
                files.addAll(scanImages())
                files.addAll(scanVideos())
            }
            SyncFilter.MediaType.PHOTOS -> {
                files.addAll(scanImages())
            }
            SyncFilter.MediaType.VIDEOS -> {
                files.addAll(scanVideos())
            }
        }

        return files
            .filter { matchesDateFilter(it) }
            .sortedBy { it.dateCreated }
    }

    private fun matchesDateFilter(file: MediaFile): Boolean {
        if (filter.dateRange == SyncFilter.DateRange.ALL) {
            return true
        }

        val calendar = Calendar.getInstance()
        val now = System.currentTimeMillis()

        val startTime = when (filter.dateRange) {
            SyncFilter.DateRange.TODAY -> {
                calendar.set(Calendar.HOUR_OF_DAY, 0)
                calendar.set(Calendar.MINUTE, 0)
                calendar.set(Calendar.SECOND, 0)
                calendar.set(Calendar.MILLISECOND, 0)
                calendar.timeInMillis
            }
            SyncFilter.DateRange.WEEK -> {
                now - 7 * 24 * 60 * 60 * 1000L
            }
            SyncFilter.DateRange.MONTH -> {
                now - 30 * 24 * 60 * 60 * 1000L
            }
            SyncFilter.DateRange.ALL -> 0L
        }

        // dateCreated в секундах, startTime в миллисекундах
        return file.dateCreated * 1000 >= startTime
    }

    private fun scanImages(): List<MediaFile> {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATA
        )

        return queryMedia(collection, projection, true)
    }

    private fun scanVideos(): List<MediaFile> {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATA
        )

        return queryMedia(collection, projection, false)
    }

    private fun queryMedia(
        collection: android.net.Uri,
        projection: Array<String>,
        isImage: Boolean
    ): List<MediaFile> {
        val files = mutableListOf<MediaFile>()

        val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} ASC"

        contentResolver.query(collection, projection, null, null, sortOrder)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                val name = cursor.getString(nameColumn) ?: "unknown"
                val size = cursor.getLong(sizeColumn)
                val mimeType = cursor.getString(mimeColumn) ?: ""
                val dateCreated = cursor.getLong(dateColumn)
                val path = cursor.getString(dataColumn) ?: ""

                if (!shouldIncludeFile(path)) continue

                val contentUri = if (isImage) {
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                } else {
                    ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                }

                files.add(
                    MediaFile(
                        id = id,
                        uri = contentUri,
                        path = path,
                        name = name,
                        size = size,
                        mimeType = mimeType,
                        dateCreated = dateCreated
                    )
                )
            }
        }

        return files
    }

    private fun shouldIncludeFile(path: String): Boolean {
        val pathLower = path.lowercase()

        val isCamera = pathLower.contains("dcim/camera")
        val isScreenshots = pathLower.contains("screenshots")
        val isDownloads = pathLower.contains("download")

        if (prefs.sourceCamera && isCamera) return true
        if (prefs.sourceScreenshots && isScreenshots) return true
        if (prefs.sourceDownloads && isDownloads) return true

        return false
    }
}
