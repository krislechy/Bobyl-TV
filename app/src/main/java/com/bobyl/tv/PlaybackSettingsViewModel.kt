package com.bobyl.tv

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bobyl.tv.data.PageCache
import com.bobyl.tv.data.PersistentCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class PlaybackToggle(val key: String, val default: Boolean) {
    EpisodeRelay("episodeRelay", true),
    AutoNext("autoNext", false),
    SelectSubtitles("selectSubtitles", true),
    LocalSubtitles("localSubtitles", true),
    ExternalDownload("externalDownload", false),
}

internal data class PlaybackPreferences(
    val startupScreen: Int,
    val quality: String,
    val decoder: Int,
    val cacheMinutes: Int,
    private val toggles: Map<PlaybackToggle, Boolean>,
) {
    fun enabled(toggle: PlaybackToggle): Boolean = toggles.getValue(toggle)
    fun withToggle(toggle: PlaybackToggle, enabled: Boolean) = copy(toggles = toggles + (toggle to enabled))
}

internal data class PlaybackSettingsState(
    val preferences: PlaybackPreferences,
    val players: List<Pair<String, String>> = emptyList(),
    val playersLoading: Boolean = true,
    val playersError: String = "",
    val clearingCache: Boolean = false,
    val message: String = "",
)

internal class PlaybackSettingsViewModel @JvmOverloads constructor(
    application: Application,
    private val queryPlayers: suspend (Boolean) -> List<Pair<String, String>> =
        { force -> installedPlayerChoices(application, force) },
    private val clearDataCache: suspend () -> Unit = PersistentCache::clearByUser,
) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("${application.packageName}_preferences", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(PlaybackSettingsState(readPreferences()))
    val state = mutableState.asStateFlow()
    private var playersJob: Job? = null

    fun open() {
        val settings = readPreferences()
        mutableState.update { it.copy(preferences = settings) }
        loadPlayers(force = false)
    }

    fun refreshPlayers() = loadPlayers(force = true)

    private fun loadPlayers(force: Boolean) {
        if (playersJob?.isActive == true) return
        mutableState.update { it.copy(playersLoading = true, playersError = "") }
        playersJob = viewModelScope.launch {
            try {
                val players = queryPlayers(force)
                mutableState.update { it.copy(players = players) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                mutableState.update { it.copy(playersError = "Не удалось получить список плееров") }
            } finally { mutableState.update { it.copy(playersLoading = false) } }
        }
    }

    fun clearCache() {
        if (mutableState.value.clearingCache) return
        mutableState.update { it.copy(clearingCache = true, message = "") }
        viewModelScope.launch {
            try {
                clearDataCache()
                reportMessage("Кэш очищен")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { reportMessage("Не удалось очистить кэш. Повторите попытку.") }
            finally { mutableState.update { it.copy(clearingCache = false) } }
        }
    }

    fun setStartupScreen(value: Int) {
        preferences.edit().putInt("startupScreen", value).apply()
        updatePreferences { it.copy(startupScreen = value) }
    }

    fun setQuality(value: String) {
        preferences.edit().putString("defaultQuality", value).apply()
        updatePreferences { it.copy(quality = value) }
    }

    fun setDecoder(value: Int) {
        preferences.edit().putInt("mxDecoder", value).apply()
        updatePreferences { it.copy(decoder = value) }
    }

    fun setCacheMinutes(value: Int) {
        preferences.edit().putInt("cacheMinutes", value).apply()
        PageCache.configure(value)
        updatePreferences { it.copy(cacheMinutes = value) }
    }

    fun toggle(toggle: PlaybackToggle) {
        val value = !mutableState.value.preferences.enabled(toggle)
        preferences.edit().putBoolean(toggle.key, value).apply()
        updatePreferences { it.withToggle(toggle, value) }
    }

    fun reportMessage(message: String) {
        mutableState.update { it.copy(message = message) }
    }

    private fun readPreferences() = PlaybackPreferences(
        startupScreen = preferences.getInt("startupScreen", 0),
        quality = preferences.getString("defaultQuality", "ask") ?: "ask",
        decoder = preferences.getInt("mxDecoder", 0),
        cacheMinutes = preferences.getInt("cacheMinutes", 60),
        toggles = PlaybackToggle.entries.associateWith { preferences.getBoolean(it.key, it.default) },
    )

    private fun updatePreferences(change: (PlaybackPreferences) -> PlaybackPreferences) {
        mutableState.update { it.copy(preferences = change(it.preferences)) }
    }
}
