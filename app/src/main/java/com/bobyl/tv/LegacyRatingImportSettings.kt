package com.bobyl.tv

import android.app.Application
import android.webkit.CookieManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.Text
import com.bobyl.tv.data.AccountSession
import com.bobyl.tv.data.AccountSessionGuard
import com.bobyl.tv.data.AccountSessionUnavailable
import com.bobyl.tv.data.LegacyRatingImportResult
import com.bobyl.tv.data.PersonalRatingOwner
import com.bobyl.tv.data.PersonalRatings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LegacyRatingImportSettings(provider: String) {
    val model: LegacyRatingImportViewModel = viewModel(key = "legacy-rating-import:$provider")
    val triggerFocus = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val confirmationVisible = model.confirmationVisible
    var restoreFocus by remember(model) { mutableStateOf(false) }
    DisposableEffect(model) { onDispose { model.dismiss() } }
    LaunchedEffect(confirmationVisible, windowFocused) {
        if (confirmationVisible) restoreFocus = true
        else if (restoreFocus && windowFocused) {
            withFrameNanos { }
            triggerFocus.requestFocus()
            restoreFocus = false
        }
    }
    CinematicButton(model.progress.ifEmpty { "Перенести старые оценки" }, false, Modifier.focusRequester(triggerFocus)) {
        model.prepare(provider)
    }
    if (model.message.isNotEmpty()) Text(model.message, color = CinemaStyle.Muted, fontSize = 14.sp)
    if (confirmationVisible) {
        CompactConfirmation(
            title = "Перенести старые оценки?",
            action = "Перенести",
            dismiss = model::dismiss,
            description = "Оценки из архива заменят оценки этих фильмов и сериалов в текущем аккаунте.",
            confirm = model::confirm,
        )
    }
}

internal class LegacyRatingImportViewModel(application: Application) : AndroidViewModel(application) {
    private data class Pending(val session: AccountSession, val owner: PersonalRatingOwner)

    private val sessions = AccountSessionGuard.shared
    private var pending by mutableStateOf<Pending?>(null)
    private var preparing: Job? = null
    val confirmationVisible: Boolean get() = pending != null
    var progress by mutableStateOf("")
        private set
    var message by mutableStateOf("")
        private set

    fun prepare(provider: String) {
        if (progress.isNotEmpty() || pending != null) return
        val session = sessions.current(provider)
        preparing = perform("Проверяем аккаунт…") {
            val (owner, unavailable) = withContext(Dispatchers.IO) {
                sessions.read(session) {
                    val owner = readOwner(session)
                    val unavailable = if (owner.isGuest) null
                    else PersonalRatings(getApplication<Application>()).archiveImportUnavailable(owner)
                    owner to unavailable
                }
            }
            if (owner.isGuest) message = "Войдите в аккаунт, чтобы перенести оценки."
            else if (unavailable != null) message = resultMessage(unavailable)
            else pending = Pending(session, owner)
        }
    }

    fun dismiss() {
        preparing?.cancel()
        preparing = null
        pending = null
    }

    fun confirm() {
        val target = pending ?: return
        dismiss()
        perform("Переносим оценки…") {
            val result = withContext(Dispatchers.IO) {
                sessions.read(target.session) {
                    if (readOwner(target.session) != target.owner) {
                        throw AccountSessionUnavailable("Аккаунт изменился.")
                    }
                    PersonalRatings(getApplication<Application>()).importArchive(target.owner)
                }
            }
            message = resultMessage(result)
        }
    }

    private fun resultMessage(result: LegacyRatingImportResult): String = when (result) {
        LegacyRatingImportResult.AlreadyImported -> "Старые оценки уже перенесены."
        LegacyRatingImportResult.Empty -> "В архиве нет оценок."
        is LegacyRatingImportResult.Imported -> "Перенесено оценок: ${result.count}"
    }

    private fun perform(label: String, action: suspend () -> Unit): Job {
        progress = label
        message = ""
        return viewModelScope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: AccountSessionUnavailable) { message = "Аккаунт изменился. Повторите перенос." }
            catch (_: Exception) { message = "Не удалось перенести оценки." }
            finally { progress = "" }
        }
    }

    private fun readOwner(session: AccountSession): PersonalRatingOwner {
        val (_, cookies) = sessions.requestCookies(session.provider) {
            CookieManager.getInstance().getCookie(session.provider).orEmpty()
        }
        return PersonalRatingOwner.fromCookies(session.provider, cookies)
    }
}
