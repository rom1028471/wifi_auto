package com.photosync.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface SyncedFileDao {

    @Query("SELECT file_hash FROM synced_files")
    suspend fun getAllHashes(): List<String>

    @Query("SELECT * FROM synced_files WHERE file_hash = :hash")
    suspend fun getByHash(hash: String): SyncedFile?

    @Insert
    suspend fun insert(file: SyncedFile)

    @Query("DELETE FROM synced_files WHERE file_hash IN (:hashes)")
    suspend fun deleteByHashes(hashes: List<String>)

    @Query("SELECT COUNT(*) FROM synced_files")
    suspend fun getCount(): Int
}
