package com.bobyl.tv.data

import android.app.Application
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.TemporaryFolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SubtitleUsbImportTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun importsOnlyMatchingRootFilesAndRepeatedImportsKeepSingleCopies() {
        val firstDrive = temporary.newFolder("usb-a")
        val secondDrive = temporary.newFolder("usb-b")
        val films = temporary.newFolder("films")
        val russian = File(firstDrive, "5104_Русский_полный.SRT").apply { writeText("первая строка") }
        File(firstDrive, "5104_Captions.vtt").writeText("WEBVTT")
        File(secondDrive, "880_English.ass").writeText("ass track")
        File(secondDrive, "880_Director.ssa").writeText("ssa track")
        File(firstDrive, "nested").mkdir()
        File(firstDrive, "nested/5104_Ignored.srt").writeText("nested")
        File(firstDrive, "wrong_Num.srt").writeText("bad id")
        File(firstDrive, "5104.SRT").writeText("missing separator")
        File(firstDrive, "5104_.srt").writeText("missing name")
        File(firstDrive, "5104_Title.srt.exe").writeText("bad extension")

        val drives = listOf(firstDrive, secondDrive)
        assertEquals(SubtitleUsbImportResult(2, 4, 0, 0), SubtitleUsbImport.copyFrom(drives, films))
        repeat(2) {
            assertEquals(SubtitleUsbImportResult(2, 0, 4, 0), SubtitleUsbImport.copyFrom(drives, films))
        }
        assertEquals(listOf("Captions.vtt", "Русский_полный.SRT"), CustomSubtitles.filesForFilm(films, "5104").map { it.name })
        assertEquals(listOf("Director.ssa", "English.ass"), CustomSubtitles.filesForFilm(films, "880").map { it.name })
        assertEquals("первая строка", File(films, "5104/Русский_полный.SRT").readText())
        assertTrue(russian.isFile)
        assertEquals(setOf("5104", "880"), films.list().orEmpty().toSet())
    }

    @Test fun existingTrackStaysIntactAndBlockedTargetDoesNotPreventOtherCopies() {
        val drive = temporary.newFolder("usb")
        val films = temporary.newFolder("films")
        val film = File(films, "5104").apply { mkdir() }
        File(film, "Stored.srt").writeText("keep")
        File(film, "Folder.srt").mkdir()
        val occupiedFilmPath = File(films, "880").apply { writeText("keep occupied film path") }
        File(drive, "5104_Stored.srt").writeText("do not replace")
        File(drive, "5104_Folder.srt").writeText("blocked")
        File(drive, "5104_New.vtt").writeText("copy")
        File(drive, "880_Blocked.srt").writeText("blocked")
        File(drive, "999_Continue.srt").writeText("another film")
        val result = SubtitleUsbImport.copyFrom(listOf(drive), films)
        assertEquals(SubtitleUsbImportResult(1, 2, 1, 2), result)
        assertEquals("keep", File(film, "Stored.srt").readText())
        assertEquals("copy", File(film, "New.vtt").readText())
        assertEquals("keep occupied film path", occupiedFilmPath.readText())
        assertEquals("another film", File(films, "999/Continue.srt").readText())
        assertTrue(File(film, "Folder.srt").isDirectory)
        assertEquals(setOf("Stored.srt", "Folder.srt", "New.vtt"), film.list().orEmpty().toSet())
    }

    @Test fun enforcesPlaybackLimitsWithoutLeavingPartialFiles() {
        val drive = temporary.newFolder("usb")
        val films = temporary.newFolder("films")
        val fullSize = File(films, "1").apply { mkdir() }
        val fullCount = File(films, "2").apply { mkdir() }
        repeat(4) { File(fullSize, "track-$it.srt").resize(4L * 1024 * 1024) }
        repeat(32) { File(fullCount, "track-$it.srt").writeText("old") }
        File(drive, "1_New.srt").writeText("no space")
        File(drive, "2_New.srt").writeText("no count")
        File(drive, "3_Large.srt").resize(4L * 1024 * 1024 + 1)
        File(drive, "4_Small.srt").writeText("copy")

        repeat(2) { pass ->
            val result = SubtitleUsbImport.copyFrom(listOf(drive), films)
            assertEquals(SubtitleUsbImportResult(1, 1 - pass, pass, 3), result)
        }
        assertEquals(4, fullSize.list().orEmpty().size)
        assertEquals(32, fullCount.list().orEmpty().size)
        assertFalse(File(films, "3").exists())
        assertEquals(listOf("Small.srt"), File(films, "4").list().orEmpty().toList())
    }

    @Test fun distinguishesNoDriveEmptyDriveAndUnreadableRoot() {
        val films = temporary.newFolder("films")
        val emptyDrive = temporary.newFolder("empty")
        val removedDrive = File(emptyDrive.parentFile, "removed")
        assertEquals(SubtitleUsbImportResult(0, 0, 0, 0), SubtitleUsbImport.copyFrom(emptyList(), films))
        assertEquals(SubtitleUsbImportResult(1, 0, 0, 0), SubtitleUsbImport.copyFrom(listOf(emptyDrive), films))
        assertEquals(SubtitleUsbImportResult(1, 0, 0, 1), SubtitleUsbImport.copyFrom(listOf(removedDrive), films))
        assertTrue(films.list().orEmpty().isEmpty())
    }

    @Test fun concurrentImportPublishesOneCompleteCopy() {
        val drive = temporary.newFolder("usb")
        val films = temporary.newFolder("films")
        val contents = "subtitle data"
        File(drive, "5104_Track.srt").writeText(contents)
        val ready = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val results = List(2) {
                workers.submit<SubtitleUsbImportResult> {
                    ready.await()
                    SubtitleUsbImport.copyFrom(listOf(drive), films)
                }
            }
            ready.countDown()
            val copies = results.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, copies.sumOf { it.imported })
            assertEquals(1, copies.sumOf { it.alreadyPresent })
            assertEquals(0, copies.sumOf { it.failed })
            assertEquals(contents, File(films, "5104/Track.srt").readText())
            assertEquals(listOf("Track.srt"), File(films, "5104").list().orEmpty().toList())
        } finally {
            ready.countDown()
            workers.shutdownNow()
        }
    }

    private fun File.resize(length: Long) {
        RandomAccessFile(this, "rw").use { it.setLength(length) }
    }
}
