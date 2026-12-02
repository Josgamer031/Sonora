package com.example.ui.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.AudioQuality
import com.example.data.local.DownloadedTrackEntity
import com.example.data.local.SettingsDataStore
import com.example.data.local.UserAudioPreferences
import com.example.data.model.ExploreSection
import com.example.data.model.FavoriteTrackDoc
import com.example.data.model.HistoryTrackDoc
import com.example.data.model.PlaylistDoc
import com.example.data.model.PlaylistTrackDoc
import com.example.data.model.Track
import com.example.data.remote.YouTubeMusicExtractor
import com.example.data.repository.LibraryRepository
import com.example.data.repository.OfflineDownloadManager
import com.example.player.AudioEqualizerController
import com.example.player.EqualizerState
import com.example.player.PlaybackUiState
import com.example.player.PlayerController
import com.example.ui.theme.ThemeMode
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

class SonoraViewModel(
    private val currentUserId: String,
    private val extractor: YouTubeMusicExtractor,
    private val libraryRepository: LibraryRepository,
    private val downloadManager: OfflineDownloadManager,
    private val settingsDataStore: SettingsDataStore,
    val playerController: PlayerController,
    val equalizerController: AudioEqualizerController
) : ViewModel() {

    private val _homeState = MutableStateFlow<UiState<List<ExploreSection>>>(UiState.Loading)
    val homeState: StateFlow<UiState<List<ExploreSection>>> = _homeState.asStateFlow()

    private val _selectedMoodId = MutableStateFlow("all")
    val selectedMoodId: StateFlow<String> = _selectedMoodId.asStateFlow()

    private val _moodTracksState = MutableStateFlow<UiState<List<Track>>>(UiState.Success(emptyList()))
    val moodTracksState: StateFlow<UiState<List<Track>>> = _moodTracksState.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResultsState = MutableStateFlow<UiState<List<Track>>>(UiState.Success(emptyList()))
    val searchResultsState: StateFlow<UiState<List<Track>>> = _searchResultsState.asStateFlow()

    private val _searchContinuation = MutableStateFlow<String?>(null)
    private val _isLoadingMoreSearch = MutableStateFlow(false)
    val isLoadingMoreSearch: StateFlow<Boolean> = _isLoadingMoreSearch.asStateFlow()
    val hasMoreSearchResults: StateFlow<Boolean> = _searchContinuation
        .map { !it.isNullOrBlank() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = false
        )

    private val _activePlaylistId = MutableStateFlow<String?>(null)

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    private var searchJob: Job? = null
    private var moodJob: Job? = null

    val playbackState: StateFlow<PlaybackUiState> = playerController.uiState
    val equalizerState: StateFlow<EqualizerState> = equalizerController.state
    val moodGenres = extractor.moodGenres

    val userPreferences: StateFlow<UserAudioPreferences> = settingsDataStore.preferencesFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = UserAudioPreferences()
        )

    val downloads: StateFlow<List<DownloadedTrackEntity>> = downloadManager.allDownloads
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = emptyList()
        )

    val playlistsState: StateFlow<UiState<List<PlaylistDoc>>> =
        libraryRepository.observePlaylists(currentUserId)
            .map<List<PlaylistDoc>, UiState<List<PlaylistDoc>>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val root = firestoreError ?: error
                Log.w(TAG, "Error observing playlists", root)
                emit(UiState.Error(root.message ?: "No se pudieron cargar tus listas."))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                initialValue = UiState.Loading
            )

    val favoritesState: StateFlow<UiState<List<FavoriteTrackDoc>>> =
        libraryRepository.observeFavorites(currentUserId)
            .map<List<FavoriteTrackDoc>, UiState<List<FavoriteTrackDoc>>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val root = firestoreError ?: error
                Log.w(TAG, "Error observing favorites", root)
                emit(UiState.Error(root.message ?: "No se pudieron cargar tus favoritos."))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                initialValue = UiState.Loading
            )

    val historyState: StateFlow<UiState<List<HistoryTrackDoc>>> =
        libraryRepository.observeHistory(currentUserId)
            .map<List<HistoryTrackDoc>, UiState<List<HistoryTrackDoc>>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val root = firestoreError ?: error
                Log.w(TAG, "Error observing history", root)
                emit(UiState.Error(root.message ?: "No se pudo cargar el historial."))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                initialValue = UiState.Loading
            )

    @OptIn(ExperimentalCoroutinesApi::class)
    val activePlaylistTracksState: StateFlow<UiState<List<PlaylistTrackDoc>>> =
        _activePlaylistId.flatMapLatest { plId ->
            if (plId.isNullOrBlank()) {
                flowOf(UiState.Success(emptyList()))
            } else {
                libraryRepository.observePlaylistTracks(currentUserId, plId)
                    .map<List<PlaylistTrackDoc>, UiState<List<PlaylistTrackDoc>>> { UiState.Success(it) }
                    .catch { error ->
                        val firestoreError = generateSequence(error) { it.cause }
                            .filterIsInstance<FirebaseFirestoreException>()
                            .firstOrNull()
                        if (firestoreError == null && error is CancellationException) throw error
                        val root = firestoreError ?: error
                        Log.w(TAG, "Error observing playlist tracks", root)
                        emit(UiState.Error(root.message ?: "No se pudieron cargar las canciones."))
                    }
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = UiState.Loading
        )

    init {
        playerController.onTrackPlayedListener = { track ->
            viewModelScope.launch {
                libraryRepository.recordPlay(track)
            }
        }
        viewModelScope.launch {
            delay(350L)
            playerController.connect()
        }
        loadHomeSections()
    }

    fun loadHomeSections() {
        viewModelScope.launch {
            _homeState.value = UiState.Loading
            try {
                val sections = extractor.fetchHomeSections()
                if (sections.isEmpty()) {
                    _homeState.value = UiState.Error("Sin conexión o sin resultados disponibles ahora.")
                } else {
                    _homeState.value = UiState.Success(sections)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _homeState.value = UiState.Error("No se pudo conectar con YouTube Music.")
            }
        }
    }

    fun selectMood(moodId: String) {
        _selectedMoodId.value = moodId
        if (moodId == "all") {
            _moodTracksState.value = UiState.Success(emptyList())
            return
        }
        val genre = moodGenres.firstOrNull { it.id == moodId } ?: return
        moodJob?.cancel()
        moodJob = viewModelScope.launch {
            _moodTracksState.value = UiState.Loading
            try {
                val tracks = extractor.searchSongsPage(genre.query, targetPages = 2).tracks
                _moodTracksState.value = UiState.Success(tracks)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _moodTracksState.value = UiState.Error("Error al cargar el género ${genre.title}.")
            }
        }
    }

    fun onSearchQueryChange(query: String) {
        _searchQuery.value = query
        searchJob?.cancel()
        if (query.isBlank()) {
            _searchContinuation.value = null
            _isLoadingMoreSearch.value = false
            _searchResultsState.value = UiState.Success(emptyList())
            return
        }
        searchJob = viewModelScope.launch {
            delay(420L)
            executeSearch(query, saveHistory = false)
        }
    }

    fun submitSearch(query: String = _searchQuery.value) {
        _searchQuery.value = query
        if (query.isBlank()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            executeSearch(query, saveHistory = true)
        }
    }

    private suspend fun executeSearch(query: String, saveHistory: Boolean) {
        _searchContinuation.value = null
        _isLoadingMoreSearch.value = false
        _searchResultsState.value = UiState.Loading
        try {
            if (saveHistory) {
                settingsDataStore.addRecentSearch(query)
            }
            val page = extractor.searchSongsPage(query, continuationToken = null, targetPages = 3)
            _searchContinuation.value = page.continuationToken
            _searchResultsState.value = UiState.Success(page.tracks)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _searchResultsState.value = UiState.Error("No se pudo completar la búsqueda.")
        }
    }

    fun loadMoreSearchResults() {
        val token = _searchContinuation.value
        val query = _searchQuery.value.trim()
        if (token.isNullOrBlank() || query.isBlank() || _isLoadingMoreSearch.value) return
        val currentTracks = (_searchResultsState.value as? UiState.Success)?.data ?: return

        viewModelScope.launch {
            _isLoadingMoreSearch.value = true
            try {
                val nextPage = extractor.searchSongsPage(
                    query = query,
                    continuationToken = token,
                    targetPages = 1
                )
                val merged = (currentTracks + nextPage.tracks).distinctBy { it.videoId }
                _searchResultsState.value = UiState.Success(merged)
                _searchContinuation.value = nextPage.continuationToken
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Load more search failed: ${e.message}")
            } finally {
                _isLoadingMoreSearch.value = false
            }
        }
    }

    fun clearRecentSearches() {
        viewModelScope.launch { settingsDataStore.clearRecentSearches() }
    }

    fun openPlaylist(playlistId: String?) {
        _activePlaylistId.value = playlistId
    }

    fun playTrack(track: Track, contextQueue: List<Track> = listOf(track)) {
        playerController.playTrack(track, contextQueue)
    }

    fun addToQueueNext(track: Track) {
        playerController.addToQueueNext(track)
        _snackbarEvents.tryEmit("Añadida a continuación: ${track.title}")
    }

    fun toggleFavorite(track: Track, currentlyFavorite: Boolean) {
        viewModelScope.launch {
            val result = libraryRepository.toggleFavorite(track, currentlyFavorite)
            result.onSuccess { added ->
                _snackbarEvents.tryEmit(
                    if (added) "Guardada en Favoritos" else "Quitada de Favoritos"
                )
            }.onFailure { err ->
                _snackbarEvents.tryEmit(err.message ?: "Error al actualizar favoritos")
            }
        }
    }

    fun createPlaylist(name: String, description: String) {
        viewModelScope.launch {
            libraryRepository.createPlaylist(name, description)
                .onSuccess { _snackbarEvents.tryEmit("Lista \"$name\" creada") }
                .onFailure { _snackbarEvents.tryEmit(it.message ?: "Error al crear la lista") }
        }
    }

    fun renamePlaylist(playlistId: String, name: String, description: String) {
        viewModelScope.launch {
            libraryRepository.renamePlaylist(playlistId, name, description)
                .onSuccess { _snackbarEvents.tryEmit("Lista actualizada") }
                .onFailure { _snackbarEvents.tryEmit(it.message ?: "Error al actualizar lista") }
        }
    }

    fun deletePlaylist(playlistId: String) {
        viewModelScope.launch {
            libraryRepository.deletePlaylist(playlistId)
                .onSuccess { _snackbarEvents.tryEmit("Lista eliminada") }
                .onFailure { _snackbarEvents.tryEmit(it.message ?: "Error al eliminar lista") }
        }
    }

    fun addTrackToPlaylist(playlistId: String, playlistName: String, track: Track) {
        viewModelScope.launch {
            libraryRepository.addTrackToPlaylist(playlistId, track)
                .onSuccess { _snackbarEvents.tryEmit("Añadida a \"$playlistName\"") }
                .onFailure { _snackbarEvents.tryEmit(it.message ?: "No se pudo añadir a la lista") }
        }
    }

    fun removeTrackFromPlaylist(playlistId: String, videoId: String) {
        viewModelScope.launch {
            libraryRepository.removeTrackFromPlaylist(playlistId, videoId)
                .onSuccess { _snackbarEvents.tryEmit("Canción eliminada de la lista") }
                .onFailure { _snackbarEvents.tryEmit(it.message ?: "No se pudo quitar la canción") }
        }
    }

    fun downloadTrack(track: Track) {
        val quality = userPreferences.value.audioQuality
        downloadManager.downloadTrack(track, quality)
        _snackbarEvents.tryEmit("Descargando \"${track.title}\" para modo offline...")
    }

    fun downloadTracks(tracks: List<Track>, label: String) {
        if (tracks.isEmpty()) return
        val quality = userPreferences.value.audioQuality
        downloadManager.downloadPlaylist(tracks, quality)
        _snackbarEvents.tryEmit("Descargando ${tracks.size} canciones de \"$label\"...")
    }

    fun deleteDownload(videoId: String) {
        viewModelScope.launch {
            downloadManager.deleteDownload(videoId)
            _snackbarEvents.tryEmit("Descarga eliminada del dispositivo")
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsDataStore.setThemeMode(mode) }
    }

    fun setAudioQuality(quality: AudioQuality) {
        viewModelScope.launch { settingsDataStore.setAudioQuality(quality) }
    }

    fun setSkipSilence(enabled: Boolean) {
        viewModelScope.launch { settingsDataStore.setSkipSilence(enabled) }
    }

    override fun onCleared() {
        playerController.onTrackPlayedListener = null
        super.onCleared()
    }

    companion object {
        private const val TAG = "SonoraVM"
        private const val STOP_TIMEOUT_MS = 5000L
    }
}
