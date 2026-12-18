package com.bobyl.tv

import android.app.Application
import android.app.Service
import android.os.Looper
import com.bobyl.tv.data.EpisodeRelay
import com.bobyl.tv.data.LocalSubtitleServer
import java.net.URL
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class EpisodeRelayServiceTest {
    @After fun closeResources() {
        EpisodeRelayService.closeSession()
    }

    @Test fun notificationStopClosesTheForegroundSession() {
        val relay = installRelay()
        val controller = Robolectric.buildService(EpisodeRelayService::class.java).create()
        val service = controller.get()
        val shadow = shadowOf(service)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 17))
        assertTrue(shadow.isLastForegroundNotificationAttached)
        val stopAction = shadow.lastForegroundNotification.actions.single()
        val stopIntent = shadowOf(stopAction.actionIntent).savedIntent
        assertEquals("stop", stopIntent.action)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(stopIntent, 0, 18))
        assertTrue(shadow.isStoppedBySelf)
        assertEquals(18, shadow.stopSelfId)
        controller.destroy()
        assertNull(EpisodeRelayService.relay)
        assertFalse(acceptsConnections(relay.urls.getValue("1")))
    }

    @Test fun lateDestroyDoesNotCloseResourcesPublishedForTheNextSession() {
        installRelay()
        val oldController = Robolectric.buildService(EpisodeRelayService::class.java).create().startCommand(0, 20)
        EpisodeRelayService.closeSession()
        val replacement = installRelay()
        val subtitles = LocalSubtitleServer(listOf("test.srt" to "synthetic subtitles".toByteArray()))
        EpisodeRelayService.subtitleServer = subtitles

        oldController.destroy()
        assertSame(replacement, EpisodeRelayService.relay)
        assertSame(subtitles, EpisodeRelayService.subtitleServer)
        assertTrue(acceptsConnections(replacement.urls.getValue("1")))
        assertTrue(acceptsConnections(subtitles.urls.single()))

        Robolectric.buildService(EpisodeRelayService::class.java).create().startCommand(0, 21).destroy()
        assertNull(EpisodeRelayService.relay)
        assertNull(EpisodeRelayService.subtitleServer)
        assertFalse(acceptsConnections(replacement.urls.getValue("1")))
        assertFalse(acceptsConnections(subtitles.urls.single()))
    }

    @Test fun expiryAppliesToTheLastStartAndRestartsTheTimeout() {
        installRelay()
        val controller = Robolectric.buildService(EpisodeRelayService::class.java).create().startCommand(0, 30)
        val shadowService = shadowOf(controller.get())
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofHours(5))

        controller.startCommand(0, 31)
        main.idleFor(Duration.ofHours(1))
        assertFalse(shadowService.isStoppedBySelf)
        main.idleFor(Duration.ofHours(5))
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(31, shadowService.stopSelfId)
        controller.destroy()
        assertNull(EpisodeRelayService.relay)
    }

    @Test fun removingTheTaskStopsTheService() {
        installRelay()
        val controller = Robolectric.buildService(EpisodeRelayService::class.java).create().startCommand(0, 40)
        val service = controller.get()
        service.onTaskRemoved(null)
        assertTrue(shadowOf(service).isStoppedBySelf)
        controller.destroy()
        assertNull(EpisodeRelayService.relay)
    }

    private fun installRelay() = EpisodeRelay(listOf("1")) { "https://example.org/fixture.mp4" }
        .also { EpisodeRelayService.relay = it }

    private fun acceptsConnections(url: String): Boolean = try {
        val port = URL(url).port
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 1000) }
        true
    } catch (_: java.net.ConnectException) {
        false
    }
}
