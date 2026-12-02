package com.example.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.example.data.local.AudioQuality
import com.example.data.local.SettingsDataStore
import com.example.data.model.LyricsResult
import com.example.data.model.StreamExtractionResult
import com.example.data.model.Track
import com.example.data.remote.YouTubeMusicExtractor
import com.example.data.repository.OfflineDownloadManager
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed interface LyricsUiState {
    data object Idle : LyricsUiState
    data object Loading : LyricsUiState
    data class Loaded(val result: LyricsResult) : LyricsUiState
    data object NotFound : LyricsUiState
}

data class PlaybackUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isResolvingStream: Boolean = false,
    val isCurrentTrackOffline: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val sleepTimerRemainingSeconds: Int? = null,
    val lyricsState: LyricsUiState = LyricsUiState.Idle,
    val errorMessage: String? = null
)

class PlayerController(
    private val context: Context,
    private val extractor: YouTubeMusicExtractor,
    private val downloadManager: OfflineDownloadManager,
    private val settingsDataStore: SettingsDataStore,
    private val equalizerController: AudioEqualizerController
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    private var resolveJob: Job? = null
    private var relatedJob: Job? = null
    private var lyricsJob: Job? = null
    private var tickerJob: Job? = null
    private var sleepTimerJob: Job? = null

    private var currentQuality: AudioQuality = AudioQuality.HIGH
    private var fallbackTriedForVideoId: String? = null
    var onTrackPlayedListener: ((Track) -> Unit)? = null

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            settingsDataStore.preferencesFlow.collect { prefs ->
                currentQuality = prefs.audioQuality
            }
        }
    }

    fun connect() {
        if (controllerFuture != null) return
        val sessionToken = SessionToken(
            appContext,
            ComponentName(appContext, SonoraPlaybackService::class.java)
        )
        val future = MediaController.Builder(appContext, sessionToken).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val ctrl = future.get()
                mediaController = ctrl
                attachPlayerListener(ctrl)
                startPositionTicker()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect MediaController", e)
                controllerFuture = null
            }
        }, ContextCompat.getMainExecutor(appContext))
    }

    private fun attachPlayerListener(player: Player) {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _uiState.update { it.copy(isPlaying = isPlaying) }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                _uiState.update {
                    it.copy(
                        isBuffering = playbackState == Player.STATE_BUFFERING,
                        isResolvingStream = if (playbackState == Player.STATE_READY) false else it.isResolvingStream,
                        durationMs = player.duration.takeIf { d -> d > 0 }
                            ?: ((it.currentTrack?.durationSeconds ?: 0L) * 1000L)
                    )
                }
                if (playbackState == Player.STATE_ENDED) {
                    handleTrackEnded()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val activeTrack = _uiState.value.currentTrack
                val failingMediaId = mediaController?.currentMediaItem?.mediaId
                if (activeTrack != null && failingMediaId != null && failingMediaId != activeTrack.videoId) {
                    Log.d(TAG, "Ignoring stale error from outgoing mediaId=$failingMediaId")
                    return
                }
                val isOffline = _uiState.value.isCurrentTrackOffline
                if (activeTrack != null && !isOffline && fallbackTriedForVideoId != activeTrack.videoId) {
                    fallbackTriedForVideoId = activeTrack.videoId
                    Log.w(TAG, "ExoPlayer error (${error.errorCodeName}) on ${activeTrack.videoId}; retrying via fallback")
                    retryCurrentTrackWithFallback(activeTrack)
                    return
                }
                Log.e(TAG, "ExoPlayer error: ${error.errorCodeName}", error)
                _uiState.update {
                    it.copy(
                        isBuffering = false,
                        isResolvingStream = false,
                        errorMessage = "No se pudo reproducir \"${activeTrack?.title ?: "esta canción"}\" desde tu red."
                    )
                }
            }
        })
    }

    fun playTrack(track: Track, queueContext: List<Track> = listOf(track)) {
        connect()
        fallbackTriedForVideoId = null
        mediaController?.stop()
        mediaController?.clearMediaItems()
        val effectiveQueue = if (queueContext.any { it.videoId == track.videoId }) {
            queueContext
        } else {
            listOf(track) + queueContext
        }
        val idx = effectiveQueue.indexOfFirst { it.videoId == track.videoId }.coerceAtLeast(0)

        _uiState.update {
            it.copy(
                currentTrack = track,
                queue = effectiveQueue,
                currentIndex = idx,
                isResolvingStream = true,
                isBuffering = true,
                positionMs = 0L,
                durationMs = track.durationSeconds * 1000L,
                errorMessage = null,
                lyricsState = LyricsUiState.Loading
            )
        }

        startResolvingAndPlaying(track)
        loadLyricsForTrack(track)

        if (effectiveQueue.size <= 1) {
            fetchAutoQueueForTrack(track)
        }
    }

    fun playIndex(index: Int) {
        val state = _uiState.value
        val target = state.queue.getOrNull(index) ?: return
        fallbackTriedForVideoId = null
        mediaController?.stop()
        mediaController?.clearMediaItems()
        _uiState.update {
            it.copy(
                currentTrack = target,
                currentIndex = index,
                isResolvingStream = true,
                isBuffering = true,
                positionMs = 0L,
                durationMs = target.durationSeconds * 1000L,
                errorMessage = null,
                lyricsState = LyricsUiState.Loading
            )
        }
        startResolvingAndPlaying(target)
        loadLyricsForTrack(target)
    }

    fun addToQueueNext(track: Track) {
        val hadTrack = _uiState.value.currentTrack != null
        if (!hadTrack) {
            playTrack(track)
            return
        }
        _uiState.update { state ->
            val current = state.currentTrack ?: return@update state
            if (current.videoId == track.videoId) return@update state
            val mutable = state.queue.filterNot { it.videoId == track.videoId }.toMutableList()
            val newCurrentIdx = mutable.indexOfFirst { it.videoId == current.videoId }.coerceAtLeast(0)
            val insertAt = (newCurrentIdx + 1).coerceIn(0, mutable.size)
            mutable.add(insertAt, track)
            state.copy(queue = mutable, currentIndex = newCurrentIdx)
        }
    }

    fun removeFromQueue(index: Int) {
        _uiState.update { state ->
            if (index !in state.queue.indices || index == state.currentIndex) return@update state
            val mutable = state.queue.toMutableList()
            mutable.removeAt(index)
            val adjustedCurrentIdx = if (index < state.currentIndex) {
                (state.currentIndex - 1).coerceAtLeast(0)
            } else {
                state.currentIndex
            }
            state.copy(queue = mutable, currentIndex = adjustedCurrentIdx)
        }
    }

    fun clearUpcomingQueue() {
        _uiState.update { state ->
            val current = state.currentTrack ?: return@update state
            state.copy(queue = listOf(current), currentIndex = 0)
        }
    }

    fun togglePlayPause() {
        val ctrl = mediaController ?: return
        if (ctrl.isPlaying) {
            ctrl.pause()
        } else {
            when (ctrl.playbackState) {
                Player.STATE_IDLE -> {
                    _uiState.value.currentTrack?.let { startResolvingAndPlaying(it) }
                }
                Player.STATE_ENDED -> {
                    ctrl.seekTo(0L)
                    ctrl.play()
                }
                else -> {
                    ctrl.play()
                }
            }
        }
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs.coerceAtLeast(0L))
        _uiState.update { it.copy(positionMs = positionMs.coerceAtLeast(0L)) }
    }

    fun skipNext() {
        val state = _uiState.value
        if (state.queue.isEmpty()) return
        if (state.shuffleEnabled && state.queue.size > 1) {
            val candidates = state.queue.indices.filter { it != state.currentIndex }
            playIndex(candidates.random())
            return
        }
        val nextIdx = state.currentIndex + 1
        if (nextIdx < state.queue.size) {
            playIndex(nextIdx)
        } else if (state.repeatMode == Player.REPEAT_MODE_ALL) {
            playIndex(0)
        }
    }

    fun skipPrevious() {
        val ctrl = mediaController
        if (ctrl != null && ctrl.currentPosition > 3500L) {
            seekTo(0L)
            return
        }
        val state = _uiState.value
        if (state.queue.isEmpty()) return
        val prevIdx = state.currentIndex - 1
        if (prevIdx >= 0) {
            playIndex(prevIdx)
        } else if (state.repeatMode == Player.REPEAT_MODE_ALL) {
            playIndex(state.queue.lastIndex)
        } else {
            seekTo(0L)
        }
    }

    fun toggleShuffle() {
        _uiState.update { it.copy(shuffleEnabled = !it.shuffleEnabled) }
    }

    fun cycleRepeatMode() {
        _uiState.update { state ->
            val next = when (state.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            state.copy(repeatMode = next)
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun setSleepTimer(minutes: Int?) {
        sleepTimerJob?.cancel()
        if (minutes == null || minutes <= 0) {
            _uiState.update { it.copy(sleepTimerRemainingSeconds = null) }
            return
        }
        sleepTimerJob = scope.launch {
            var remaining = minutes * 60
            while (remaining > 0 && isActive) {
                _uiState.update { it.copy(sleepTimerRemainingSeconds = remaining) }
                delay(1000L)
                remaining--
            }
            if (isActive) {
                mediaController?.pause()
                _uiState.update { it.copy(sleepTimerRemainingSeconds = null) }
            }
        }
    }

    private fun handleTrackEnded() {
        val state = _uiState.value
        if (state.repeatMode == Player.REPEAT_MODE_ONE) {
            seekTo(0L)
            mediaController?.play()
            return
        }
        if (state.currentIndex + 1 < state.queue.size ||
            state.repeatMode == Player.REPEAT_MODE_ALL ||
            state.shuffleEnabled
        ) {
            skipNext()
        }
    }

    private fun startResolvingAndPlaying(track: Track) {
        resolveJob?.cancel()
        resolveJob = scope.launch {
            try {
                val localUri = downloadManager.getLocalUriIfAvailable(track.videoId)
                if (localUri != null) {
                    prepareAndPlayMediaItem(
                        track = track,
                        uri = localUri,
                        mimeType = "",
                        isHls = false,
                        isOffline = true
                    )
                    return@launch
                }

                val quality = runCatching {
                    settingsDataStore.preferencesFlow.first().audioQuality
                }.getOrDefault(currentQuality)

                when (
                    val extraction = extractor.extractAudioStreamDetailed(
                        videoId = track.videoId,
                        quality = quality,
                        trackTitle = track.title,
                        trackArtist = track.artist,
                        trackDurationSeconds = track.durationSeconds
                    )
                ) {
                    is StreamExtractionResult.Success -> {
                        prepareAndPlayMediaItem(
                            track = track,
                            uri = Uri.parse(extraction.stream.url),
                            mimeType = extraction.stream.mimeType,
                            isHls = extraction.stream.isHls,
                            isOffline = false
                        )
                    }
                    is StreamExtractionResult.Unavailable -> {
                        _uiState.update {
                            it.copy(
                                isResolvingStream = false,
                                isBuffering = false,
                                errorMessage = "Audio no disponible para \"${track.title}\": ${extraction.message}"
                            )
                        }
                    }
                    is StreamExtractionResult.NetworkError -> {
                        _uiState.update {
                            it.copy(
                                isResolvingStream = false,
                                isBuffering = false,
                                errorMessage = extraction.message
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Stream resolution failed", e)
                _uiState.update {
                    it.copy(
                        isResolvingStream = false,
                        isBuffering = false,
                        errorMessage = "Error al preparar el audio sin anuncios."
                    )
                }
            }
        }
    }

    private fun retryCurrentTrackWithFallback(track: Track) {
        resolveJob?.cancel()
        resolveJob = scope.launch {
            _uiState.update {
                it.copy(
                    isResolvingStream = true,
                    isBuffering = true,
                    errorMessage = null
                )
            }
            try {
                val quality = runCatching {
                    settingsDataStore.preferencesFlow.first().audioQuality
                }.getOrDefault(currentQuality)
                when (
                    val extraction = extractor.extractAudioStreamFallbackOnly(
                        videoId = track.videoId,
                        quality = quality,
                        trackTitle = track.title,
                        trackArtist = track.artist,
                        trackDurationSeconds = track.durationSeconds
                    )
                ) {
                    is StreamExtractionResult.Success -> {
                        prepareAndPlayMediaItem(
                            track = track,
                            uri = Uri.parse(extraction.stream.url),
                            mimeType = extraction.stream.mimeType,
                            isHls = extraction.stream.isHls,
                            isOffline = false
                        )
                    }
                    is StreamExtractionResult.Unavailable -> {
                        _uiState.update {
                            it.copy(
                                isResolvingStream = false,
                                isBuffering = false,
                                errorMessage = extraction.message
                            )
                        }
                    }
                    is StreamExtractionResult.NetworkError -> {
                        _uiState.update {
                            it.copy(
                                isResolvingStream = false,
                                isBuffering = false,
                                errorMessage = extraction.message
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Fallback recovery failed", e)
                _uiState.update {
                    it.copy(
                        isResolvingStream = false,
                        isBuffering = false,
                        errorMessage = "No se pudo reproducir desde tu red Wi-Fi."
                    )
                }
            }
        }
    }

    private suspend fun prepareAndPlayMediaItem(
        track: Track,
        uri: Uri,
        mimeType: String,
        isHls: Boolean,
        isOffline: Boolean
    ) {
        var attempts = 0
        while (mediaController == null && attempts < 40) {
            delay(100L)
            attempts++
        }
        val ctrl = mediaController ?: run {
            _uiState.update {
                it.copy(
                    isResolvingStream = false,
                    isBuffering = false,
                    errorMessage = "No se pudo iniciar el servicio de audio."
                )
            }
            return
        }
        if (_uiState.value.currentTrack?.videoId != track.videoId) return

        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setArtworkUri(Uri.parse(track.bestThumbnailUrl))
            .build()

        val itemBuilder = MediaItem.Builder()
            .setMediaId(track.videoId)
            .setUri(uri)
            .setMediaMetadata(metadata)

        if (!isOffline) {
            val resolvedMime = when {
                isHls -> MimeTypes.APPLICATION_M3U8
                mimeType.startsWith("audio/") -> mimeType
                else -> null
            }
            if (resolvedMime != null) {
                itemBuilder.setMimeType(resolvedMime)
            }
        }

        ctrl.setMediaItem(itemBuilder.build())
        ctrl.prepare()
        ctrl.play()

        _uiState.update {
            it.copy(
                isResolvingStream = false,
                isCurrentTrackOffline = isOffline,
                errorMessage = null
            )
        }
        onTrackPlayedListener?.invoke(track)
    }

    private fun fetchAutoQueueForTrack(track: Track) {
        relatedJob?.cancel()
        relatedJob = scope.launch {
            try {
                val related = extractor.fetchRelatedTracks(track.videoId, track.artist, track.title)
                if (related.isNotEmpty()) {
                    _uiState.update { state ->
                        if (state.currentTrack?.videoId != track.videoId) return@update state
                        val existingIds = state.queue.map { it.videoId }.toSet()
                        val filtered = related.filterNot { it.videoId in existingIds }
                        state.copy(queue = state.queue + filtered)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private fun loadLyricsForTrack(track: Track) {
        lyricsJob?.cancel()
        lyricsJob = scope.launch {
            _uiState.update { it.copy(lyricsState = LyricsUiState.Loading) }
            val result = extractor.fetchLyrics(track.title, track.artist, track.durationSeconds)
            _uiState.update { state ->
                if (state.currentTrack?.videoId != track.videoId) return@update state
                state.copy(
                    lyricsState = if (result != null) LyricsUiState.Loaded(result) else LyricsUiState.NotFound
                )
            }
        }
    }

    private fun startPositionTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val ctrl = mediaController
                if (ctrl != null && ctrl.isPlaying) {
                    val dur = ctrl.duration.takeIf { it > 0 }
                        ?: ((_uiState.value.currentTrack?.durationSeconds ?: 0L) * 1000L)
                    _uiState.update {
                        it.copy(
                            positionMs = ctrl.currentPosition.coerceAtLeast(0L),
                            durationMs = dur
                        )
                    }
                }
                delay(450L)
            }
        }
    }

    fun release() {
        tickerJob?.cancel()
        resolveJob?.cancel()
        relatedJob?.cancel()
        lyricsJob?.cancel()
        sleepTimerJob?.cancel()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
    }

    companion object {
        private const val TAG = "PlayerController"
    }
}
