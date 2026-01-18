package com.photosync.app.model

import android.net.Uri

data class MediaFile(
    val id: Long,
    val uri: Uri,
    val path: String,
    val name: String,
    val size: Long,
    val mimeType: String,
    val dateCreated: Long,
    var hash: String? = null
)
