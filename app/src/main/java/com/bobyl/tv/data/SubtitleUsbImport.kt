package com.bobyl.tv.data

import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.concurrent.CancellationException

internal data class SubtitleUsbImportResult(
    val drives: Int,
    val imported: Int,
    val alreadyPresent: Int,
    val failed: Int,
)

internal object SubtitleUsbImport {
    // The external-player subtitle server uses the same limits for a film's snapshot.
    private const val MaxTracks = 32
    private const val MaxTrackBytes = 4L * 1024 * 1024
    private const val MaxFilmBytes = 16L * 1024 * 1024

    @Synchronized
    fun copyFrom(drives: List<File>, films: File): SubtitleUsbImportResult {
        var imported = 0
        var alreadyPresent = 0
        var failed = 0
        val targetRoot = films.canonicalFile
        for (drive in drives) {
            checkInterrupted()
            val entries = try {
                drive.canonicalFile.listFiles()
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
            if (entries == null) {
                failed++
                continue
            }
            for (source in entries.sortedBy { it.name }) {
                checkInterrupted()
                val split = source.name.indexOf('_')
                if (split <= 0) continue
                val id = source.name.substring(0, split)
                val name = source.name.substring(split + 1)
                if (!CustomSubtitles.validId(id) || !CustomSubtitles.supported(name) ||
                    name.substringBeforeLast('.').isBlank() || name.any { it == '\\' || it.isISOControl() }) continue
                try {
                    if (source != source.canonicalFile || !source.isFile) continue
                    if (copyTrack(source, targetRoot, id, name)) imported++ else alreadyPresent++
                } catch (_: IOException) {
                    failed++
                } catch (_: SecurityException) {
                    failed++
                }
            }
        }
        return SubtitleUsbImportResult(drives.size, imported, alreadyPresent, failed)
    }

    /** A partial copy has an unsupported extension and is removed before we return. */
    private fun copyTrack(source: File, films: File, id: String, name: String): Boolean {
        val directory = File(films, id)
        if (directory.canonicalFile != directory) throw IOException("Invalid subtitle directory")
        if (directory.exists() && !directory.isDirectory) throw IOException("Subtitle directory path is occupied")
        val target = File(directory, name)
        if (target.canonicalFile != target) throw IOException("Invalid subtitle path")
        if (target.isFile) return false
        if (target.exists()) throw IOException("Subtitle path is occupied")

        val tracks = try {
            CustomSubtitles.filesForFilm(films, id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            throw IOException("Could not read subtitle directory", failure)
        }
        val bytesAvailable = minOf(MaxTrackBytes, MaxFilmBytes - tracks.sumOf { it.length() })
        if (tracks.size >= MaxTracks || source.length() > bytesAvailable) throw IOException("Subtitle limit exceeded")
        if (!directory.isDirectory) directory.mkdirs()
        if (!directory.isDirectory) throw IOException("Could not create subtitle directory")
        val temporary = File.createTempFile(".bobyl-subtitle-", ".tmp", directory)
        try {
            source.inputStream().use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var copied = 0L
                    while (true) {
                        checkInterrupted()
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > bytesAvailable) throw IOException("Subtitle limit exceeded")
                        output.write(buffer, 0, count)
                    }
                }
            }
            checkInterrupted()
            if (target.isFile) return false
            if (target.canonicalFile != target || target.exists()) throw IOException("Subtitle path is occupied")
            if (Build.VERSION.SDK_INT >= 26) {
                try { Files.move(temporary.toPath(), target.toPath()) }
                catch (_: FileAlreadyExistsException) {
                    if (target.isFile && target.canonicalFile == target) return false
                    throw IOException("Subtitle path is occupied")
                }
            } else if (!temporary.renameTo(target)) {
                throw IOException("Could not save subtitle")
            }
            return true
        } finally {
            temporary.delete()
        }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }
}
