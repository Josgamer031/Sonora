package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import coil.compose.AsyncImage
import com.example.R
import com.example.data.local.DownloadStatus
import com.example.data.local.DownloadedTrackEntity
import com.example.data.model.Track
import com.example.data.model.formatDuration
import com.example.data.model.formatDurationMs
import com.example.player.LyricsUiState
import com.example.player.PlaybackUiState
import com.example.ui.components.AnimatedSoundBars

@Composable
fun NowPlayingOverlay(
    playbackState: PlaybackUiState,
    isFavorite: Boolean,
    downloadEntry: DownloadedTrackEntity?,
    onDismiss: () -> Unit,
    onPlayPause: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDownloadClick: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onSelectQueueIndex: (Int) -> Unit,
    onRemoveQueueIndex: (Int) -> Unit = {},
    onClearUpcomingQueue: () -> Unit = {},
    onRetryPlayback: () -> Unit = {},
    onSetSleepTimer: (Int?) -> Unit
) {
    BackHandler(onBack = onDismiss)

    val track = playbackState.currentTrack ?: return
    var activeViewTab by remember { mutableIntStateOf(0) } // 0 = Reproductor, 1 = Letras, 2 = Cola
    var showSleepTimerDialog by remember { mutableStateOf(false) }

    if (showSleepTimerDialog) {
        SleepTimerDialog(
            activeSeconds = playbackState.sleepTimerRemainingSeconds,
            onDismiss = { showSleepTimerDialog = false },
            onSelectMinutes = { mins ->
                onSetSleepTimer(mins)
                showSleepTimerDialog = false
            }
        )
    }

    var sliderOverrideMs by remember(track.videoId) { mutableStateOf<Float?>(null) }
    val totalMs = playbackState.durationMs.coerceAtLeast(1L)
    val sliderValue = sliderOverrideMs ?: playbackState.positionMs.toFloat().coerceIn(0f, totalMs.toFloat())
    var headerDragOffset by remember { mutableFloatStateOf(0f) }

    // Solid opaque base + atmospheric gradient + strict pointer consumption
    // so touches NEVER leak through to the screens underneath.
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                            MaterialTheme.colorScheme.surfaceContainerLow,
                            MaterialTheme.colorScheme.background
                        )
                    )
                )
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            event.changes.forEach { change ->
                                if (!change.isConsumed) {
                                    change.consume()
                                }
                            }
                        }
                    }
                }
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 10.dp)
        ) {
            val isCompactLandscape = maxWidth > maxHeight && maxHeight < 540.dp

            if (isCompactLandscape) {
                Column(modifier = Modifier.fillMaxSize()) {
                    NowPlayingTopBar(
                        isOffline = playbackState.isCurrentTrackOffline,
                        sleepTimerSeconds = playbackState.sleepTimerRemainingSeconds,
                        onDismiss = onDismiss,
                        onOpenSleepTimer = { showSleepTimerDialog = true },
                        modifier = Modifier.pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragEnd = {
                                    if (headerDragOffset > 90f) onDismiss()
                                    headerDragOffset = 0f
                                },
                                onDragCancel = { headerDragOffset = 0f },
                                onVerticalDrag = { _, dragAmount ->
                                    if (dragAmount > 0f) headerDragOffset += dragAmount
                                }
                            )
                        }
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .weight(0.95f)
                                .fillMaxHeight()
                        ) {
                            NowPlayingViewTabs(
                                activeViewTab = activeViewTab,
                                queueCount = playbackState.queue.size,
                                onSelectTab = { activeViewTab = it }
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            ) {
                                NowPlayingCenterStage(
                                    activeViewTab = activeViewTab,
                                    track = track,
                                    playbackState = playbackState,
                                    onSeekTo = onSeekTo,
                                    onSelectQueueIndex = onSelectQueueIndex,
                                    onRemoveQueueIndex = onRemoveQueueIndex,
                                    onClearUpcomingQueue = onClearUpcomingQueue
                                )
                            }
                        }

                        Column(
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .weight(1.05f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState())
                        ) {
                            NowPlayingControlsBlock(
                                track = track,
                                playbackState = playbackState,
                                isFavorite = isFavorite,
                                downloadEntry = downloadEntry,
                                sliderValue = sliderValue,
                                totalMs = totalMs,
                                onSliderChange = { sliderOverrideMs = it },
                                onSliderFinish = {
                                    sliderOverrideMs?.let { onSeekTo(it.toLong()) }
                                    sliderOverrideMs = null
                                },
                                onToggleFavorite = onToggleFavorite,
                                onRetryPlayback = onRetryPlayback,
                                onToggleShuffle = onToggleShuffle,
                                onSkipPrevious = onSkipPrevious,
                                onPlayPause = onPlayPause,
                                onSkipNext = onSkipNext,
                                onCycleRepeat = onCycleRepeat,
                                onOpenEqualizer = onOpenEqualizer,
                                onAddToPlaylist = onAddToPlaylist,
                                onDownloadClick = onDownloadClick
                            )
                        }
                    }
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 560.dp)
                        .align(Alignment.Center)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                detectVerticalDragGestures(
                                    onDragEnd = {
                                        if (headerDragOffset > 90f) onDismiss()
                                        headerDragOffset = 0f
                                    },
                                    onDragCancel = { headerDragOffset = 0f },
                                    onVerticalDrag = { _, dragAmount ->
                                        if (dragAmount > 0f) headerDragOffset += dragAmount
                                    }
                                )
                            }
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(bottom = 6.dp)
                                .width(40.dp)
                                .height(4.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f))
                        )
                        NowPlayingTopBar(
                            isOffline = playbackState.isCurrentTrackOffline,
                            sleepTimerSeconds = playbackState.sleepTimerRemainingSeconds,
                            onDismiss = onDismiss,
                            onOpenSleepTimer = { showSleepTimerDialog = true }
                        )
                    }

                    NowPlayingViewTabs(
                        activeViewTab = activeViewTab,
                        queueCount = playbackState.queue.size,
                        onSelectTab = { activeViewTab = it }
                    )

                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        NowPlayingCenterStage(
                            activeViewTab = activeViewTab,
                            track = track,
                            playbackState = playbackState,
                            onSeekTo = onSeekTo,
                            onSelectQueueIndex = onSelectQueueIndex,
                            onRemoveQueueIndex = onRemoveQueueIndex,
                            onClearUpcomingQueue = onClearUpcomingQueue
                        )
                    }

                    NowPlayingControlsBlock(
                        track = track,
                        playbackState = playbackState,
                        isFavorite = isFavorite,
                        downloadEntry = downloadEntry,
                        sliderValue = sliderValue,
                        totalMs = totalMs,
                        onSliderChange = { sliderOverrideMs = it },
                        onSliderFinish = {
                            sliderOverrideMs?.let { onSeekTo(it.toLong()) }
                            sliderOverrideMs = null
                        },
                        onToggleFavorite = onToggleFavorite,
                        onRetryPlayback = onRetryPlayback,
                        onToggleShuffle = onToggleShuffle,
                        onSkipPrevious = onSkipPrevious,
                        onPlayPause = onPlayPause,
                        onSkipNext = onSkipNext,
                        onCycleRepeat = onCycleRepeat,
                        onOpenEqualizer = onOpenEqualizer,
                        onAddToPlaylist = onAddToPlaylist,
                        onDownloadClick = onDownloadClick
                    )
                }
            }
        }
        }
    }
}

@Composable
private fun NowPlayingTopBar(
    isOffline: Boolean,
    sleepTimerSeconds: Int?,
    onDismiss: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = modifier.fillMaxWidth()
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(48.dp)
        ) {
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("now_playing_collapse_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Cerrar reproductor",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(24.dp)
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Text(
                text = when {
                    sleepTimerSeconds != null -> "APAGADO EN ${sleepTimerSeconds / 60}:%02d".format(sleepTimerSeconds % 60)
                    isOffline -> "MODO OFFLINE · LOCAL"
                    else -> "MÚSICA · SIN ANUNCIOS"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (sleepTimerSeconds != null) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.primary
                },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }

        IconButton(
            onClick = onOpenSleepTimer,
            modifier = Modifier.minimumInteractiveComponentSize()
        ) {
            Icon(
                imageVector = Icons.Rounded.Bedtime,
                contentDescription = "Temporizador de sueño",
                tint = if (sleepTimerSeconds != null) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun NowPlayingViewTabs(
    activeViewTab: Int,
    queueCount: Int,
    onSelectTab: (Int) -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(vertical = 4.dp)
    ) {
        FilterChip(
            selected = activeViewTab == 0,
            onClick = { onSelectTab(0) },
            label = { Text("Reproductor") }
        )
        FilterChip(
            selected = activeViewTab == 1,
            onClick = { onSelectTab(1) },
            leadingIcon = { Icon(Icons.Rounded.Lyrics, null, Modifier.size(16.dp)) },
            label = { Text("Letras") }
        )
        FilterChip(
            selected = activeViewTab == 2,
            onClick = { onSelectTab(2) },
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.QueueMusic, null, Modifier.size(16.dp)) },
            label = { Text("Cola ($queueCount)") }
        )
    }
}

@Composable
private fun NowPlayingCenterStage(
    activeViewTab: Int,
    track: Track,
    playbackState: PlaybackUiState,
    onSeekTo: (Long) -> Unit,
    onSelectQueueIndex: (Int) -> Unit,
    onRemoveQueueIndex: (Int) -> Unit,
    onClearUpcomingQueue: () -> Unit
) {
    when (activeViewTab) {
        0 -> {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth(0.84f)
                    .heightIn(max = 310.dp)
                    .aspectRatio(1f)
                    .shadow(
                        elevation = if (playbackState.isPlaying) 22.dp else 10.dp,
                        shape = RoundedCornerShape(26.dp),
                        ambientColor = MaterialTheme.colorScheme.primary,
                        spotColor = MaterialTheme.colorScheme.primary
                    )
                    .clip(RoundedCornerShape(26.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            ) {
                AsyncImage(
                    model = track.bestThumbnailUrl,
                    contentDescription = track.title,
                    placeholder = painterResource(R.drawable.img_vinyl_placeholder),
                    error = painterResource(R.drawable.img_vinyl_placeholder),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        1 -> {
            LyricsPanel(
                lyricsState = playbackState.lyricsState,
                positionMs = playbackState.positionMs,
                onSeekTo = onSeekTo
            )
        }
        else -> {
            QueuePanel(
                queue = playbackState.queue,
                currentIndex = playbackState.currentIndex,
                isPlaying = playbackState.isPlaying,
                onSelectIndex = onSelectQueueIndex,
                onRemoveIndex = onRemoveQueueIndex,
                onClearUpcoming = onClearUpcomingQueue
            )
        }
    }
}

@Composable
private fun NowPlayingControlsBlock(
    track: Track,
    playbackState: PlaybackUiState,
    isFavorite: Boolean,
    downloadEntry: DownloadedTrackEntity?,
    sliderValue: Float,
    totalMs: Long,
    onSliderChange: (Float) -> Unit,
    onSliderFinish: () -> Unit,
    onToggleFavorite: () -> Unit,
    onRetryPlayback: () -> Unit,
    onToggleShuffle: () -> Unit,
    onSkipPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onCycleRepeat: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onDownloadClick: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        // Track Info + Favorite
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = onToggleFavorite,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                Icon(
                    imageVector = if (isFavorite) Icons.Rounded.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = "Favorito",
                    tint = if (isFavorite) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp)
                )
            }
        }

        if (playbackState.errorMessage != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
            ) {
                Text(
                    text = playbackState.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onRetryPlayback,
                    modifier = Modifier.minimumInteractiveComponentSize()
                ) {
                    Text("Reintentar")
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Seekbar + timestamps
        Slider(
            value = sliderValue,
            onValueChange = onSliderChange,
            onValueChangeFinished = onSliderFinish,
            valueRange = 0f..totalMs.toFloat(),
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = formatDurationMs(sliderValue.toLong()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = formatDurationMs(totalMs),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Transport Controls
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            IconButton(
                onClick = onToggleShuffle,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shuffle,
                    contentDescription = "Aleatorio",
                    tint = if (playbackState.shuffleEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                modifier = Modifier.size(52.dp)
            ) {
                IconButton(
                    onClick = onSkipPrevious,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("now_playing_previous")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipPrevious,
                        contentDescription = "Anterior",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(34.dp)
                    )
                }
            }

            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(68.dp)
                    .testTag("now_playing_play_pause")
            ) {
                IconButton(onClick = onPlayPause, modifier = Modifier.fillMaxSize()) {
                    if (playbackState.isResolvingStream || playbackState.isBuffering) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 3.dp,
                            modifier = Modifier.size(28.dp)
                        )
                    } else {
                        Icon(
                            imageVector = if (playbackState.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (playbackState.isPlaying) "Pausar" else "Reproducir",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                }
            }

            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                modifier = Modifier.size(52.dp)
            ) {
                IconButton(
                    onClick = onSkipNext,
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("now_playing_next")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = "Siguiente",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(34.dp)
                    )
                }
            }

            IconButton(
                onClick = onCycleRepeat,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                Icon(
                    imageVector = if (playbackState.repeatMode == Player.REPEAT_MODE_ONE) {
                        Icons.Rounded.RepeatOne
                    } else {
                        Icons.Rounded.Repeat
                    },
                    contentDescription = "Repetir",
                    tint = if (playbackState.repeatMode != Player.REPEAT_MODE_OFF) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Secondary Action Strip: Equalizer, Save to Playlist, Download Offline
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
            ) {
                PlayerQuickAction(
                    icon = Icons.Rounded.Equalizer,
                    label = "Ecualizador",
                    tint = MaterialTheme.colorScheme.secondary,
                    onClick = onOpenEqualizer,
                    modifier = Modifier.testTag("now_playing_equalizer_button")
                )
                PlayerQuickAction(
                    icon = Icons.AutoMirrored.Rounded.PlaylistAdd,
                    label = "Añadir a lista",
                    tint = MaterialTheme.colorScheme.onSurface,
                    onClick = onAddToPlaylist,
                    modifier = Modifier.testTag("now_playing_add_playlist_button")
                )
                val isDownloaded = downloadEntry?.status == DownloadStatus.COMPLETED.name
                val isDownloading = downloadEntry?.status == DownloadStatus.DOWNLOADING.name
                PlayerQuickAction(
                    icon = if (isDownloaded) Icons.Rounded.DownloadDone else Icons.Outlined.DownloadForOffline,
                    label = when {
                        isDownloaded -> "Offline listo"
                        isDownloading -> "${downloadEntry?.progress ?: 0}%"
                        else -> "Descargar"
                    },
                    tint = if (isDownloaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    onClick = onDownloadClick,
                    modifier = Modifier.testTag("now_playing_download_button")
                )
            }
        }
    }
}

@Composable
private fun PlayerQuickAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp)
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LyricsPanel(
    lyricsState: LyricsUiState,
    positionMs: Long,
    onSeekTo: (Long) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxSize()
    ) {
        when (lyricsState) {
            is LyricsUiState.Idle, is LyricsUiState.Loading -> {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }
            is LyricsUiState.NotFound -> {
                Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                    Text(
                        text = "No se encontró la letra para esta canción.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
            is LyricsUiState.Loaded -> {
                val synced = lyricsState.result.syncedLines
                if (synced.isNotEmpty()) {
                    val activeIdx = synced.indexOfLast { it.timestampMs <= positionMs }.coerceAtLeast(0)
                    val listState = rememberLazyListState()
                    LaunchedEffect(activeIdx) {
                        if (activeIdx in synced.indices) {
                            listState.animateScrollToItem((activeIdx - 2).coerceAtLeast(0))
                        }
                    }
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        itemsIndexed(synced) { idx, line ->
                            val isActive = idx == activeIdx
                            Text(
                                text = line.text,
                                style = if (isActive) {
                                    MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                                } else {
                                    MaterialTheme.typography.bodyLarge
                                },
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSeekTo(line.timestampMs) }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp)
                    ) {
                        Text(
                            text = lyricsState.result.plainLyrics.orEmpty(),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QueuePanel(
    queue: List<Track>,
    currentIndex: Int,
    isPlaying: Boolean,
    onSelectIndex: (Int) -> Unit,
    onRemoveIndex: (Int) -> Unit,
    onClearUpcoming: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (queue.size > 1) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, top = 8.dp)
                ) {
                    Text(
                        text = "${queue.size} canciones en cola",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = onClearUpcoming) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteSweep,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Limpiar cola")
                    }
                }
            }

            LazyColumn(
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                itemsIndexed(queue, key = { idx, t -> "q_${idx}_${t.videoId}" }) { idx, item ->
                    val isCurrent = idx == currentIndex
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isCurrent) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                else Color.Transparent
                            )
                            .clickable { onSelectIndex(idx) }
                            .padding(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(8.dp))
                        ) {
                            AsyncImage(
                                model = item.bestThumbnailUrl,
                                contentDescription = item.title,
                                placeholder = painterResource(R.drawable.img_vinyl_placeholder),
                                error = painterResource(R.drawable.img_vinyl_placeholder),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            if (isCurrent) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f))
                                ) {
                                    AnimatedSoundBars(isAnimating = isPlaying)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = item.artist,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (item.durationSeconds > 0L) {
                            Text(
                                text = formatDuration(item.durationSeconds),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!isCurrent) {
                            IconButton(
                                onClick = { onRemoveIndex(idx) },
                                modifier = Modifier.minimumInteractiveComponentSize()
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Quitar de la cola",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SleepTimerDialog(
    activeSeconds: Int?,
    onDismiss: () -> Unit,
    onSelectMinutes: (Int?) -> Unit
) {
    val options = listOf(15, 30, 45, 60)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Temporizador de sueño") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (activeSeconds != null) {
                    Text(
                        text = "Tiempo restante: ${activeSeconds / 60}m ${activeSeconds % 60}s",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                options.forEach { mins ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectMinutes(mins) }
                    ) {
                        Text(
                            text = "Detener música en $mins minutos",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (activeSeconds != null) {
                TextButton(onClick = { onSelectMinutes(null) }) {
                    Text("Desactivar")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cerrar")
            }
        }
    )
}
