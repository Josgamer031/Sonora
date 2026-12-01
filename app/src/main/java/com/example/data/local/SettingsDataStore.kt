package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ui.theme.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.sonoraDataStore: DataStore<Preferences> by preferencesDataStore(name = "sonora_settings")

enum class AudioQuality(val label: String, val maxBitrateKbps: Int) {
    HIGH("Alta (HQ · 256 kbps)", 320),
    BALANCED("Equilibrada (128 kbps)", 160),
    SAVER("Ahorro de datos (64 kbps)", 96)
}

data class UserAudioPreferences(
    val themeMode: ThemeMode = ThemeMode.DARK_OBSIDIAN,
    val audioQuality: AudioQuality = AudioQuality.HIGH,
    val skipSilence: Boolean = false,
    val eqEnabled: Boolean = true,
    val eqPresetName: String = "Normal",
    val eqBandLevelsCsv: String = "0,0,0,0,0",
    val bassBoostStrength: Int = 250,
    val virtualizerStrength: Int = 150,
    val recentSearches: List<String> = emptyList(),
    val youtubeCookie: String = "",
    val youtubeAccountEmail: String = ""
)

class SettingsDataStore(context: Context) {
    private val dataStore = context.applicationContext.sonoraDataStore

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val AUDIO_QUALITY = stringPreferencesKey("audio_quality")
        val SKIP_SILENCE = booleanPreferencesKey("skip_silence")
        val EQ_ENABLED = booleanPreferencesKey("eq_enabled")
        val EQ_PRESET = stringPreferencesKey("eq_preset")
        val EQ_BANDS = stringPreferencesKey("eq_bands")
        val BASS_BOOST = intPreferencesKey("bass_boost")
        val VIRTUALIZER = intPreferencesKey("virtualizer")
        val RECENT_SEARCHES = stringPreferencesKey("recent_searches")
        val YOUTUBE_COOKIE = stringPreferencesKey("youtube_cookie")
        val YOUTUBE_ACCOUNT_EMAIL = stringPreferencesKey("youtube_account_email")
    }

    val preferencesFlow: Flow<UserAudioPreferences> = dataStore.data.map { prefs ->
        val theme = ThemeMode.entries.firstOrNull { it.name == prefs[Keys.THEME_MODE] }
            ?: ThemeMode.DARK_OBSIDIAN
        val quality = AudioQuality.entries.firstOrNull { it.name == prefs[Keys.AUDIO_QUALITY] }
            ?: AudioQuality.HIGH
        val recentRaw = prefs[Keys.RECENT_SEARCHES].orEmpty()
        val recentList = if (recentRaw.isBlank()) emptyList()
        else recentRaw.split("||").filter { it.isNotBlank() }

        UserAudioPreferences(
            themeMode = theme,
            audioQuality = quality,
            skipSilence = prefs[Keys.SKIP_SILENCE] ?: false,
            eqEnabled = prefs[Keys.EQ_ENABLED] ?: true,
            eqPresetName = prefs[Keys.EQ_PRESET] ?: "Normal",
            eqBandLevelsCsv = prefs[Keys.EQ_BANDS] ?: "0,0,0,0,0",
            bassBoostStrength = prefs[Keys.BASS_BOOST] ?: 250,
            virtualizerStrength = prefs[Keys.VIRTUALIZER] ?: 150,
            recentSearches = recentList,
            youtubeCookie = prefs[Keys.YOUTUBE_COOKIE].orEmpty(),
            youtubeAccountEmail = prefs[Keys.YOUTUBE_ACCOUNT_EMAIL].orEmpty()
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setAudioQuality(quality: AudioQuality) {
        dataStore.edit { it[Keys.AUDIO_QUALITY] = quality.name }
    }

    suspend fun setSkipSilence(enabled: Boolean) {
        dataStore.edit { it[Keys.SKIP_SILENCE] = enabled }
    }

    suspend fun saveEqualizerSettings(
        enabled: Boolean,
        presetName: String,
        bandLevelsMb: List<Int>,
        bassBoost: Int,
        virtualizer: Int
    ) {
        dataStore.edit { prefs ->
            prefs[Keys.EQ_ENABLED] = enabled
            prefs[Keys.EQ_PRESET] = presetName
            prefs[Keys.EQ_BANDS] = bandLevelsMb.joinToString(",")
            prefs[Keys.BASS_BOOST] = bassBoost.coerceIn(0, 1000)
            prefs[Keys.VIRTUALIZER] = virtualizer.coerceIn(0, 1000)
        }
    }

    suspend fun addRecentSearch(query: String) {
        val clean = query.trim()
        if (clean.isBlank()) return
        dataStore.edit { prefs ->
            val current = prefs[Keys.RECENT_SEARCHES].orEmpty()
                .split("||")
                .filter { it.isNotBlank() && !it.equals(clean, ignoreCase = true) }
            val updated = (listOf(clean) + current).take(8)
            prefs[Keys.RECENT_SEARCHES] = updated.joinToString("||")
        }
    }

    suspend fun clearRecentSearches() {
        dataStore.edit { it.remove(Keys.RECENT_SEARCHES) }
    }

    suspend fun setYouTubeCookie(cookie: String) {
        setYouTubeSession(cookie = cookie, email = "")
    }

    suspend fun setYouTubeSession(cookie: String, email: String) {
        dataStore.edit { prefs ->
            if (cookie.isBlank()) {
                prefs.remove(Keys.YOUTUBE_COOKIE)
                prefs.remove(Keys.YOUTUBE_ACCOUNT_EMAIL)
            } else {
                prefs[Keys.YOUTUBE_COOKIE] = cookie.trim()
                if (email.isNotBlank()) {
                    prefs[Keys.YOUTUBE_ACCOUNT_EMAIL] = email.trim()
                } else {
                    prefs.remove(Keys.YOUTUBE_ACCOUNT_EMAIL)
                }
            }
        }
    }
}
