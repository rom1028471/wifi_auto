package com.photosync.app.model

/**
 * Фильтр для выбора файлов к синхронизации
 */
data class SyncFilter(
    val mediaType: MediaType = MediaType.ALL,
    val dateRange: DateRange = DateRange.ALL
) {
    enum class MediaType {
        ALL,
        PHOTOS,
        VIDEOS
    }

    enum class DateRange {
        ALL,
        TODAY,
        WEEK,
        MONTH
    }

    companion object {
        val DEFAULT = SyncFilter()
    }
}
