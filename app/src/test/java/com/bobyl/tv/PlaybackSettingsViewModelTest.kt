package com.bobyl.tv

import android.app.Application
import android.content.Context
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PlaybackSettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { Dispatchers.resetMain() }

    @Test fun refreshKeepsExistingPlayersAndDeduplicatesWhileInFlight() = runTest(dispatcher) {
        val calls = mutableListOf<Boolean>()
        val first = listOf("player.first" to "First")
        val second = listOf("player.second" to "Second")
        val refresh = CompletableDeferred<List<Pair<String, String>>>()
        val model = PlaybackSettingsViewModel(RuntimeEnvironment.getApplication(), queryPlayers = { force ->
            calls += force
            when (calls.size) {
                1 -> first
                2 -> refresh.await()
                else -> second
            }
        })

        try {
            model.open()
            runCurrent()
            assertEquals(first, model.state.value.players)

            model.refreshPlayers()
            model.refreshPlayers()
            model.open()
            runCurrent()
            assertEquals(listOf(false, true), calls)
            assertTrue(model.state.value.playersLoading)
            assertEquals(first, model.state.value.players)

            refresh.completeExceptionally(IOException("query failed"))
            runCurrent()
            assertFalse(model.state.value.playersLoading)
            assertTrue(model.state.value.playersError.isNotBlank())
            assertEquals(first, model.state.value.players)

            model.refreshPlayers()
            runCurrent()
            assertEquals(listOf(false, true, true), calls)
            assertEquals(second, model.state.value.players)
            assertTrue(model.state.value.playersError.isEmpty())
        } finally { model.viewModelScope.cancel() }
    }

    @Test fun cacheClearSurvivesSettingsReentryAndDoesNotDuplicate() = runTest(dispatcher) {
        var clears = 0
        val completion = CompletableDeferred<Unit>()
        val model = PlaybackSettingsViewModel(RuntimeEnvironment.getApplication(),
            queryPlayers = { emptyList() },
            clearDataCache = { clears++; completion.await() })

        try {
            model.clearCache()
            model.open()
            model.clearCache()
            runCurrent()
            assertEquals(1, clears)
            assertTrue(model.state.value.clearingCache)
            assertTrue(model.state.value.message.isEmpty())

            completion.complete(Unit)
            runCurrent()
            assertFalse(model.state.value.clearingCache)
            assertEquals("Кэш очищен", model.state.value.message)
        } finally { model.viewModelScope.cancel() }
    }

    @Test fun settingsUseExistingPreferenceKeysAndRapidTogglesReadLatestValue() = runTest(dispatcher) {
        val application = RuntimeEnvironment.getApplication()
        val preferences = application.getSharedPreferences("${application.packageName}_preferences", Context.MODE_PRIVATE)
        preferences.edit().putInt("startupScreen", 7).putBoolean("episodeRelay", false).apply()
        val model = PlaybackSettingsViewModel(application, queryPlayers = { emptyList() })

        try {
            assertEquals(7, model.state.value.preferences.startupScreen)
            assertFalse(model.state.value.preferences.enabled(PlaybackToggle.EpisodeRelay))
            model.setQuality("720p")
            model.setDecoder(4)
            model.toggle(PlaybackToggle.AutoNext)
            model.toggle(PlaybackToggle.AutoNext)

            assertEquals("720p", preferences.getString("defaultQuality", null))
            assertEquals(4, preferences.getInt("mxDecoder", 0))
            assertFalse(preferences.getBoolean("autoNext", true))
            assertFalse(model.state.value.preferences.enabled(PlaybackToggle.AutoNext))
        } finally { model.viewModelScope.cancel() }
    }
}
