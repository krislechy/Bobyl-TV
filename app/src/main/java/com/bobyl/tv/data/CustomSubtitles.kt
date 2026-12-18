package com.bobyl.tv.data

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.File

data class CustomSubtitle(val name: String, val uri: Uri)

class CustomSubtitles(private val context: Context) {
    companion object {
        const val RELATIVE_PATH = "Documents/Bobyl/Subtitles"
        fun supported(name: String) = CustomSubtitleFormat.supported(name)
        fun validId(id: String) = id.matches(Regex("[0-9]+"))
        internal fun filesForFilm(films: File, id: String): List<File> {
            if (!validId(id)) return emptyList()
            val film = File(films, id)
            if (!film.exists()) return emptyList()
            check(film.canonicalFile.parentFile == films.canonicalFile) { "Недопустимый путь субтитров" }
            val files = checkNotNull(film.listFiles()) { "Не удалось прочитать папку субтитров фильма" }
            return files.filter { it.isFile && supported(it.name) && it.canRead() && it.canonicalFile.parentFile == film.canonicalFile }
                .sortedBy { it.name.lowercase() }
        }
    }
    @Suppress("DEPRECATION")
    val root: File get() = File(Environment.getExternalStorageDirectory(), RELATIVE_PATH)
    fun hasAccess(): Boolean = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    suspend fun ensureDirectory(): File = runInterruptible(Dispatchers.IO) { ensureFilmsDirectory() }

    private fun ensureFilmsDirectory(): File {
        check(hasAccess()) { "Разрешите доступ к файлам для дополнительных субтитров в настройках Бобыля" }
        val directory = File(root, "films")
        if (!directory.isDirectory) directory.mkdirs()
        check(directory.isDirectory) { "Не удалось создать $RELATIVE_PATH/films" }
        return directory
    }

    @Suppress("DEPRECATION")
    internal suspend fun importFromUsb(): SubtitleUsbImportResult = runInterruptible(Dispatchers.IO) {
        check(hasAccess()) { "Разрешите доступ к файлам для импорта субтитров" }
        val drives = mountedRemovableRoots()
        if (drives.isEmpty()) return@runInterruptible SubtitleUsbImportResult(0, 0, 0, 0)
        val primary = Environment.getExternalStorageDirectory().canonicalFile
        val destination = File(primary, "$RELATIVE_PATH/films")
        check(destination.canonicalFile == destination) { "Недопустимый путь субтитров" }
        SubtitleUsbImport.copyFrom(drives, ensureFilmsDirectory())
    }

    @Suppress("DEPRECATION")
    private fun mountedRemovableRoots(): List<File> {
        fun isMounted(state: String) = state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY
        if (Build.VERSION.SDK_INT >= 30) {
            return context.getSystemService(StorageManager::class.java)?.storageVolumes.orEmpty()
                .filter { !it.isPrimary && it.isRemovable && !it.isEmulated && isMounted(it.state) }
                .mapNotNull { it.directory }
                .distinct()
        }
        // Older Android exposes paths only for volumes that have an app files directory.
        val primary = Environment.getExternalStorageDirectory().canonicalFile
        return context.getExternalFilesDirs(null).filterNotNull().mapNotNull { directory ->
            val files = directory.canonicalFile
            val volume = files.parentFile?.parentFile?.parentFile?.parentFile ?: return@mapNotNull null
            volume.takeIf {
                it != primary && File(it, "Android/data/${context.packageName}/files") == files &&
                    Environment.isExternalStorageRemovable(files) && !Environment.isExternalStorageEmulated(files) &&
                    isMounted(Environment.getExternalStorageState(files))
            }
        }.distinct()
    }
    suspend fun forFilm(id: String): List<CustomSubtitle> {
        if (!validId(id)) return emptyList()
        val films = ensureDirectory()
        val files = runInterruptible(Dispatchers.IO) { filesForFilm(films, id) }
        LocalFileIndex.customSubtitles(id, files)
        return files.map { CustomSubtitle(it.name, FileProvider.getUriForFile(context, "${context.packageName}.files", it)) }
    }
}
