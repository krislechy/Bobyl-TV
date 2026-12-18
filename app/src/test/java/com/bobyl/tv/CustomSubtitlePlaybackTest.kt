package com.bobyl.tv

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import com.bobyl.tv.data.CustomSubtitle
import com.bobyl.tv.data.CustomSubtitles
import com.bobyl.tv.data.LocalSubtitleServer
import com.bobyl.tv.data.MediaTrack
import com.bobyl.tv.data.SubtitleUsbImport
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CustomSubtitlePlaybackTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @get:Rule val temporary = TemporaryFolder()

    private fun track(name: String, bytes: ByteArray): CustomSubtitle {
        val uri = Uri.parse("content://subtitle-fixture/$name")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(bytes))
        return CustomSubtitle(name, uri)
    }

    @Test fun everyLocalTrackBecomesReadableHttpAndPreservesSelectedServerTrack() = runBlocking {
        val formats = listOf("Русский.srt", "English.ASS", "another.ssa", "captions.vtt")
        val contents = formats.map { "Original UTF-8 $it\nПривет!".toByteArray() }
        val tracks = formats.mapIndexed { index, name -> track(name, contents[index]) }
        var owned: LocalSubtitleServer? = null
        try {
            val prepared = prepareCustomSubtitlePlayback(context, tracks) { owned = it }
            assertEquals(formats, prepared.map { it.name })
            assertEquals(tracks.size, prepared.size)
            assertTrue(prepared.all { it.uri.scheme == "http" && it.uri.host == "127.0.0.1" })
            prepared.forEachIndexed { index, subtitle ->
                val connection = URL(subtitle.uri.toString()).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = 2000
                    connection.readTimeout = 2000
                    assertEquals(200, connection.responseCode)
                    assertArrayEquals(contents[index], connection.inputStream.use { it.readBytes() })
                } finally { connection.disconnect() }
            }
            val selected = Uri.parse("https://server.example/original.srt")
            val intent = Intent().apply {
                putExtra("subs", arrayOf<android.os.Parcelable>(selected))
                putExtra("subs.enable", arrayOf<android.os.Parcelable>(selected))
                putExtra("subs.name", arrayOf("Original"))
                putExtra("subs.filename", arrayOf("original.srt"))
            }
            appendCustomSubtitles(intent, prepared)
            assertEquals(listOf(selected) + prepared.map { it.uri }, intent.getParcelableArrayExtra("subs")!!.toList())
            assertEquals(listOf(selected), intent.getParcelableArrayExtra("subs.enable")!!.toList())
            assertEquals(listOf("original.srt") + formats, intent.getStringArrayExtra("subs.filename")!!.toList())
            assertEquals("Original", intent.getStringArrayExtra("subs.name")!!.first())
        } finally { owned?.close() }
    }

    @Test fun importedTrackReachesMxIntentAndKeepsSelectedServerSubtitle() = runBlocking {
        val drive = temporary.newFolder("usb")
        val films = temporary.newFolder("films")
        val filename = "Русский_полный.SRT"
        val content = "1\n00:00:00,000 --> 00:00:01,000\nПривет!".toByteArray()
        File(drive, "5104_$filename").writeBytes(content)
        File(drive, "880_Other.vtt").writeText("WEBVTT")
        assertEquals(2, SubtitleUsbImport.copyFrom(listOf(drive), films).imported)

        val tracks = CustomSubtitles.filesForFilm(films, "5104").map { file ->
            val uri = Uri.parse("content://subtitle-fixture/${Uri.encode(file.name)}")
            shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { file.inputStream() }
            CustomSubtitle(file.name, uri)
        }
        assertEquals(listOf(filename), tracks.map { it.name })
        val mx = "com.mxtech.videoplayer.ad"
        val component = ComponentName(mx, "$mx.ActivityScreen")
        val stream = MediaTrack("1080p", "https://media.example/video.mp4")
        val selected = MediaTrack("Server", "https://media.example/selected.srt")
        val mxIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse(stream.url), "video/*").setPackage(mx).setComponent(component)
        val mxActivity = ActivityInfo().apply {
            packageName = mx
            name = component.className
            enabled = true
            exported = true
            applicationInfo = ApplicationInfo().apply {
                packageName = mx
                enabled = true
                flags = ApplicationInfo.FLAG_INSTALLED
            }
        }
        val packages = shadowOf(context.packageManager)
        packages.addOrUpdateActivity(mxActivity)
        packages.addResolveInfoForIntent(mxIntent, ResolveInfo().apply {
            isDefault = true
            activityInfo = mxActivity
        })

        var owned: LocalSubtitleServer? = null
        try {
            val prepared = prepareCustomSubtitlePlayback(context, tracks) { owned = it }
            val intent = externalVideoIntent(context, stream, selected, "Test film", mx, customSubtitles = prepared)
            val selectedUri = Uri.parse(selected.url)
            val local = prepared.single().uri
            assertEquals(component, intent.component)
            assertEquals(Uri.parse(stream.url), intent.data)
            assertEquals(listOf(selectedUri, local), intent.getParcelableArrayExtra("subs")!!.toList())
            assertEquals(listOf(selectedUri), intent.getParcelableArrayExtra("subs.enable")!!.toList())
            assertEquals(listOf("Server", filename), intent.getStringArrayExtra("subs.filename")!!.toList())
            val connection = URL(local.toString()).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 2000
                connection.readTimeout = 2000
                assertEquals(200, connection.responseCode)
                assertArrayEquals(content, connection.inputStream.use { it.readBytes() })
            } finally { connection.disconnect() }
        } finally { owned?.close() }
    }

    @Test fun noTracksDoesNotStartOrAdoptAServer() = runBlocking {
        assertTrue(prepareCustomSubtitlePlayback(context, emptyList()) { error("No server expected") }.isEmpty())
    }

    @Test fun tooManyTracksFailsBeforeAdoption() = runBlocking {
        val tracks = List(33) { CustomSubtitle("$it.srt", Uri.parse("content://subtitle-fixture/$it")) }
        try {
            prepareCustomSubtitlePlayback(context, tracks) { error("Must not adopt an invalid set") }
            fail("The entire oversized set must fail explicitly")
        } catch (expected: IllegalStateException) { assertTrue(expected.message!!.contains("32")) }
    }

    @Test fun tooLargeTrackFailsBeforeAdoption() = runBlocking {
        val large = track("large.srt", ByteArray(4 * 1024 * 1024 + 1))
        try {
            prepareCustomSubtitlePlayback(context, listOf(large)) { error("Must not adopt an invalid set") }
            fail("Oversized track must fail explicitly")
        } catch (expected: IllegalStateException) { assertTrue(expected.message!!.contains("большие")) }
    }

    @Test fun adoptionFailureClosesTheActualSubtitleServer() = runBlocking {
        var created: LocalSubtitleServer? = null
        try {
            prepareCustomSubtitlePlayback(context, listOf(track("test.srt", byteArrayOf(1)))) {
                created = it
                error("adoption failed")
            }
            fail("Adoption must fail")
        } catch (expected: IllegalStateException) { assertEquals("adoption failed", expected.message) }
        val url = checkNotNull(created).urls.single()
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 1000
            connection.readTimeout = 1000
            try { connection.inputStream.close(); fail("Unadopted server must be closed") }
            catch (_: java.io.IOException) { }
        } finally { connection.disconnect(); created?.close() }
    }
}
