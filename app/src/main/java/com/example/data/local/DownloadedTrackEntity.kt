package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.data.model.Track

enum class DownloadStatus {
    DOWNLOADING,
    COMPLETED,
    FAILED
}

@Entity(tableName = "downloaded_tracks")
data class DownloadedTrackEntity(
    @PrimaryKey val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String,
    val durationSeconds: Long,
    val localFilePath: String,
    val mimeType: String,
    val fileSizeBytes: Long,
    val status: String,
    val progress: Int,
    val downloadedAt: Long = System.currentTimeMillis()
) {
    fun toTrack() = Track(
        videoId = videoId,
        title = title,
        artist = artist,
        thumbnailUrl = thumbnailUrl,
        durationSeconds = durationSeconds,
        sourceLabel = "Offline"
    )
}
