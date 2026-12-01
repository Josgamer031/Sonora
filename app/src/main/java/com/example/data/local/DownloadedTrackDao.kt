package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadedTrackDao {
    @Query("SELECT * FROM downloaded_tracks ORDER BY downloadedAt DESC")
    fun observeAllDownloads(): Flow<List<DownloadedTrackEntity>>

    @Query("SELECT * FROM downloaded_tracks WHERE status = 'COMPLETED' ORDER BY downloadedAt DESC")
    fun observeCompletedDownloads(): Flow<List<DownloadedTrackEntity>>

    @Query("SELECT * FROM downloaded_tracks WHERE videoId = :videoId LIMIT 1")
    suspend fun getByVideoId(videoId: String): DownloadedTrackEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(track: DownloadedTrackEntity)

    @Query("UPDATE downloaded_tracks SET progress = :progress, fileSizeBytes = :bytes WHERE videoId = :videoId")
    suspend fun updateProgress(videoId: String, progress: Int, bytes: Long)

    @Query("UPDATE downloaded_tracks SET status = 'COMPLETED', progress = 100, localFilePath = :filePath, fileSizeBytes = :bytes, mimeType = :mimeType, downloadedAt = :timestamp WHERE videoId = :videoId")
    suspend fun markCompleted(videoId: String, filePath: String, bytes: Long, mimeType: String, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE downloaded_tracks SET status = 'FAILED', progress = 0 WHERE videoId = :videoId")
    suspend fun markFailed(videoId: String)

    @Query("DELETE FROM downloaded_tracks WHERE videoId = :videoId")
    suspend fun deleteByVideoId(videoId: String)
}
