package com.bobyl.tv

import android.app.Application
import android.net.Uri
import android.webkit.CookieManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.Text
import com.bobyl.tv.data.AccountSession
import com.bobyl.tv.data.AccountSessionGuard
import com.bobyl.tv.data.AccountSessionUnavailable
import com.bobyl.tv.data.BackupPreferencesResult
import com.bobyl.tv.data.CatalogUrls
import com.bobyl.tv.data.LocalDataBackup
import com.bobyl.tv.data.LocalDataSnapshot
import com.bobyl.tv.data.PersonalRatingOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalDataBackupSettings(provider: String) {
    val model: LocalDataBackupViewModel = viewModel()
    val context = LocalContext.current
    val useTvPicker = remember(context) { usesTvBackupPicker(context) }
    val origin = remember(provider) { CatalogUrls.provider(provider) }
    val exportFocus = remember { FocusRequester() }
    val importFocus = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val confirmation = model.confirmationVisible(origin)
    var tvAction by remember(origin) { mutableStateOf<BackupAction?>(null) }
    var restoreFocus by remember(origin) { mutableStateOf<BackupAction?>(null) }
    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri -> model.selected(origin, BackupAction.Export, uri) }
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        model.selected(origin, BackupAction.Import, uri)
    }
    DisposableEffect(model, origin) { onDispose { model.cancelTransient() } }
    LaunchedEffect(confirmation, tvAction, windowFocused) {
        val shown = tvAction ?: BackupAction.Import.takeIf { confirmation }
        if (shown != null) restoreFocus = shown
        else if (restoreFocus != null && windowFocused) {
            withFrameNanos { }
            (if (restoreFocus == BackupAction.Export) exportFocus else importFocus).requestFocus()
            restoreFocus = null
        }
    }
    SettingsPair(first = {
        CinematicButton("Экспорт данных", false, Modifier.focusRequester(exportFocus)) {
            model.choose(origin, BackupAction.Export) {
                if (useTvPicker) tvAction = BackupAction.Export
                else exportPicker.launch("Bobyl-TV.${LocalDataBackup.Extension}")
            }
        }
    }, second = {
        CinematicButton("Импорт данных", false, Modifier.focusRequester(importFocus)) {
            model.choose(origin, BackupAction.Import) {
                if (useTvPicker) tvAction = BackupAction.Import else importPicker.launch(arrayOf("*/*"))
            }
        }
    })
    val status = model.progress.ifEmpty { model.message }
    if (status.isNotEmpty()) Text(status, color = CinemaStyle.Muted, fontSize = 14.sp)
    tvAction?.let { action ->
        BackupFilePicker(action, dismiss = {
            tvAction = null
            model.cancelTransient()
        }, select = { path ->
            tvAction = null
            model.selectedFile(origin, action, path)
        })
    }
    if (confirmation) {
        CompactConfirmation(
            title = "Импортировать данные?",
            action = "Импортировать",
            dismiss = model::dismissImport,
            description = if (model.importToGuest)
                "Копия заменит совпадающие оценки гостя и настройки. Для истории и выбора серий сохранятся более свежие записи."
            else "Копия заменит совпадающие оценки текущего аккаунта и настройки. Для истории и выбора серий сохранятся более свежие записи.",
            confirm = { model.confirmImport(origin) },
        )
    }
}

internal enum class BackupAction { Export, Import }

internal class LocalDataBackupViewModel(application: Application) : AndroidViewModel(application) {
    private data class Target(val session: AccountSession, val owner: PersonalRatingOwner)
    private data class Picker(val action: BackupAction, val target: Target)
    private data class PendingImport(val target: Target, val snapshot: LocalDataSnapshot)
    private sealed interface Destination {
        data class Document(val uri: Uri) : Destination
        data class LocalFile(val path: BackupFileLocation) : Destination
    }

    private val sessions = AccountSessionGuard.shared
    private var picker: Picker? = null
    private var transient: Job? = null
    private var pendingImport by mutableStateOf<PendingImport?>(null)
    var progress by mutableStateOf("")
        private set
    var message by mutableStateOf("")
        private set

    val importToGuest: Boolean get() = pendingImport?.target?.owner?.isGuest == true

    fun confirmationVisible(provider: String): Boolean = pendingImport?.target?.session?.provider == provider

    fun cancelTransient() {
        transient?.cancel()
        transient = null
        pendingImport = null
        picker = null
    }

    fun choose(provider: String, action: BackupAction, openPicker: () -> Unit) {
        if (progress.isNotEmpty() || picker != null || pendingImport != null) return
        val session = sessions.current(provider)
        transient = perform("Проверяем аккаунт…", "Не удалось открыть выбор файла.") {
            val owner = withContext(Dispatchers.IO) { sessions.read(session) { readOwner(session) } }
            picker = Picker(action, Target(session, owner))
            try { openPicker() }
            catch (failure: Exception) {
                picker = null
                throw failure
            }
        }
    }

    fun selected(provider: String, action: BackupAction, uri: Uri?) {
        selectedDestination(provider, action, uri?.let { Destination.Document(it) })
    }

    fun selectedFile(provider: String, action: BackupAction, path: BackupFileLocation) {
        selectedDestination(provider, action, Destination.LocalFile(path))
    }

    private fun selectedDestination(provider: String, action: BackupAction, destination: Destination?) {
        val selected = picker?.takeIf { it.action == action } ?: return
        picker = null
        if (destination == null) return
        if (selected.target.session.provider != provider) {
            message = "Зеркало изменилось. Выберите файл заново."
            return
        }
        val app = getApplication<Application>()
        when (action) {
            BackupAction.Export -> perform("Сохраняем копию…", "Не удалось сохранить копию.") {
                val name = withContext(Dispatchers.IO) {
                    val data = withTarget(selected.target) { backup -> backup.snapshot(selected.target.owner) }
                    when (destination) {
                        is Destination.LocalFile -> destination.path.save(data)
                        is Destination.Document -> {
                            require(destination.uri.scheme == "content")
                            checkNotNull(app.contentResolver.openOutputStream(destination.uri, "wt")).use { it.write(data) }
                            null
                        }
                    }
                }
                message = name?.let { "Копия сохранена: $it" } ?: "Копия сохранена."
            }
            BackupAction.Import -> transient = perform("Проверяем копию…", "Не удалось прочитать файл. Выберите копию Бобыль.") {
                val snapshot = withContext(Dispatchers.IO) {
                    when (destination) {
                        is Destination.LocalFile -> destination.path.read { LocalDataBackup.decode(it) }
                        is Destination.Document -> {
                            require(destination.uri.scheme == "content")
                            checkNotNull(app.contentResolver.openInputStream(destination.uri)).use { LocalDataBackup.decode(it) }
                        }
                    }
                }
                pendingImport = PendingImport(selected.target, snapshot)
            }
        }
    }

    fun dismissImport() {
        pendingImport = null
    }

    fun confirmImport(provider: String) {
        val pending = pendingImport?.takeIf { it.target.session.provider == provider } ?: return
        dismissImport()
        perform("Импортируем данные…", "Не удалось импортировать данные.") {
            val result = withContext(Dispatchers.IO) {
                withTarget(pending.target) { backup -> backup.restore(pending.target.owner, pending.snapshot) }
            }
            message = when (result.preferences) {
                BackupPreferencesResult.None -> if (result.historyIncluded) "Данные импортированы. Перезапустите приложение."
                    else "Данные импортированы."
                BackupPreferencesResult.Restored -> "Данные импортированы. Перезапустите приложение."
                BackupPreferencesResult.Failed -> "Данные импортированы. Не удалось сохранить настройки." +
                    if (result.historyIncluded) " Перезапустите приложение." else ""
            }
        }
    }

    private fun perform(label: String, failureMessage: String, action: suspend () -> Unit): Job {
        progress = label
        message = ""
        return viewModelScope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: AccountSessionUnavailable) { message = "Аккаунт изменился. Выберите файл заново." }
            catch (_: Exception) { message = failureMessage }
            finally { progress = "" }
        }
    }

    private suspend fun <T> withTarget(target: Target, operation: (LocalDataBackup) -> T): T = sessions.read(target.session) {
        if (readOwner(target.session) != target.owner) throw AccountSessionUnavailable("Аккаунт изменился.")
        operation(LocalDataBackup(getApplication<Application>()))
    }

    private fun readOwner(session: AccountSession): PersonalRatingOwner {
        val (_, cookies) = sessions.requestCookies(session.provider) {
            CookieManager.getInstance().getCookie(session.provider).orEmpty()
        }
        return PersonalRatingOwner.fromCookies(session.provider, cookies)
    }
}
