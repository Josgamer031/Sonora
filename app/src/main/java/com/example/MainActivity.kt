package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.model.PlaylistDoc
import com.example.data.model.Track
import com.example.data.repository.LibraryRepository
import com.example.di.SonoraAppContainer
import com.example.ui.auth.AuthScreen
import com.example.ui.auth.signOutUser
import com.example.ui.components.AddToPlaylistBottomSheet
import com.example.ui.components.CreateOrEditPlaylistDialog
import com.example.ui.components.MiniPlayerBar
import com.example.ui.screens.EqualizerBottomSheet
import com.example.ui.screens.ExploreScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.NowPlayingOverlay
import com.example.ui.screens.PlaylistDetailScreen
import com.example.ui.screens.SettingsBottomSheet
import com.example.ui.theme.SonoraTheme
import com.example.ui.theme.ThemeMode
import com.example.ui.viewmodel.SonoraViewModel
import com.example.ui.viewmodel.UiState
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import kotlinx.coroutines.flow.collectLatest

sealed class SonoraNavTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
) {
    data object Home : SonoraNavTab(
        route = "home",
        label = "Inicio",
        selectedIcon = Icons.Rounded.Home,
        unselectedIcon = Icons.Outlined.Home,
        testTag = "nav_home"
    )
    data object Explore : SonoraNavTab(
        route = "explore",
        label = "Explorar",
        selectedIcon = Icons.Rounded.Explore,
        unselectedIcon = Icons.Outlined.Explore,
        testTag = "nav_explore"
    )
    data object Library : SonoraNavTab(
        route = "library",
        label = "Biblioteca",
        selectedIcon = Icons.Rounded.LibraryMusic,
        unselectedIcon = Icons.Outlined.LibraryMusic,
        testTag = "nav_library"
    )
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val container = remember { SonoraAppContainer.getInstance(applicationContext) }
            val prefs by container.settingsDataStore.preferencesFlow.collectAsStateWithLifecycle(
                initialValue = com.example.data.local.UserAudioPreferences()
            )
            SonoraRoot(
                themeMode = prefs.themeMode
            )
        }
    }
}

@Composable
fun SonoraRoot(themeMode: ThemeMode) {
    var currentUser by remember { mutableStateOf<FirebaseUser?>(Firebase.auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose { Firebase.auth.removeAuthStateListener(listener) }
    }

    SonoraTheme(themeMode = themeMode) {
        val user = currentUser
        if (user == null) {
            AuthScreen(
                onAuthSuccess = { currentUser = Firebase.auth.currentUser }
            )
        } else {
            key(user.uid) {
                SonoraAuthenticatedApp(
                    currentUser = user
                )
            }
        }
    }
}

@Composable
fun SonoraAuthenticatedApp(currentUser: FirebaseUser) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val viewModel: SonoraViewModel = viewModel(
        key = currentUser.uid,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY])
                val container = SonoraAppContainer.getInstance(app)
                val repo = LibraryRepository(app)
                SonoraViewModel(
                    currentUserId = currentUser.uid,
                    extractor = container.extractor,
                    libraryRepository = repo,
                    downloadManager = container.downloadManager,
                    settingsDataStore = container.settingsDataStore,
                    playerController = container.playerController,
                    equalizerController = container.equalizerController
                )
            }
        }
    )

    // Request POST_NOTIFICATIONS on Android 13+ for MediaSession playback controls
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = {}
    )
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val homeState by viewModel.homeState.collectAsStateWithLifecycle()
    val selectedMoodId by viewModel.selectedMoodId.collectAsStateWithLifecycle()
    val moodTracksState by viewModel.moodTracksState.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val searchResultsState by viewModel.searchResultsState.collectAsStateWithLifecycle()
    val hasMoreSearchResults by viewModel.hasMoreSearchResults.collectAsStateWithLifecycle()
    val isLoadingMoreSearch by viewModel.isLoadingMoreSearch.collectAsStateWithLifecycle()
    val userPrefs by viewModel.userPreferences.collectAsStateWithLifecycle()
    val playlistsState by viewModel.playlistsState.collectAsStateWithLifecycle()
    val favoritesState by viewModel.favoritesState.collectAsStateWithLifecycle()
    val historyState by viewModel.historyState.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val activePlaylistTracksState by viewModel.activePlaylistTracksState.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val equalizerState by viewModel.equalizerState.collectAsStateWithLifecycle()

    val favoriteDocs = (favoritesState as? UiState.Success)?.data.orEmpty()
    val favoriteVideoIds = remember(favoriteDocs) { favoriteDocs.map { it.videoId }.toSet() }
    val historyDocs = (historyState as? UiState.Success)?.data.orEmpty()
    val playlistDocs = (playlistsState as? UiState.Success)?.data.orEmpty()
    val downloadsMap = remember(downloads) { downloads.associateBy { it.videoId } }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        viewModel.snackbarEvents.collectLatest { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: SonoraNavTab.Home.route

    var selectedPlaylist by remember { mutableStateOf<PlaylistDoc?>(null) }
    var showNowPlaying by remember { mutableStateOf(false) }
    var showEqualizer by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var trackToSaveToPlaylist by remember { mutableStateOf<Track?>(null) }
    var showQuickCreatePlaylist by remember { mutableStateOf(false) }

    LaunchedEffect(playbackState.errorMessage, showNowPlaying) {
        val msg = playbackState.errorMessage
        if (!showNowPlaying && msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.playerController.clearError()
        }
    }

    if (selectedPlaylist != null) {
        BackHandler {
            selectedPlaylist = null
            viewModel.openPlaylist(null)
        }
    }

    val navTabs = listOf(SonoraNavTab.Home, SonoraNavTab.Explore, SonoraNavTab.Library)
    val miniPlayerVisible = playbackState.currentTrack != null && !showNowPlaying
    val bottomMiniPlayerSpacer = if (miniPlayerVisible) 84.dp else 0.dp

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isWideScreen = maxWidth >= 600.dp

        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                if (!isWideScreen && !showNowPlaying) {
                    Column(modifier = Modifier.navigationBarsPadding()) {
                        if (miniPlayerVisible) {
                            val currentTrack = playbackState.currentTrack!!
                            MiniPlayerBar(
                                playbackState = playbackState,
                                isFavorite = currentTrack.videoId in favoriteVideoIds,
                                onBarClick = { showNowPlaying = true },
                                onPlayPauseClick = { viewModel.playerController.togglePlayPause() },
                                onSkipNextClick = { viewModel.playerController.skipNext() },
                                onToggleFavorite = {
                                    viewModel.toggleFavorite(
                                        currentTrack,
                                        currentTrack.videoId in favoriteVideoIds
                                    )
                                }
                            )
                        }
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            windowInsets = WindowInsets(0, 0, 0, 0)
                        ) {
                            navTabs.forEach { tab ->
                                val selected = currentRoute == tab.route
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = {
                                        selectedPlaylist = null
                                        viewModel.openPlaylist(null)
                                        navController.navigate(tab.route) {
                                            popUpTo(SonoraNavTab.Home.route) { saveState = true }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(tab.label) },
                                    modifier = Modifier.testTag(tab.testTag)
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(innerPadding)
            ) {
                if (isWideScreen && !showNowPlaying) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        navTabs.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = {
                                    selectedPlaylist = null
                                    viewModel.openPlaylist(null)
                                    navController.navigate(tab.route) {
                                        popUpTo(SonoraNavTab.Home.route) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = tab.label
                                    )
                                },
                                label = { Text(tab.label) },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    val activePl = selectedPlaylist
                    if (activePl != null) {
                        val latestPl = playlistDocs.firstOrNull { it.id == activePl.id } ?: activePl
                        PlaylistDetailScreen(
                            playlist = latestPl,
                            tracksState = activePlaylistTracksState,
                            favoriteVideoIds = favoriteVideoIds,
                            downloadsMap = downloadsMap,
                            playbackState = playbackState,
                            onBack = {
                                selectedPlaylist = null
                                viewModel.openPlaylist(null)
                            },
                            onRenamePlaylist = { name, desc ->
                                viewModel.renamePlaylist(latestPl.id, name, desc)
                            },
                            onDeletePlaylist = {
                                viewModel.deletePlaylist(latestPl.id)
                                selectedPlaylist = null
                                viewModel.openPlaylist(null)
                            },
                            onDownloadAll = { tracks ->
                                viewModel.downloadTracks(tracks, latestPl.name)
                            },
                            onPlayTrack = { track, queue -> viewModel.playTrack(track, queue) },
                            onToggleFavorite = { track ->
                                viewModel.toggleFavorite(track, track.videoId in favoriteVideoIds)
                            },
                            onAddToPlaylist = { track -> trackToSaveToPlaylist = track },
                            onAddToQueueNext = { track -> viewModel.addToQueueNext(track) },
                            onDownloadTrack = { track -> viewModel.downloadTrack(track) },
                            onDeleteDownload = { videoId -> viewModel.deleteDownload(videoId) },
                            onRemoveFromPlaylist = { videoId ->
                                viewModel.removeTrackFromPlaylist(latestPl.id, videoId)
                            },
                            bottomContentPadding = if (isWideScreen) bottomMiniPlayerSpacer else 0.dp
                        )
                    } else {
                        NavHost(
                            navController = navController,
                            startDestination = SonoraNavTab.Home.route
                        ) {
                            composable(SonoraNavTab.Home.route) {
                                HomeScreen(
                                    userName = currentUser.displayName,
                                    homeState = homeState,
                                    selectedMoodId = selectedMoodId,
                                    moodGenres = viewModel.moodGenres,
                                    moodTracksState = moodTracksState,
                                    historyTracks = historyDocs,
                                    favoriteVideoIds = favoriteVideoIds,
                                    downloadsMap = downloadsMap,
                                    playbackState = playbackState,
                                    onSelectMood = viewModel::selectMood,
                                    onRetryHome = viewModel::loadHomeSections,
                                    onPlayTrack = viewModel::playTrack,
                                    onToggleFavorite = { track ->
                                        viewModel.toggleFavorite(track, track.videoId in favoriteVideoIds)
                                    },
                                    onAddToPlaylist = { track -> trackToSaveToPlaylist = track },
                                    onAddToQueueNext = viewModel::addToQueueNext,
                                    onDownloadTrack = viewModel::downloadTrack,
                                    onDeleteDownload = viewModel::deleteDownload,
                                    onOpenEqualizer = { showEqualizer = true },
                                    onOpenSettings = { showSettings = true },
                                    bottomContentPadding = if (isWideScreen) bottomMiniPlayerSpacer else 0.dp
                                )
                            }
                            composable(SonoraNavTab.Explore.route) {
                                ExploreScreen(
                                    searchQuery = searchQuery,
                                    searchResultsState = searchResultsState,
                                    recentSearches = userPrefs.recentSearches,
                                    moodGenres = viewModel.moodGenres,
                                    favoriteVideoIds = favoriteVideoIds,
                                    downloadsMap = downloadsMap,
                                    playbackState = playbackState,
                                    onQueryChange = viewModel::onSearchQueryChange,
                                    onSubmitSearch = viewModel::submitSearch,
                                    onClearRecentSearches = viewModel::clearRecentSearches,
                                    onPlayTrack = viewModel::playTrack,
                                    onToggleFavorite = { track ->
                                        viewModel.toggleFavorite(track, track.videoId in favoriteVideoIds)
                                    },
                                    onAddToPlaylist = { track -> trackToSaveToPlaylist = track },
                                    onAddToQueueNext = viewModel::addToQueueNext,
                                    onDownloadTrack = viewModel::downloadTrack,
                                    onDeleteDownload = viewModel::deleteDownload,
                                    hasMoreResults = hasMoreSearchResults,
                                    isLoadingMore = isLoadingMoreSearch,
                                    onLoadMore = viewModel::loadMoreSearchResults,
                                    bottomContentPadding = if (isWideScreen) bottomMiniPlayerSpacer else 0.dp
                                )
                            }
                            composable(SonoraNavTab.Library.route) {
                                LibraryScreen(
                                    playlistsState = playlistsState,
                                    favoritesState = favoritesState,
                                    downloads = downloads,
                                    historyState = historyState,
                                    favoriteVideoIds = favoriteVideoIds,
                                    downloadsMap = downloadsMap,
                                    playbackState = playbackState,
                                    onCreatePlaylist = viewModel::createPlaylist,
                                    onOpenPlaylist = { playlist ->
                                        selectedPlaylist = playlist
                                        viewModel.openPlaylist(playlist.id)
                                    },
                                    onPlayTrack = viewModel::playTrack,
                                    onToggleFavorite = { track ->
                                        viewModel.toggleFavorite(track, track.videoId in favoriteVideoIds)
                                    },
                                    onAddToPlaylist = { track -> trackToSaveToPlaylist = track },
                                    onAddToQueueNext = viewModel::addToQueueNext,
                                    onDownloadTrack = viewModel::downloadTrack,
                                    onDeleteDownload = viewModel::deleteDownload,
                                    bottomContentPadding = if (isWideScreen) bottomMiniPlayerSpacer else 0.dp
                                )
                            }
                        }
                    }

                    if (isWideScreen && miniPlayerVisible) {
                        val currentTrack = playbackState.currentTrack!!
                        MiniPlayerBar(
                            playbackState = playbackState,
                            isFavorite = currentTrack.videoId in favoriteVideoIds,
                            onBarClick = { showNowPlaying = true },
                            onPlayPauseClick = { viewModel.playerController.togglePlayPause() },
                            onSkipNextClick = { viewModel.playerController.skipNext() },
                            onToggleFavorite = {
                                viewModel.toggleFavorite(
                                    currentTrack,
                                    currentTrack.videoId in favoriteVideoIds
                                )
                            },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                        )
                    }
                }
            }
        }

        // Full-Screen Now Playing Overlay
        AnimatedVisibility(
            visible = showNowPlaying && playbackState.currentTrack != null,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut()
        ) {
            val currentTrack = playbackState.currentTrack
            if (currentTrack != null) {
                NowPlayingOverlay(
                    playbackState = playbackState,
                    isFavorite = currentTrack.videoId in favoriteVideoIds,
                    downloadEntry = downloadsMap[currentTrack.videoId],
                    onDismiss = { showNowPlaying = false },
                    onPlayPause = { viewModel.playerController.togglePlayPause() },
                    onSeekTo = { pos -> viewModel.playerController.seekTo(pos) },
                    onSkipNext = { viewModel.playerController.skipNext() },
                    onSkipPrevious = { viewModel.playerController.skipPrevious() },
                    onToggleShuffle = { viewModel.playerController.toggleShuffle() },
                    onCycleRepeat = { viewModel.playerController.cycleRepeatMode() },
                    onToggleFavorite = {
                        viewModel.toggleFavorite(
                            currentTrack,
                            currentTrack.videoId in favoriteVideoIds
                        )
                    },
                    onDownloadClick = { viewModel.downloadTrack(currentTrack) },
                    onAddToPlaylist = { trackToSaveToPlaylist = currentTrack },
                    onOpenEqualizer = { showEqualizer = true },
                    onSelectQueueIndex = { idx -> viewModel.playerController.playIndex(idx) },
                    onRemoveQueueIndex = { idx -> viewModel.playerController.removeFromQueue(idx) },
                    onClearUpcomingQueue = { viewModel.playerController.clearUpcomingQueue() },
                    onRetryPlayback = { viewModel.playTrack(currentTrack, playbackState.queue) },
                    onSetSleepTimer = { mins -> viewModel.playerController.setSleepTimer(mins) }
                )
            }
        }
    }

    if (showEqualizer) {
        EqualizerBottomSheet(
            state = equalizerState,
            onDismiss = { showEqualizer = false },
            onToggleEnabled = viewModel.equalizerController::setEnabled,
            onSelectPreset = viewModel.equalizerController::selectPreset,
            onBandLevelChange = viewModel.equalizerController::setBandLevel,
            onBassBoostChange = viewModel.equalizerController::setBassBoost,
            onVirtualizerChange = viewModel.equalizerController::setVirtualizer
        )
    }

    if (showSettings) {
        SettingsBottomSheet(
            userEmail = currentUser.email,
            userName = currentUser.displayName,
            preferences = userPrefs,
            onDismiss = { showSettings = false },
            onSelectTheme = viewModel::setThemeMode,
            onSelectQuality = viewModel::setAudioQuality,
            onToggleSkipSilence = viewModel::setSkipSilence,
            onSignOutClick = {
                showSettings = false
                viewModel.playerController.release()
                signOutUser(
                    credentialManager = credentialManager,
                    scope = scope
                )
            }
        )
    }

    val pendingTrack = trackToSaveToPlaylist
    if (pendingTrack != null) {
        AddToPlaylistBottomSheet(
            track = pendingTrack,
            playlists = playlistDocs,
            onDismiss = { trackToSaveToPlaylist = null },
            onSelectPlaylist = { playlist ->
                viewModel.addTrackToPlaylist(playlist.id, playlist.name, pendingTrack)
                trackToSaveToPlaylist = null
            },
            onCreateNewPlaylistClick = {
                showQuickCreatePlaylist = true
            }
        )
    }

    if (showQuickCreatePlaylist) {
        CreateOrEditPlaylistDialog(
            onDismiss = { showQuickCreatePlaylist = false },
            onConfirm = { name, desc ->
                viewModel.createPlaylist(name, desc)
                showQuickCreatePlaylist = false
            }
        )
    }
}
