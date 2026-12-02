package com.example.data.repository

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.local.AudioQuality
import com.example.data.local.DownloadStatus
import com.example.data.local.DownloadedTrackDao
import com.example.data.local.DownloadedTrackEntity
import com.example.data.model.StreamExtractionResult
import com.example.data.model.Track
import com.example.data.remote.YouTubeMusicExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

class OfflineDownloadManager(
    context: Context,
    private val dao: DownloadedTrackDao,
    private val extractor: YouTubeMusicExtractor
) {
    private val appContext = context.applicationContext
    private val downloadsDir = File(appContext.filesDir, "downloads").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadSemaphore = Semaphore(2)

    val allDownloads: Flow<List<DownloadedTrackEntity>> = dao.observeAllDownloads()
    val completedDownloads: Flow<List<DownloadedTrackEntity>> = dao.observeCompletedDownloads()

    suspend fun getLocalUriIfAvailable(videoId: String): Uri? = withContext(Dispatchers.IO) {
        val entry = dao.getByVideoId(videoId) ?: return@withContext null
        if (entry.status != DownloadStatus.COMPLETED.name) return@withContext null
        val file = File(entry.localFilePath)
        if (file.exists() && file.length() > 1024L) Uri.fromFile(file) else null
    }

    fun downloadTrack(track: Track, quality: AudioQuality = AudioQuality.HIGH) {
        scope.launch {
            downloadSemaphore.withPermit {
                performDownload(track, quality)
            }
        }
    }

    fun downloadPlaylist(tracks: List<Track>, quality: AudioQuality = AudioQuality.HIGH) {
        scope.launch {
            tracks.forEach { track ->
                val existing = dao.getByVideoId(track.videoId)
                if (existing?.status != DownloadStatus.COMPLETED.name) {
                    downloadSemaphore.withPermit {
                        performDownload(track, quality)
                    }
                }
            }
        }
    }

    private suspend fun performDownload(track: Track, quality: AudioQuality) {
        try {
            val existing = dao.getByVideoId(track.videoId)
            if (existing?.status == DownloadStatus.COMPLETED.name && File(existing.localFilePath).exists()) {
                return
            }

            dao.upsert(
                DownloadedTrackEntity(
                    videoId = track.videoId,
                    title = track.title,
                    artist = track.artist,
                    thumbnailUrl = track.bestThumbnailUrl,
                    durationSeconds = track.durationSeconds,
                    localFilePath = "",
                    mimeType = "audio/mp4",
                    fileSizeBytes = 0L,
                    status = DownloadStatus.DOWNLOADING.name,
                    progress = 2
                )
            )

            val extraction = extractor.extractAudioStreamDetailed(
                videoId = track.videoId,
                quality = quality,
                trackTitle = track.title,
                trackArtist = track.artist,
                trackDurationSeconds = track.durationSeconds
            )
            val streamInfo = (extraction as? StreamExtractionResult.Success)?.stream
            if (streamInfo == null) {
                Log.w(TAG, "Offline download failed for ${track.videoId}: $extraction")
                dao.markFailed(track.videoId)
                return
            }

            if (streamInfo.isHls) {
                val hlsSuccess = downloadHlsToDisk(track, streamInfo.url, streamInfo.mimeType, streamInfo.headers)
                if (!hlsSuccess) {
                    Log.w(TAG, "Offline HLS download failed for ${track.videoId}")
                    dao.markFailed(track.videoId)
                }
                return
            }

            val ext = when {
                streamInfo.mimeType.contains("webm", ignoreCase = true) -> "webm"
                streamInfo.mimeType.contains("mpeg", ignoreCase = true) -> "mp3"
                streamInfo.mimeType.contains("ogg", ignoreCase = true) -> "ogg"
                else -> "m4a"
            }
            val outFile = File(downloadsDir, "${track.videoId}.$ext")
            val tempFile = File(downloadsDir, "${track.videoId}.$ext.part")

            val req = buildRequest(streamInfo.url, streamInfo.headers)

            extractor.streamHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    dao.markFailed(track.videoId)
                    return
                }
                val body = resp.body ?: run {
                    dao.markFailed(track.videoId)
                    return
                }

                val totalBytes = body.contentLength()
                var downloadedBytes = 0L
                var lastReportedProgress = 0

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloadedBytes += read
                            val progress = if (totalBytes > 0L) {
                                ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(5, 99)
                            } else {
                                50
                            }
                            if (progress - lastReportedProgress >= 5) {
                                lastReportedProgress = progress
                                dao.updateProgress(track.videoId, progress, downloadedBytes)
                            }
                        }
                        output.flush()
                    }
                }

                if (outFile.exists()) outFile.delete()
                tempFile.renameTo(outFile)
                dao.markCompleted(
                    videoId = track.videoId,
                    filePath = outFile.absolutePath,
                    bytes = outFile.length(),
                    mimeType = streamInfo.mimeType
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Offline download failed for ${track.videoId}", e)
            dao.markFailed(track.videoId)
        }
    }

    private suspend fun downloadHlsToDisk(
        track: Track,
        playlistUrl: String,
        streamMimeType: String,
        headers: Map<String, String>
    ): Boolean {
        val initialText = fetchText(playlistUrl, headers) ?: return false
        var mediaUrl = playlistUrl
        var mediaText = initialText

        // Follow master playlist if variants are present
        if (initialText.contains("#EXT-X-STREAM-INF")) {
            val variantUrl = pickBestVariantUrl(playlistUrl, initialText) ?: return false
            mediaUrl = variantUrl
            mediaText = fetchText(mediaUrl, headers) ?: return false
        }

        val lines = mediaText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.any { it.startsWith("#EXT-X-KEY") && !it.contains("METHOD=NONE", ignoreCase = true) }) {
            return false
        }

        val baseUrl = mediaUrl.toHttpUrlOrNull() ?: return false
        var initMapUrl: String? = null
        val segmentUrls = mutableListOf<String>()

        for (line in lines) {
            if (line.startsWith("#EXT-X-MAP:")) {
                val uriMatch = Regex("""URI="([^"]+)"""").find(line)
                val rawUri = uriMatch?.groupValues?.getOrNull(1)
                if (!rawUri.isNullOrBlank()) {
                    initMapUrl = baseUrl.resolve(rawUri)?.toString()
                }
            } else if (!line.startsWith("#")) {
                baseUrl.resolve(line)?.toString()?.let { segmentUrls.add(it) }
            }
        }

        if (segmentUrls.isEmpty()) return false

        val isMp4 = initMapUrl != null ||
            streamMimeType.contains("mp4", ignoreCase = true) ||
            segmentUrls.first().contains(".m4s") ||
            segmentUrls.first().contains(".mp4")
        val ext = when {
            isMp4 -> "m4a"
            streamMimeType.contains("mpeg", ignoreCase = true) || segmentUrls.first().contains(".mp3") -> "mp3"
            else -> "aac"
        }
        val finalMime = when (ext) {
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            else -> "audio/aac"
        }

        val outFile = File(downloadsDir, "${track.videoId}.$ext")
        val tempFile = File(downloadsDir, "${track.videoId}.$ext.part")
        if (tempFile.exists()) tempFile.delete()

        val partsToDownload = buildList {
            if (initMapUrl != null) add(initMapUrl)
            addAll(segmentUrls)
        }

        var downloadedBytes = 0L
        var lastReportedProgress = 0
        val buffer = ByteArray(16 * 1024)

        try {
            FileOutputStream(tempFile).use { output ->
                partsToDownload.forEachIndexed { idx, partUrl ->
                    val req = buildRequest(partUrl, headers)
                    extractor.streamHttpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            tempFile.delete()
                            return false
                        }
                        val body = resp.body ?: run {
                            tempFile.delete()
                            return false
                        }
                        body.byteStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloadedBytes += read
                            }
                        }
                    }
                    val progress = (((idx + 1) * 95) / partsToDownload.size).coerceIn(5, 98)
                    if (progress - lastReportedProgress >= 5 || idx == partsToDownload.lastIndex) {
                        lastReportedProgress = progress
                        dao.updateProgress(track.videoId, progress, downloadedBytes)
                    }
                }
                output.flush()
            }

            if (tempFile.length() <= 1024L) {
                tempFile.delete()
                return false
            }
            if (outFile.exists()) outFile.delete()
            tempFile.renameTo(outFile)
            dao.markCompleted(
                videoId = track.videoId,
                filePath = outFile.absolutePath,
                bytes = outFile.length(),
                mimeType = finalMime
            )
            return true
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            tempFile.delete()
            Log.e(TAG, "HLS segment download error for ${track.videoId}", e)
            return false
        }
    }

    private fun pickBestVariantUrl(masterUrl: String, masterText: String): String? {
        val base = masterUrl.toHttpUrlOrNull() ?: return null
        val lines = masterText.lineSequence().map { it.trim() }.toList()
        var bestBandwidth = -1
        var bestUrl: String? = null
        var pendingBandwidth = 0
        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingBandwidth = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                val resolved = base.resolve(line)?.toString()
                if (resolved != null && (bestUrl == null || pendingBandwidth > bestBandwidth)) {
                    bestBandwidth = pendingBandwidth
                    bestUrl = resolved
                }
                pendingBandwidth = 0
            }
        }
        return bestUrl
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? {
        return runCatching {
            extractor.streamHttpClient.newCall(buildRequest(url, headers)).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        }.getOrNull()
    }

    private fun buildRequest(url: String, headers: Map<String, String>): Request {
        val reqBuilder = Request.Builder().url(url)
        headers.forEach { (k, v) ->
            if (v.isNotBlank()) reqBuilder.header(k, v)
        }
        return reqBuilder.build()
    }

    suspend fun deleteDownload(videoId: String) = withContext(Dispatchers.IO) {
        val entry = dao.getByVideoId(videoId)
        if (entry != null && entry.localFilePath.isNotBlank()) {
            runCatching { File(entry.localFilePath).delete() }
        }
        dao.deleteByVideoId(videoId)
    }

    companion object {
        private const val TAG = "OfflineDownloadMgr"
    }
}
