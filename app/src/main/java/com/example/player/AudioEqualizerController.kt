package com.example.player

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.util.Log
import com.example.data.local.SettingsDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EqPresetProfile(
    val name: String,
    val levelsMb: List<Int>,
    val bassBoost: Int,
    val virtualizer: Int
)

data class EqualizerState(
    val isHardwareSupported: Boolean = true,
    val isEnabled: Boolean = true,
    val selectedPreset: String = "Normal",
    val bandFreqLabels: List<String> = listOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz"),
    val bandLevelsMb: List<Int> = listOf(0, 0, 0, 0, 0),
    val minLevelMb: Int = -1500,
    val maxLevelMb: Int = 1500,
    val bassBoostStrength: Int = 250,
    val virtualizerStrength: Int = 150,
    val presets: List<EqPresetProfile> = DEFAULT_PRESETS
) {
    companion object {
        val DEFAULT_PRESETS = listOf(
            EqPresetProfile("Normal", listOf(0, 0, 0, 0, 0), 150, 100),
            EqPresetProfile("Refuerzo de Graves", listOf(750, 450, 50, 0, 100), 750, 200),
            EqPresetProfile("Pop", listOf(-100, 350, 550, 350, -100), 300, 250),
            EqPresetProfile("Rock", listOf(550, 300, -150, 350, 600), 450, 300),
            EqPresetProfile("Electrónica", listOf(650, 350, 0, 400, 650), 650, 450),
            EqPresetProfile("Hip-Hop", listOf(700, 450, -100, 200, 350), 700, 250),
            EqPresetProfile("Acústica", listOf(300, 150, 250, 450, 300), 150, 350),
            EqPresetProfile("Clásica", listOf(350, 150, -100, 250, 400), 100, 400)
        )
    }
}

class AudioEqualizerController(
    private val settingsDataStore: SettingsDataStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var currentSessionId: Int = 0

    private val _state = MutableStateFlow(EqualizerState())
    val state: StateFlow<EqualizerState> = _state.asStateFlow()

    init {
        scope.launch {
            val prefs = settingsDataStore.preferencesFlow.first()
            val parsedBands = prefs.eqBandLevelsCsv
                .split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .takeIf { it.size == 5 }
                ?: listOf(0, 0, 0, 0, 0)

            _state.update {
                it.copy(
                    isEnabled = prefs.eqEnabled,
                    selectedPreset = prefs.eqPresetName,
                    bandLevelsMb = parsedBands,
                    bassBoostStrength = prefs.bassBoostStrength,
                    virtualizerStrength = prefs.virtualizerStrength
                )
            }
            applyCurrentStateToEffects()
        }
    }

    fun attachToAudioSession(audioSessionId: Int) {
        if (audioSessionId <= 0 || audioSessionId == currentSessionId) return
        releaseEffects()
        currentSessionId = audioSessionId

        try {
            val eq = Equalizer(0, audioSessionId)
            val bands = eq.numberOfBands.toInt().coerceAtLeast(1)
            val range = eq.bandLevelRange
            val minMb = range[0].toInt()
            val maxMb = range[1].toInt()
            val labels = (0 until bands).map { idx ->
                val hz = eq.getCenterFreq(idx.toShort()) / 1000
                if (hz >= 1000) String.format("%.1f kHz", hz / 1000f) else "$hz Hz"
            }

            equalizer = eq
            bassBoost = runCatching { BassBoost(0, audioSessionId) }.getOrNull()
            virtualizer = runCatching { Virtualizer(0, audioSessionId) }.getOrNull()

            _state.update { current ->
                val adjustedLevels = if (current.bandLevelsMb.size == bands) {
                    current.bandLevelsMb.map { it.coerceIn(minMb, maxMb) }
                } else {
                    List(bands) { i -> current.bandLevelsMb.getOrElse(i) { 0 }.coerceIn(minMb, maxMb) }
                }
                current.copy(
                    isHardwareSupported = true,
                    bandFreqLabels = labels,
                    minLevelMb = minMb,
                    maxLevelMb = maxMb,
                    bandLevelsMb = adjustedLevels
                )
            }
            applyCurrentStateToEffects()
        } catch (e: Exception) {
            Log.w(TAG, "Hardware AudioEffect attach warning: ${e.message}")
            _state.update { it.copy(isHardwareSupported = false) }
        }
    }

    fun setEnabled(enabled: Boolean) {
        _state.update { it.copy(isEnabled = enabled) }
        applyCurrentStateToEffects()
        persistState()
    }

    fun selectPreset(profile: EqPresetProfile) {
        _state.update { current ->
            val minMb = current.minLevelMb
            val maxMb = current.maxLevelMb
            val resized = List(current.bandFreqLabels.size) { i ->
                profile.levelsMb.getOrElse(i) { 0 }.coerceIn(minMb, maxMb)
            }
            current.copy(
                isEnabled = true,
                selectedPreset = profile.name,
                bandLevelsMb = resized,
                bassBoostStrength = profile.bassBoost,
                virtualizerStrength = profile.virtualizer
            )
        }
        applyCurrentStateToEffects()
        persistState()
    }

    fun setBandLevel(bandIndex: Int, levelMb: Int) {
        _state.update { current ->
            if (bandIndex !in current.bandLevelsMb.indices) return@update current
            val clamped = levelMb.coerceIn(current.minLevelMb, current.maxLevelMb)
            val updated = current.bandLevelsMb.toMutableList().apply { set(bandIndex, clamped) }
            current.copy(
                isEnabled = true,
                selectedPreset = "Personalizado",
                bandLevelsMb = updated
            )
        }
        applyCurrentStateToEffects()
        persistState()
    }

    fun setBassBoost(strength: Int) {
        val clamped = strength.coerceIn(0, 1000)
        _state.update { it.copy(isEnabled = true, selectedPreset = "Personalizado", bassBoostStrength = clamped) }
        applyCurrentStateToEffects()
        persistState()
    }

    fun setVirtualizer(strength: Int) {
        val clamped = strength.coerceIn(0, 1000)
        _state.update { it.copy(isEnabled = true, selectedPreset = "Personalizado", virtualizerStrength = clamped) }
        applyCurrentStateToEffects()
        persistState()
    }

    private fun applyCurrentStateToEffects() {
        val st = _state.value
        runCatching {
            equalizer?.let { eq ->
                eq.enabled = st.isEnabled
                if (st.isEnabled) {
                    st.bandLevelsMb.forEachIndexed { idx, level ->
                        if (idx < eq.numberOfBands) {
                            eq.setBandLevel(idx.toShort(), level.toShort())
                        }
                    }
                }
            }
        }
        runCatching {
            bassBoost?.let { bb ->
                bb.enabled = st.isEnabled && st.bassBoostStrength > 0
                if (bb.strengthSupported && st.isEnabled) {
                    bb.setStrength(st.bassBoostStrength.toShort())
                }
            }
        }
        runCatching {
            virtualizer?.let { virt ->
                virt.enabled = st.isEnabled && st.virtualizerStrength > 0
                if (virt.strengthSupported && st.isEnabled) {
                    virt.setStrength(st.virtualizerStrength.toShort())
                }
            }
        }
    }

    private fun persistState() {
        val st = _state.value
        scope.launch {
            settingsDataStore.saveEqualizerSettings(
                enabled = st.isEnabled,
                presetName = st.selectedPreset,
                bandLevelsMb = st.bandLevelsMb,
                bassBoost = st.bassBoostStrength,
                virtualizer = st.virtualizerStrength
            )
        }
    }

    fun releaseEffects() {
        runCatching { equalizer?.release() }
        runCatching { bassBoost?.release() }
        runCatching { virtualizer?.release() }
        equalizer = null
        bassBoost = null
        virtualizer = null
        currentSessionId = 0
    }

    companion object {
        private const val TAG = "AudioEqualizerCtrl"
    }
}
