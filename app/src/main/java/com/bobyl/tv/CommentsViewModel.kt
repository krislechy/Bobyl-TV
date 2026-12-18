package com.bobyl.tv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bobyl.tv.data.CommentsRepository
import com.bobyl.tv.data.FilmComment
import com.bobyl.tv.data.networkErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class CommentsState(
    val rows: List<FilmComment> = emptyList(),
    val busy: Boolean = false,
    val more: Boolean = true,
    val error: String = "",
    val notice: String = "",
    val text: String = "",
    val reply: FilmComment? = null,
)

internal class CommentsViewModel(
    private val provider: String,
    private val filmId: String,
    private val repository: CommentsRepository = CommentsRepository(),
) : ViewModel() {
    private val mutableState = MutableStateFlow(CommentsState())
    val state = mutableState.asStateFlow()
    private var requestedPage = 1

    init { perform { load(1) } }

    fun edit(text: String) {
        if (!mutableState.value.busy) mutableState.update { it.copy(text = text) }
    }

    fun replyTo(comment: FilmComment?) {
        if (!mutableState.value.busy) mutableState.update { it.copy(reply = comment) }
    }

    fun loadMore() {
        val current = mutableState.value
        if (current.more && current.error.isBlank()) perform { load(requestedPage + 1) }
    }

    fun retry() {
        if (mutableState.value.error.isNotBlank()) perform { load(requestedPage) }
    }

    fun post() {
        val draft = mutableState.value
        if (draft.text.isBlank()) return
        perform {
            val notice = repository.post(provider, filmId, draft.text, draft.reply?.id ?: "0")
            mutableState.update { it.copy(notice = notice, text = "", reply = null) }
            load(1)
        }
    }

    fun like(comment: FilmComment) = perform {
        repository.like(provider, comment)
        load(1)
    }

    fun delete(comment: FilmComment) = perform {
        repository.delete(provider, comment)
        load(1)
    }

    private suspend fun load(page: Int) {
        requestedPage = page
        val result = repository.load(provider, filmId, page)
        mutableState.update { previous ->
            val combined = (if (page == 1) result else previous.rows + result).distinctBy { it.id }
            previous.copy(rows = combined, more = result.isNotEmpty() && (page == 1 || combined.size > previous.rows.size))
        }
    }

    private fun perform(action: suspend () -> Unit) {
        if (mutableState.value.busy) return
        mutableState.update { it.copy(busy = true, error = "") }
        viewModelScope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { mutableState.update { it.copy(error = networkErrorMessage(failure)) } }
            finally { mutableState.update { it.copy(busy = false) } }
        }
    }
}
