package com.photosync.app.api

import okhttp3.MultipartBody
import okhttp3.RequestBody
import retrofit2.Response
import retrofit2.http.*

data class HealthResponse(
    val status: String,
    val version: String
)

data class AuthVerifyResponse(
    val valid: Boolean
)

data class DeviceRegisterRequest(
    val id: String,
    val name: String,
    val model: String,
    val manufacturer: String,
    val android_version: String,
    val app_version: String
)

data class DeviceRegisterResponse(
    val success: Boolean,
    val message: String?
)

data class DeviceInfo(
    val id: String,
    val name: String,
    val model: String,
    val manufacturer: String,
    val android_version: String,
    val app_version: String,
    val registered_at: String,
    val last_seen_at: String,
    val files_count: Int,
    val total_size_mb: Long
)

data class DevicesListResponse(
    val devices: List<DeviceInfo>
)

data class SyncCheckRequest(
    val device_id: String?,
    val hashes: List<String>,
    val delete_after_days: Int = 0
)

data class SyncCheckResponse(
    val missing: List<String>,
    val deletable: List<String>
)

data class UploadResponse(
    val success: Boolean,
    val server_path: String?,
    val error: String?
)

data class StatsResponse(
    val total_files: Int,
    val total_size_mb: Long,
    val photo_count: Int,
    val video_count: Int,
    val oldest_file_at: String?,
    val newest_file_at: String?
)

interface ApiService {

    @GET("api/health")
    suspend fun health(): Response<HealthResponse>

    @POST("api/auth/verify")
    suspend fun verifyAuth(): Response<AuthVerifyResponse>

    @POST("api/device/register")
    suspend fun registerDevice(@Body request: DeviceRegisterRequest): Response<DeviceRegisterResponse>

    @GET("api/devices")
    suspend fun listDevices(): Response<DevicesListResponse>

    @POST("api/sync/check")
    suspend fun syncCheck(@Body request: SyncCheckRequest): Response<SyncCheckResponse>

    @Multipart
    @POST("api/upload")
    suspend fun upload(
        @Part file: MultipartBody.Part,
        @Part("original_hash") originalHash: RequestBody,  // Хеш оригинала для дедупликации
        @Part("filename") filename: RequestBody,
        @Part("created_at") createdAt: RequestBody,
        @Part("device_id") deviceId: RequestBody?
    ): Response<UploadResponse>

    @GET("api/stats")
    suspend fun stats(@Query("device_id") deviceId: String? = null): Response<StatsResponse>
}
