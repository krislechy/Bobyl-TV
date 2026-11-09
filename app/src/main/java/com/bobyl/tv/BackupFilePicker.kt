package com.bobyl.tv

import android.Manifest
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.tv.material3.Text
import com.bobyl.tv.data.LocalDataBackup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun usesTvBackupPicker(context: Context): Boolean =
    context.getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

/** An app-discovered storage root and one bounded path within it. */
@ConsistentCopyVisibility
internal data class BackupFileLocation private constructor(val root: File, val file: File, val depth: Int) {
    companion object {
        private const val MaxDepth = 12
        private const val ScanLimit = 2048
        private const val DisplayLimit = 150

        fun root(file: File): BackupFileLocation {
            val directory = file.canonicalFile
            require(directory.isDirectory)
            return BackupFileLocation(directory, directory, 0)
        }

        private fun isBackup(file: File): Boolean = file.name.endsWith(".${LocalDataBackup.Extension}", ignoreCase = true)
    }

    fun parent(): BackupFileLocation? = if (depth == 0) null
    else BackupFileLocation(root, checkNotNull(file.parentFile), depth - 1)

    fun children(action: BackupAction): List<BackupFileLocation> {
        val directory = checkedFile()
        require(directory.isDirectory)
        if (depth >= MaxDepth) return emptyList()
        val entries = if (Build.VERSION.SDK_INT >= 26) {
            Files.newDirectoryStream(directory.toPath()).use { paths -> paths.asSequence().take(ScanLimit).map { it.toFile() }.toList() }
        } else checkNotNull(directory.listFiles()).take(ScanLimit)
        return entries.mapNotNull { entry ->
            val child = BackupFileLocation(root, entry, depth + 1)
            runCatching {
                val safe = child.checkedFile()
                child.takeIf { safe.isDirectory || action == BackupAction.Import && safe.isFile && isBackup(safe) }
            }.getOrNull()
        }.sortedWith(compareBy({ it.file.isDirectory }, { it.file.name.lowercase(Locale.ROOT) }))
            .take(DisplayLimit)
    }

    fun canSave(): Boolean = runCatching { checkedFile().let { it.isDirectory && it.canWrite() } }.getOrDefault(false)

    fun <T> read(block: (InputStream) -> T): T {
        val source = checkedFile()
        require(source.isFile && isBackup(source))
        return if (Build.VERSION.SDK_INT >= 26) {
            val path = source.toPath()
            require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use(block)
        } else {
            val descriptor = Os.open(source.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
            try {
                require(OsConstants.S_ISREG(Os.fstat(descriptor).st_mode))
                FileInputStream(descriptor).use(block)
            } finally { Os.close(descriptor) }
        }
    }

    fun save(bytes: ByteArray): String {
        require(canSave())
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        for (attempt in 0..99) {
            val suffix = if (attempt == 0) "" else "-$attempt"
            val name = "Bobyl-TV-$stamp$suffix.${LocalDataBackup.Extension}"
            val destination = BackupFileLocation(root, File(file, name), depth + 1).checkedFile()
            if (Build.VERSION.SDK_INT >= 26) {
                val output = try {
                    Files.newOutputStream(destination.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS)
                } catch (_: FileAlreadyExistsException) { continue }
                writeNewFile(destination) { output.use { it.write(bytes) } }
            } else {
                val descriptor = try {
                    Os.open(destination.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                        OsConstants.S_IRUSR or OsConstants.S_IWUSR)
                } catch (failure: ErrnoException) {
                    if (failure.errno == OsConstants.EEXIST) continue
                    throw failure
                }
                writeNewFile(destination) {
                    try { FileOutputStream(descriptor).use { it.write(bytes) } }
                    finally { Os.close(descriptor) }
                }
            }
            return name
        }
        error("No free backup filename")
    }

    private inline fun writeNewFile(destination: File, write: () -> Unit) {
        try { write() }
        catch (failure: Exception) {
            destination.delete()
            throw failure
        }
    }

    private fun checkedFile(): File {
        val canonical = file.canonicalFile
        require(root == root.canonicalFile && file == canonical &&
            (canonical == root || canonical.path.startsWith(root.path + File.separator)))
        return canonical
    }
}

private data class BackupStorageRoot(val label: String, val location: BackupFileLocation)
private data class BackupStorage(val roots: List<BackupStorageRoot>, val hasSharedAccess: Boolean)

@Suppress("DEPRECATION")
private fun backupStorage(context: Context): BackupStorage {
    val access = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
    else ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    val appFolder = context.getExternalFilesDir("backups")?.takeIf { (it.isDirectory || it.mkdirs()) && it.canWrite() }
        ?: File(context.filesDir, "backups").apply { mkdirs() }
    val roots = buildList {
        add(BackupStorageRoot("Папка приложения", BackupFileLocation.root(appFolder)))
        if (access && Build.VERSION.SDK_INT >= 30) {
            val volumes = context.getSystemService(StorageManager::class.java)?.storageVolumes.orEmpty()
            for (volume in volumes) {
                if (volume.state != Environment.MEDIA_MOUNTED && volume.state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                val directory = volume.directory ?: continue
                if (directory.canRead()) {
                    val label = if (volume.isPrimary) "Память устройства" else volume.getDescription(context)
                    add(BackupStorageRoot(label, BackupFileLocation.root(directory)))
                }
            }
        } else if (access) {
            val primary = Environment.getExternalStorageDirectory()
            if (primary.canRead()) add(BackupStorageRoot("Память устройства", BackupFileLocation.root(primary)))
            for (directory in context.getExternalFilesDirs(null).drop(1).filterNotNull()) {
                // Android's app directory has the public volume root four levels above "files".
                val volume = directory.parentFile?.parentFile?.parentFile?.parentFile ?: continue
                val state = Environment.getExternalStorageState(volume)
                if ((state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY) && volume.canRead()) {
                    add(BackupStorageRoot("Съёмный накопитель", BackupFileLocation.root(volume)))
                }
            }
        }
    }.distinctBy { it.location.root }
    return BackupStorage(roots, access)
}

private data class BackupFileRow(val label: String, val location: BackupFileLocation, val directory: Boolean)

@Composable
internal fun BackupFilePicker(action: BackupAction, dismiss: () -> Unit, select: (BackupFileLocation) -> Unit) {
    val context = LocalContext.current
    var folder by remember { mutableStateOf<BackupFileLocation?>(null) }
    var accessRevision by remember { mutableIntStateOf(0) }
    var accessError by remember { mutableStateOf("") }
    var storage by remember { mutableStateOf<BackupStorage?>(null) }
    var entries by remember { mutableStateOf<List<BackupFileRow>?>(null) }
    var listingError by remember { mutableStateOf("") }
    var canSave by remember { mutableStateOf(false) }
    val accessSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { accessRevision++ }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { accessRevision++ }
    LaunchedEffect(folder, accessRevision) {
        entries = null
        canSave = false
        listingError = ""
        try {
            val current = folder
            val (available, rows, writable) = withContext(Dispatchers.IO) {
                val discovered = backupStorage(context)
                if (current == null) Triple(discovered,
                    discovered.roots.map { BackupFileRow(it.label, it.location, directory = true) }, false)
                else Triple(discovered, current.children(action).map { BackupFileRow(it.file.name, it, it.file.isDirectory) },
                    action == BackupAction.Export && current.canSave())
            }
            storage = available
            entries = rows
            canSave = writable
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            entries = emptyList()
            listingError = "Папка недоступна."
        }
    }
    fun open(next: BackupFileLocation?) {
        if (folder == next) return
        entries = null
        canSave = false
        folder = next
    }
    fun back() {
        val current = folder
        if (current == null) dismiss() else open(current.parent())
    }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CinemaFocusFrameHost {
            val initialFocus = remember { FocusRequester() }
            val windowFocused = LocalWindowInfo.current.isWindowFocused
            val rows = entries
            LaunchedEffect(folder, rows, windowFocused) {
                if (windowFocused && rows != null) {
                    withFrameNanos { }
                    initialFocus.requestFocus()
                }
            }
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(Modifier.widthIn(max = 520.dp).fillMaxWidth()
                    .cinemaSurface(false, shape = RoundedCornerShape(CinemaStyle.PanelCorner)).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (action == BackupAction.Export) "Папка для копии" else "Файл копии",
                        color = CinemaStyle.Text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    folder?.let { current ->
                        Text(current.file.path, color = CinemaStyle.Muted, fontSize = 13.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    CinemaButtonFocusGroup {
                        if (rows == null) Text("Открываем папку…", color = CinemaStyle.Muted)
                        else if (rows.isEmpty()) Text(listingError.ifEmpty {
                            if (action == BackupAction.Export) "В этой папке нет вложенных папок." else "В этой папке нет копий Бобыль."
                        }, color = CinemaStyle.Muted)
                        else key(folder) {
                            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 228.dp).cinemaFilmViewport(),
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                itemsIndexed(rows) { index, row ->
                                    val modifier = Modifier.fillMaxWidth()
                                        .then(if (index == 0) Modifier.focusRequester(initialFocus) else Modifier)
                                    CinematicButton(row.label, false, modifier) {
                                        if (row.directory) open(row.location) else select(row.location)
                                    }
                                }
                            }
                        }
                        if (folder == null && storage?.hasSharedAccess == false) {
                            CinematicButton("Доступ к накопителям", false) {
                                accessError = ""
                                try {
                                    if (Build.VERSION.SDK_INT >= 30) {
                                        try {
                                            accessSettings.launch(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                Uri.parse("package:${context.packageName}")))
                                        } catch (_: Exception) {
                                            accessSettings.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                        }
                                    } else permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                } catch (_: Exception) { accessError = "Экран доступа недоступен." }
                            }
                        }
                        if (accessError.isNotEmpty()) Text(accessError, color = CinemaStyle.Error)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                            CinematicButton(if (folder == null) "Отмена" else "Назад", false,
                                if (rows.isNullOrEmpty() && !canSave) Modifier.focusRequester(initialFocus) else Modifier,
                                onClick = ::back)
                            if (canSave) CinematicButton("Сохранить здесь", true,
                                if (rows.isNullOrEmpty()) Modifier.focusRequester(initialFocus) else Modifier) {
                                folder?.let(select)
                            }
                        }
                    }
                }
            }
        }
    }
}
