package com.bobyl.tv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bobyl.tv.data.CommentsRepository
import com.bobyl.tv.data.PageTransport
import com.bobyl.tv.data.ResponseDocument
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.URI

@OptIn(ExperimentalCoroutinesApi::class)
class CommentsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val provider = "https://comments.example/"

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { Dispatchers.resetMain() }

    @Test fun retryLoadsTheFailedPageAndStopsAtDuplicateResults() = runTest(dispatcher) {
        val pages = mutableListOf<Int>()
        val transport = object : PageTransport {
            override suspend fun get(url: String, details: Boolean): Document {
                val page = url.substringAfter("&cstart=").substringBefore('&').toInt()
                pages += page
                if (pages.size == 2) throw IOException("Unable to load")
                return response(url, if (page == 1) listOf(1) else listOf(1, 2))
            }
        }
        val model = CommentsViewModel(provider, "42", CommentsRepository(transport))
        try {
            assertEquals(listOf("1"), model.state.first { !it.busy }.rows.map { it.id })
            model.loadMore()
            val failed = model.state.first { !it.busy }
            assertEquals(listOf("1"), failed.rows.map { it.id })
            assertEquals("Unable to load", failed.error)

            model.retry()
            assertEquals(listOf("1", "2"), model.state.first { !it.busy }.rows.map { it.id })
            model.loadMore()
            assertFalse(model.state.first { !it.busy }.more)
            model.loadMore()
            assertEquals(listOf(1, 2, 2, 3), pages)
        } finally { model.viewModelScope.cancel() }
    }

    @Test fun mutationRemainsBusyThroughReloadAndDismissalCancelsTheRequest() = runTest(dispatcher) {
        val reloadStarted = CompletableDeferred<Unit>()
        val reloadCancelled = CompletableDeferred<Unit>()
        val finishReload = CompletableDeferred<Unit>()
        val posts = mutableListOf<Map<String, String>>()
        var gets = 0
        val transport = object : PageTransport {
            override suspend fun get(url: String, details: Boolean): Document {
                if (++gets > 1) {
                    reloadStarted.complete(Unit)
                    try { finishReload.await() }
                    finally { reloadCancelled.complete(Unit) }
                }
                return response(url, listOf(1))
            }

            override suspend fun post(url: String, form: Map<String, String>): Document {
                posts += form
                return ResponseDocument.parse("""{"success":true}""", url)
            }
        }
        val owner = CardViewModelStoreOwner()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                CommentsViewModel(provider, "42", CommentsRepository(transport)) as T
        }
        try {
            val model = ViewModelProvider(owner, factory)[CommentsViewModel::class.java]
            val comment = model.state.first { !it.busy }.rows.single()
            model.edit("Reply")
            model.replyTo(comment)
            model.post()
            reloadStarted.await()
            assertTrue(model.state.value.busy)
            assertTrue(model.state.value.text.isEmpty())
            assertNull(model.state.value.reply)
            assertEquals("1", posts.single()["parent"])
            model.like(comment)
            model.loadMore()
            model.post()
            runCurrent()
            assertEquals(1, posts.size)
            assertEquals(2, gets)

            owner.close()
            reloadCancelled.await()
            assertFalse(model.state.value.busy)
            assertTrue(model.state.value.error.isEmpty())
        } finally { owner.close() }
    }

    @Test fun likeAndDeleteReloadTheFirstPageWithUpdatedRows() = runTest(dispatcher) {
        val requests = mutableListOf<URI>()
        var liked = false
        var deleted = false
        val transport = object : PageTransport {
            override suspend fun get(url: String, details: Boolean): Document {
                val request = URI(url)
                requests += request
                return when (request.path) {
                    "/ajax/get_comments/" -> response(url, if (deleted) listOf(1) else listOf(1, 2), liked, ownedId = 2)
                    "/engine/ajax/comments_like.php" -> {
                        liked = true
                        ResponseDocument.parse("""{"success":true}""", url)
                    }
                    "/engine/ajax/deletecomments.php" -> {
                        deleted = true
                        ResponseDocument.parse("""{"success":true}""", url)
                    }
                    else -> error("Unexpected path ${request.path}")
                }
            }
        }
        val model = CommentsViewModel(provider, "42", CommentsRepository(transport))
        try {
            val initial = model.state.first { !it.busy }.rows
            model.like(initial.first())
            val afterLike = model.state.first { !it.busy }.rows
            assertTrue(afterLike.first().liked)

            model.delete(afterLike.last())
            assertEquals(listOf("1"), model.state.first { !it.busy }.rows.map { it.id })
            assertEquals(listOf(
                "/ajax/get_comments/", "/engine/ajax/comments_like.php", "/ajax/get_comments/",
                "/engine/ajax/deletecomments.php", "/ajax/get_comments/",
            ), requests.map { it.path })
            assertEquals("id=1", requests[1].rawQuery)
            assertEquals("id=2&dle_allow_hash=fixture&type=0&area=ajax", requests[3].rawQuery)
            assertTrue(requests.filter { it.path == "/ajax/get_comments/" }.all { "&news_id=42&cstart=1&" in it.rawQuery })
        } finally { model.viewModelScope.cancel() }
    }

    private fun response(url: String, ids: List<Int>, liked: Boolean = false, ownedId: Int? = null): Document {
        val html = ids.joinToString("") { id ->
            val like = if (id == 1 && liked) """<span class="show-likes-comment disabled"></span>""" else ""
            val delete = if (id == ownedId) """
                <div class="actions"><ul class="edit"><li><a onclick="deleteComment($id, 'fixture')">Удалить</a></li></ul></div>
            """.trimIndent() else ""
            """<div id="comment-id-$id"><span class="name">Author</span>$like$delete</div>"""
        }
        return ResponseDocument.parse(JSONObject().put("comments", html).toString(), url)
    }
}
