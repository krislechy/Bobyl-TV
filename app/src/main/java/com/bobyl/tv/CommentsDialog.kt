package com.bobyl.tv

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.Text
import com.bobyl.tv.data.FilmComment

@Composable
internal fun CommentsDialog(provider: String, filmId: String, dismiss: () -> Unit) {
    val owner = remember(provider, filmId) { CardViewModelStoreOwner() }
    DisposableEffect(owner) { onDispose { owner.close() } }
    val model: CommentsViewModel = viewModel(viewModelStoreOwner = owner) { CommentsViewModel(provider, filmId) }
    val state by model.state.collectAsState()
    var deleting by remember(model) { mutableStateOf<FilmComment?>(null) }
    var sending by remember(model) { mutableStateOf(false) }
    deleting?.let { comment ->
        ConfirmAction("Удалить ваш комментарий?", { deleting = null }) { model.delete(comment) }
    }
    if (sending) {
        ConfirmAction("Опубликовать комментарий${state.reply?.let { " в ответ ${it.author}" }.orEmpty()}?",
            { sending = false }, model::post)
    }
    CinemaModal("Комментарии", dismiss, backOnRight = true) {
        val listState = rememberLazyListState()
        LazyColumn(Modifier.weight(1f).fillMaxWidth().cinemaFilmViewport().popupScrollIndicator(listState).padding(end = 10.dp), state = listState, verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(4.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.reply?.let { target ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Ответ: ${target.author}", color = CinemaStyle.Muted, fontSize = 14.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            FieldAction(FieldGlyph.Clear, "Отменить ответ", enabled = !state.busy) { model.replyTo(null) }
                        }
                    }
                    Input(state.text, "Ваш комментарий", model::edit) {
                        FieldAction(FieldGlyph.Send, "Отправить комментарий", primary = true,
                            enabled = !state.busy && state.text.isNotBlank()) { sending = true }
                    }
                }
            }
            if (state.notice.isNotBlank()) item { Text(state.notice, color = CinemaStyle.Text) }
            items(state.rows, key = { it.id }) { comment -> Column(Modifier.padding(start = (comment.depth.coerceIn(0, 3) * 10).dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(comment.author, color = CinemaStyle.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(comment.date, color = CinemaStyle.Muted, fontSize = 12.sp)
                }
                Text(comment.text, color = CinemaStyle.Text, fontSize = 16.sp, lineHeight = 22.sp)
                CinemaButtonFocusGroup {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FieldAction(FieldGlyph.Reply, "Ответить ${comment.author}", enabled = !state.busy) { model.replyTo(comment) }
                    if (!comment.self) FieldAction(FieldGlyph.Like, if (comment.liked) "Убрать лайк" else "Нравится",
                        primary = comment.liked, enabled = !state.busy) { model.like(comment) }
                    Text(comment.likes.toString(), color = CinemaStyle.Muted, fontSize = 14.sp)
                    if (comment.deleteHash.isNotBlank()) FieldAction(FieldGlyph.Delete, "Удалить комментарий", enabled = !state.busy) { deleting = comment }
                }
                }
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(CinemaStyle.Outline))
            } }
            if (state.busy) item { SkeletonLoading(SkeletonLayout.Text, rows = if (state.rows.isEmpty()) 3 else 1) }
            if (state.error.isNotBlank()) item { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.error, color = CinemaStyle.Error, modifier = Modifier.weight(1f))
                FieldAction(FieldGlyph.Refresh, "Повторить загрузку", enabled = !state.busy) { model.retry() }
            } }
            if (!state.busy && state.error.isBlank() && state.more) item { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                FieldAction(FieldGlyph.More, "Ещё комментарии") { model.loadMore() }
            } }
            if (!state.busy && state.error.isBlank() && state.rows.isEmpty()) item { Text("Комментариев пока нет", color = CinemaStyle.Muted) }
        }
    }
}
