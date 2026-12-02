package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.local.DownloadStatus
import com.example.data.local.DownloadedTrackEntity
import com.example.data.model.FavoriteTrackDoc
import com.example.data.model.HistoryTrackDoc
import com.example.data.model.PlaylistDoc
import com.example.data.model.PlaylistTrackDoc
import com.example.data.model.Track
import com.example.player.PlaybackUiState
import com.example.ui.components.CreateOrEditPlaylistDialog
import com.example.ui.components.TrackRowItem
import com.example.ui.viewmodel.UiState

@Composable
fun LibraryScreen(
    playlistsState: UiState<List<PlaylistDoc>>,
    favoritesState: UiState<List<FavoriteTrackDoc>>,
    downloads: List<DownloadedTrackEntity>,
    historyState: UiState<List<HistoryTrackDoc>>,
    favoriteVideoIds: Set<String>,
    downloadsMap: Map<String, DownloadedTrackEntity>,
    playbackState: PlaybackUiState,
    onCreatePlaylist: (String, String) -> Unit,
    onOpenPlaylist: (PlaylistDoc) -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onAddToPlaylist: (Track) -> Unit,
    onAddToQueueNext: (Track) -> Unit,
    onDownloadTrack: (Track) -> Unit,
    onDeleteDownload: (String) -> Unit,
    bottomContentPadding: Dp
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var showCreateDialog by remember { mutableStateOf(false) }

    val tabs = listOf("Listas", "Favoritos", "Descargas", "Historial")

    if (showCreateDialog) {
        CreateOrEditPlaylistDialog(
            onDismiss = { showCreateDialog = false },
            onConfirm = { name, desc ->
                onCreatePlaylist(name, desc)
                showCreateDialog = false
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Text(
                text = "Tu Biblioteca",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )

            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable { showCreateDialog = true }
                    .testTag("create_playlist_button")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Nueva lista",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                }
            }
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(bottom = 10.dp)
        ) {
            items(tabs.size) { index ->
                FilterChip(
                    selected = selectedTab == index,
                    onClick = { selectedTab = index },
                    label = { Text(tabs[index]) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                    )
                )
            }
        }

        when (selectedTab) {
            0 -> PlaylistsTabContent(
                playlistsState = playlistsState,
                onOpenPlaylist = onOpenPlaylist,
                onCreateClick = { showCreateDialog = true },
                bottomContentPadding = bottomContentPadding
            )
            1 -> FavoritesTabContent(
                favoritesState = favoritesState,
                downloadsMap = downloadsMap,
                playbackState = playbackState,
                onPlayTrack = onPlayTrack,
                onToggleFavorite = onToggleFavorite,
                onAddToPlaylist = onAddToPlaylist,
                onAddToQueueNext = onAddToQueueNext,
                onDownloadTrack = onDownloadTrack,
                onDeleteDownload = onDeleteDownload,
                bottomContentPadding = bottomContentPadding
            )
            2 -> DownloadsTabContent(
                downloads = downloads,
                favoriteVideoIds = favoriteVideoIds,
                downloadsMap = downloadsMap,
                playbackState = playbackState,
                onPlayTrack = onPlayTrack,
                onToggleFavorite = onToggleFavorite,
                onAddToPlaylist = onAddToPlaylist,
                onAddToQueueNext = onAddToQueueNext,
                onDownloadTrack = onDownloadTrack,
                onDeleteDownload = onDeleteDownload,
                bottomContentPadding = bottomContentPadding
            )
            else -> HistoryTabContent(
                historyState = historyState,
                favoriteVideoIds = favoriteVideoIds,
                downloadsMap = downloadsMap,
                playbackState = playbackState,
                onPlayTrack = onPlayTrack,
                onToggleFavorite = onToggleFavorite,
                onAddToPlaylist = onAddToPlaylist,
                onAddToQueueNext = onAddToQueueNext,
                onDownloadTrack = onDownloadTrack,
                onDeleteDownload = onDeleteDownload,
                bottomContentPadding = bottomContentPadding
            )
        }
    }
}

@Composable
private fun PlaylistsTabContent(
    playlistsState: UiState<List<PlaylistDoc>>,
    onOpenPlaylist: (PlaylistDoc) -> Unit,
    onCreateClick: () -> Unit,
    bottomContentPadding: Dp
) {
    when (playlistsState) {
        is UiState.Loading -> Box(Modifier.fillMaxSize(), Alignment.Center) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        }
        is UiState.Error -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
            Text(playlistsState.message, color = MaterialTheme.colorScheme.error)
        }
        is UiState.Success -> {
            val playlists = playlistsState.data
            if (playlists.isEmpty()) {
                EmptyLibraryPlaceholder(
                    icon = Icons.Rounded.LibraryMusic,
                    title = "Crea tu primera lista personalizada",
                    subtitle = "Organiza tus canciones favoritas de YouTube sin anuncios y sincronízalas en la nube.",
                    actionLabel = "Crear lista",
                    onAction = onCreateClick
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 4.dp,
                        bottom = bottomContentPadding + 16.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(playlists, key = { it.id }) { playlist ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenPlaylist(playlist) }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(12.dp)
                            ) {
                                AsyncImage(
                                    model = playlist.coverUrl.ifBlank { null },
                                    contentDescription = playlist.name,
                                    placeholder = painterResource(R.drawable.img_vinyl_placeholder),
                                    error = painterResource(R.drawable.img_vinyl_placeholder),
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                )
                                Spacer(modifier = Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = playlist.name,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (playlist.description.isNotBlank()) {
                                        Text(
                                            text = playlist.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "${playlist.trackCount} canciones",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FavoritesTabContent(
    favoritesState: UiState<List<FavoriteTrackDoc>>,
    downloadsMap: Map<String, DownloadedTrackEntity>,
    playbackState: PlaybackUiState,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onAddToPlaylist: (Track) -> Unit,
    onAddToQueueNext: (Track) -> Unit,
    onDownloadTrack: (Track) -> Unit,
    onDeleteDownload: (String) -> Unit,
    bottomContentPadding: Dp
) {
    when (favoritesState) {
        is UiState.Loading -> Box(Modifier.fillMaxSize(), Alignment.Center) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        }
        is UiState.Error -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
            Text(favoritesState.message, color = MaterialTheme.colorScheme.error)
        }
        is UiState.Success -> {
            val tracks = favoritesState.data.map { it.toTrack() }
            if (tracks.isEmpty()) {
                EmptyLibraryPlaceholder(
                    icon = Icons.Rounded.Favorite,
                    title = "Tus canciones favoritas",
                    subtitle = "Toca el corazón en cualquier canción para guardarla aquí y reproducirla al instante."
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = 8.dp,
                        end = 8.dp,
                        bottom = bottomContentPadding + 16.dp
                    ),
                    modifier = Modifier.fillMaxSize()
                ) {
                    item(key = "fav_controls") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Button(
                                onClick = { onPlayTrack(tracks.first(), tracks) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Reproducir (${tracks.size})")
                            }
                            OutlinedButton(
                                onClick = {
                                    val shuffled = tracks.shuffled()
                                    onPlayTrack(shuffled.first(), shuffled)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Aleatorio")
                            }
                        }
                    }
                    items(tracks, key = { "fav_${it.videoId}" }) { track ->
                        TrackRowItem(
                            track = track,
                            isCurrentTrack = playbackState.currentTrack?.videoId == track.videoId,
                            isPlaying = playbackState.isPlaying,
                            isFavorite = true,
                            downloadEntry = downloadsMap[track.videoId],
                            onPlayClick = { onPlayTrack(track, tracks) },
                            onToggleFavorite = { onToggleFavorite(track) },
                            onAddToPlaylist = { onAddToPlaylist(track) },
                            onAddToQueueNext = { onAddToQueueNext(track) },
                            onDownloadClick = { onDownloadTrack(track) },
                            onDeleteDownloadClick = { onDeleteDownload(track.videoId) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadsTabContent(
    downloads: List<DownloadedTrackEntity>,
    favoriteVideoIds: Set<String>,
    downloadsMap: Map<String, DownloadedTrackEntity>,
    playbackState: PlaybackUiState,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onAddToPlaylist: (Track) -> Unit,
    onAddToQueueNext: (Track) -> Unit,
    onDownloadTrack: (Track) -> Unit,
    onDeleteDownload: (String) -> Unit,
    bottomContentPadding: Dp
) {
    if (downloads.isEmpty()) {
        EmptyLibraryPlaceholder(
            icon = Icons.Rounded.OfflinePin,
            title = "Sin descargas todavía",
            subtitle = "Descarga canciones o listas completas para escucharlas sin conexión a internet."
        )
        return
    }

    val completedTracks = downloads
        .filter { it.status == DownloadStatus.COMPLETED.name }
        .map { it.toTrack() }
    val failedDownloads = downloads.filter { it.status == DownloadStatus.FAILED.name }
    val totalMb = downloads.sumOf { it.fileSizeBytes } / (1024.0 * 1024.0)

    LazyColumn(
        contentPadding = PaddingValues(
            start = 8.dp,
            end = 8.dp,
            bottom = bottomContentPadding + 16.dp
        ),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${completedTracks.size} pistas disponibles sin conexión",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = String.format("Espacio usado: %.1f MB", totalMb),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (completedTracks.isNotEmpty()) {
                            Button(onClick = { onPlayTrack(completedTracks.first(), completedTracks) }) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Reproducir")
                            }
                        }
                    }
                    if (failedDownloads.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                failedDownloads.forEach { onDownloadTrack(it.toTrack()) }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Reintentar ${failedDownloads.size} descargas fallidas")
                        }
                    }
                }
            }
        }

        items(downloads, key = { "dl_${it.videoId}" }) { item ->
            val track = item.toTrack()
            TrackRowItem(
                track = track,
                isCurrentTrack = playbackState.currentTrack?.videoId == track.videoId,
                isPlaying = playbackState.isPlaying,
                isFavorite = track.videoId in favoriteVideoIds,
                downloadEntry = downloadsMap[track.videoId],
                onPlayClick = {
                    val queue = completedTracks.ifEmpty { listOf(track) }
                    onPlayTrack(track, queue)
                },
                onToggleFavorite = { onToggleFavorite(track) },
                onAddToPlaylist = { onAddToPlaylist(track) },
                onAddToQueueNext = { onAddToQueueNext(track) },
                onDownloadClick = { onDownloadTrack(track) },
                onDeleteDownloadClick = { onDeleteDownload(track.videoId) }
            )
        }
    }
}

@Composable
private fun HistoryTabContent(
    historyState: UiState<List<HistoryTrackDoc>>,
    favoriteVideoIds: Set<String>,
    downloadsMap: Map<String, DownloadedTrackEntity>,
    playbackState: PlaybackUiState,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onAddToPlaylist: (Track) -> Unit,
    onAddToQueueNext: (Track) -> Unit,
    onDownloadTrack: (Track) -> Unit,
    onDeleteDownload: (String) -> Unit,
    bottomContentPadding: Dp
) {
    when (historyState) {
        is UiState.Loading -> Box(Modifier.fillMaxSize(), Alignment.Center) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        }
        is UiState.Error -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
            Text(historyState.message, color = MaterialTheme.colorScheme.error)
        }
        is UiState.Success -> {
            val tracks = historyState.data.map { it.toTrack() }
            if (tracks.isEmpty()) {
                EmptyLibraryPlaceholder(
                    icon = Icons.Rounded.History,
                    title = "Historial vacío",
                    subtitle = "Aquí aparecerán automáticamente las canciones que reproduzcas."
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = 8.dp,
                        end = 8.dp,
                        bottom = bottomContentPadding + 16.dp
                    ),
                    modifier = Modifier.fillMaxSize()
                ) {
                    item(key = "history_controls") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Button(
                                onClick = { onPlayTrack(tracks.first(), tracks) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Reproducir (${tracks.size})")
                            }
                            OutlinedButton(
                                onClick = {
                                    val shuffled = tracks.shuffled()
                                    onPlayTrack(shuffled.first(), shuffled)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Aleatorio")
                            }
                        }
                    }
                    items(tracks, key = { "hist_${it.videoId}" }) { track ->
                        TrackRowItem(
                            track = track,
                            isCurrentTrack = playbackState.currentTrack?.videoId == track.videoId,
                            isPlaying = playbackState.isPlaying,
                            isFavorite = track.videoId in favoriteVideoIds,
                            downloadEntry = downloadsMap[track.videoId],
                            onPlayClick = { onPlayTrack(track, tracks) },
                            onToggleFavorite = { onToggleFavorite(track) },
                            onAddToPlaylist = { onAddToPlaylist(track) },
                            onAddToQueueNext = { onAddToQueueNext(track) },
                            onDownloadClick = { onDownloadTrack(track) },
                            onDeleteDownloadClick = { onDeleteDownload(track.videoId) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun PlaylistDetailScreen(
    playlist: PlaylistDoc,
    tracksState: UiState<List<PlaylistTrackDoc>>,
    favoriteVideoIds: Set<String>,
    downloadsMap: Map<String, DownloadedTrackEntity>,
    playbackState: PlaybackUiState,
    onBack: () -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: () -> Unit,
    onDownloadAll: (List<Track>) -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onToggleFavorite: (Track) -> Unit,
    onAddToPlaylist: (Track) -> Unit,
    onAddToQueueNext: (Track) -> Unit,
    onDownloadTrack: (Track) -> Unit,
    onDeleteDownload: (String) -> Unit,
    onRemoveFromPlaylist: (String) -> Unit,
    bottomContentPadding: Dp
) {
    var menuOpen by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("¿Eliminar lista?") },
            text = {
                Text("Se eliminará \"${playlist.name}\" de tu biblioteca. Esta acción no se puede deshacer.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        onDeletePlaylist()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text("Eliminar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    if (showEditDialog) {
        CreateOrEditPlaylistDialog(
            initialName = playlist.name,
            initialDescription = playlist.description,
            isEditing = true,
            onDismiss = { showEditDialog = false },
            onConfirm = { newName, newDesc ->
                onRenamePlaylist(newName, newDesc)
                showEditDialog = false
            }
        )
    }

    val tracks = (tracksState as? UiState.Success)?.data?.map { it.toTrack() }.orEmpty()

    LazyColumn(
        contentPadding = PaddingValues(bottom = bottomContentPadding + 16.dp),
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.minimumInteractiveComponentSize()
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Volver"
                    )
                }
                Box {
                    IconButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "Opciones de lista")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Editar nombre y descripción") },
                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                showEditDialog = true
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Eliminar lista") },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                showDeleteConfirm = true
                            }
                        )
                    }
                }
            }
        }

        item {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 8.dp)
            ) {
                AsyncImage(
                    model = playlist.coverUrl.ifBlank { tracks.firstOrNull()?.bestThumbnailUrl },
                    contentDescription = playlist.name,
                    placeholder = painterResource(R.drawable.img_vinyl_placeholder),
                    error = painterResource(R.drawable.img_vinyl_placeholder),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(168.dp)
                        .clip(RoundedCornerShape(20.dp))
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                if (playlist.description.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = playlist.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "${tracks.size} canciones",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Button(
                        onClick = {
                            if (tracks.isNotEmpty()) onPlayTrack(tracks.first(), tracks)
                        },
                        enabled = tracks.isNotEmpty(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Reproducir")
                    }
                    OutlinedButton(
                        onClick = {
                            if (tracks.isNotEmpty()) {
                                val shuffled = tracks.shuffled()
                                onPlayTrack(shuffled.first(), shuffled)
                            }
                        },
                        enabled = tracks.isNotEmpty(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Aleatorio")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                OutlinedButton(
                    onClick = { onDownloadAll(tracks) },
                    enabled = tracks.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.DownloadForOffline, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Descargar toda la lista para modo offline")
                }
            }
        }

        when (tracksState) {
            is UiState.Loading -> item {
                Box(Modifier.fillMaxWidth().padding(32.dp), Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }
            is UiState.Error -> item {
                Text(
                    text = tracksState.message,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(20.dp)
                )
            }
            is UiState.Success -> {
                if (tracks.isEmpty()) {
                    item {
                        Text(
                            text = "Esta lista está vacía. Busca canciones en Explorar y añádelas aquí.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(24.dp)
                        )
                    }
                } else {
                    items(tracks, key = { "pl_${playlist.id}_${it.videoId}" }) { track ->
                        TrackRowItem(
                            track = track,
                            isCurrentTrack = playbackState.currentTrack?.videoId == track.videoId,
                            isPlaying = playbackState.isPlaying,
                            isFavorite = track.videoId in favoriteVideoIds,
                            downloadEntry = downloadsMap[track.videoId],
                            onPlayClick = { onPlayTrack(track, tracks) },
                            onToggleFavorite = { onToggleFavorite(track) },
                            onAddToPlaylist = { onAddToPlaylist(track) },
                            onAddToQueueNext = { onAddToQueueNext(track) },
                            onDownloadClick = { onDownloadTrack(track) },
                            onDeleteDownloadClick = { onDeleteDownload(track.videoId) },
                            onRemoveFromPlaylistClick = { onRemoveFromPlaylist(track.videoId) },
                            modifier = Modifier.padding(horizontal = 8.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyLibraryPlaceholder(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.size(72.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(34.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            if (actionLabel != null && onAction != null) {
                Spacer(modifier = Modifier.height(16.dp))
                Button(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}
