package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

data class Track(
    val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String = "",
    val durationSeconds: Long = 0L,
    val sourceLabel: String = "YouTube Audio"
) {
    val bestThumbnailUrl: String
        get() = thumbnailUrl.ifBlank { "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" }
}

data class AudioStreamInfo(
    val url: String,
    val mimeType: String,
    val bitrateBps: Int,
    val isHls: Boolean = false,
    val userAgent: String = "Mozilla/5.0",
    val headers: Map<String, String> = mapOf("User-Agent" to userAgent)
)

sealed interface StreamExtractionResult {
    data class Success(val stream: AudioStreamInfo) : StreamExtractionResult
    data class Unavailable(val message: String) : StreamExtractionResult
    data class NetworkError(val message: String) : StreamExtractionResult
}

data class SearchPageResult(
    val tracks: List<Track>,
    val continuationToken: String? = null
)

data class SyncedLyricLine(
    val timestampMs: Long,
    val text: String
)

data class LyricsResult(
    val plainLyrics: String? = null,
    val syncedLines: List<SyncedLyricLine> = emptyList(),
    val source: String = "LRCLib"
)

data class ExploreSection(
    val id: String,
    val title: String,
    val subtitle: String,
    val tracks: List<Track>
)

data class MoodGenre(
    val id: String,
    val title: String,
    val query: String,
    val colorHex: Long
)

@Keep
@IgnoreExtraProperties
data class PlaylistDoc(
    @DocumentId val id: String = "",
    val userId: String = "",
    val name: String = "",
    val description: String = "",
    val coverUrl: String = "",
    val trackCount: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class PlaylistTrackDoc(
    @DocumentId val id: String = "",
    val userId: String = "",
    val videoId: String = "",
    val title: String = "",
    val artist: String = "",
    val thumbnailUrl: String = "",
    val durationSeconds: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toTrack() = Track(
        videoId = videoId.ifBlank { id },
        title = title,
        artist = artist,
        thumbnailUrl = thumbnailUrl,
        durationSeconds = durationSeconds
    )
}

@Keep
@IgnoreExtraProperties
data class FavoriteTrackDoc(
    @DocumentId val id: String = "",
    val userId: String = "",
    val videoId: String = "",
    val title: String = "",
    val artist: String = "",
    val thumbnailUrl: String = "",
    val durationSeconds: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toTrack() = Track(
        videoId = videoId.ifBlank { id },
        title = title,
        artist = artist,
        thumbnailUrl = thumbnailUrl,
        durationSeconds = durationSeconds
    )
}

@Keep
@IgnoreExtraProperties
data class HistoryTrackDoc(
    @DocumentId val id: String = "",
    val userId: String = "",
    val videoId: String = "",
    val title: String = "",
    val artist: String = "",
    val thumbnailUrl: String = "",
    val durationSeconds: Long = 0L,
    val playCount: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toTrack() = Track(
        videoId = videoId.ifBlank { id },
        title = title,
        artist = artist,
        thumbnailUrl = thumbnailUrl,
        durationSeconds = durationSeconds
    )
}

fun formatDuration(seconds: Long): String {
    if (seconds <= 0L) return "0:00"
    val hrs = seconds / 3600
    val mins = (seconds % 3600) / 60
    val secs = seconds % 60
    return if (hrs > 0) {
        String.format("%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format("%d:%02d", mins, secs)
    }
}

fun formatDurationMs(ms: Long): String = formatDuration((ms.coerceAtLeast(0L)) / 1000L)
