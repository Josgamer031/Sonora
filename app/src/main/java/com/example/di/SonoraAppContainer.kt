package com.example.di

import android.content.Context
import com.example.data.local.SettingsDataStore
import com.example.data.local.SonoraDatabase
import com.example.data.remote.YouTubeMusicExtractor
import com.example.data.repository.LibraryRepository
import com.example.data.repository.OfflineDownloadManager
import com.example.player.AudioEqualizerController
import com.example.player.PlayerController

class SonoraAppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsDataStore: SettingsDataStore by lazy {
        SettingsDataStore(appContext)
    }

    val extractor: YouTubeMusicExtractor by lazy {
        YouTubeMusicExtractor(
            context = appContext,
            settingsDataStore = settingsDataStore
        )
    }

    val database: SonoraDatabase by lazy {
        SonoraDatabase.getInstance(appContext)
    }

    val equalizerController: AudioEqualizerController by lazy {
        AudioEqualizerController(settingsDataStore)
    }

    val downloadManager: OfflineDownloadManager by lazy {
        OfflineDownloadManager(
            context = appContext,
            dao = database.downloadedTrackDao(),
            extractor = extractor
        )
    }

    val libraryRepository: LibraryRepository by lazy {
        LibraryRepository(appContext)
    }

    val playerController: PlayerController by lazy {
        PlayerController(
            context = appContext,
            extractor = extractor,
            downloadManager = downloadManager,
            settingsDataStore = settingsDataStore,
            equalizerController = equalizerController
        )
    }

    companion object {
        @Volatile
        private var INSTANCE: SonoraAppContainer? = null

        fun getInstance(context: Context): SonoraAppContainer {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SonoraAppContainer(context).also { INSTANCE = it }
            }
        }
    }
}
