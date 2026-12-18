package com.bobyl.tv.data

import com.bobyl.tv.PlaybackStep
import com.bobyl.tv.previous
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PlaybackLoadingTest {
    private val voice = VoiceOption("7", "Studio")
    private val info = PlaybackInfo("123", false, listOf(voice))
    private val seasons = mapOf("2" to listOf("9"))

    @Test fun backFromQualityUsesTheLoadedEpisodeListWhenAvailable() {
        assertEquals(PlaybackStep.Season, PlaybackStep.Quality.previous(isMovie = false, seasonHasEpisodes = false))
        assertEquals(PlaybackStep.Episode, PlaybackStep.Quality.previous(isMovie = false, seasonHasEpisodes = true))
        assertEquals(PlaybackStep.Voice, PlaybackStep.Quality.previous(isMovie = true, seasonHasEpisodes = false))
    }

    @Test fun resumeLoadsSeasonsAndStreamConcurrently() = runBlocking {
        val seasonsStarted = CompletableDeferred<Unit>()
        val streamStarted = CompletableDeferred<Unit>()
        val releaseSeasons = CompletableDeferred<Unit>()
        val releaseStream = CompletableDeferred<Unit>()
        val calls = mutableListOf<Map<String, String>>()
        val repository = repository { _, form ->
            calls += form
            if (form.getValue("action") == "get_episodes") {
                seasonsStarted.complete(Unit)
                releaseSeasons.await()
                seasonResponse()
            } else {
                streamStarted.complete(Unit)
                releaseStream.await()
                streamResponse()
            }
        }
        val seasonsLoaded = CompletableDeferred<Map<String, List<String>>>()
        val choices = async {
            repository.resumeEpisode(Origin, info, voice, "2", "9") { seasonsLoaded.complete(it) }
        }
        withTimeout(5_000) {
            seasonsStarted.await()
            streamStarted.await()
            releaseSeasons.complete(Unit)
            assertEquals(seasons, seasonsLoaded.await())
            assertFalse(choices.isCompleted)
            releaseStream.complete(Unit)
            assertEquals(StreamUrl, choices.await().streams.single().url)
        }
        assertEquals(2, calls.size)
        assertEquals(setOf(PlaybackRequests.seasons(info, voice), PlaybackRequests.episode(info, voice, "2", "9")), calls.toSet())
    }

    @Test fun streamFailureKeepsTheSeasonListAvailableForRetry() = runBlocking {
        val streamFailure = IOException("stream failed")
        val repository = repository { _, form ->
            if (form.getValue("action") == "get_episodes") seasonResponse() else throw streamFailure
        }
        var loadedSeasons: Map<String, List<String>>? = null
        val result = runCatching {
            repository.resumeEpisode(Origin, info, voice, "2", "9") { loadedSeasons = it }
        }
        val failure = result.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(streamFailure.message, failure?.message)
        assertEquals(seasons, loadedSeasons)
    }

    @Test fun cancellationStopsBothResumeRequests() = runBlocking {
        val seasonsStarted = CompletableDeferred<Unit>()
        val streamStarted = CompletableDeferred<Unit>()
        val seasonsStopped = CompletableDeferred<Unit>()
        val streamStopped = CompletableDeferred<Unit>()
        val repository = repository { _, form ->
            val isSeasons = form.getValue("action") == "get_episodes"
            (if (isSeasons) seasonsStarted else streamStarted).complete(Unit)
            try {
                awaitCancellation()
            } finally {
                (if (isSeasons) seasonsStopped else streamStopped).complete(Unit)
            }
        }
        val loading = async {
            repository.resumeEpisode(Origin, info, voice, "2", "9") { error("Unexpected seasons") }
        }
        withTimeout(5_000) {
            seasonsStarted.await()
            streamStarted.await()
            loading.cancelAndJoin()
            seasonsStopped.await()
            streamStopped.await()
        }
    }

    private fun repository(submit: suspend (String, Map<String, String>) -> Document) =
        PlaybackRepository(object : PageTransport {
            override suspend fun get(url: String, details: Boolean): Document = error("Unexpected GET")
            override suspend fun post(url: String, form: Map<String, String>): Document = submit(url, form)
        })

    private fun seasonResponse() = ResponseDocument.parse(
        JSONObject().put("success", true).put("episodes", """
            <ul class="b-simple_episodes__list" id="simple-episodes-list-2">
                <li class="b-simple_episode__item" data-episode_id="9"></li>
            </ul>
        """.trimIndent()).toString(), Origin,
    )

    private fun streamResponse() = ResponseDocument.parse(
        JSONObject().put("success", true).put("url", "[720p]$StreamUrl").toString(), Origin,
    )

    private companion object {
        const val Origin = "https://example.org/"
        const val StreamUrl = "https://cdn.example/episode.mp4"
    }
}
