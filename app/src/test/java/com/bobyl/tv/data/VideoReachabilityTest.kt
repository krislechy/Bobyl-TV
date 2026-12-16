package com.bobyl.tv.data

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

class VideoReachabilityTest {
    @Test fun keepsValidAlternativesWithinOneQuality() {
        val track = PlaybackParser.tracks("[720p]https://a.test/a or https://b.test/b or " +
            "https://a.test/c or https://b.test/d or file:///bad or https://b.test/b,[480p]https://a.test/e").first()
        assertEquals("https://b.test/b", track.url)
        assertEquals(listOf("https://a.test/a", "https://a.test/c", "https://b.test/d"), track.alternatives)
    }

    @Test fun followsRedirectAndOnlyUsesBackupOnFailure() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val closedPort = ServerSocket(0).use { it.localPort }
        val backups = AtomicInteger()
        server.createContext("/challenge") {
            it.responseHeaders.add("Content-Type", "text/html; charset=UTF-8")
            it.sendResponseHeaders(200, -1)
            it.close()
        }
        server.createContext("/redirect") {
            it.responseHeaders.add("Location", "http://127.0.0.1:$closedPort/file")
            it.sendResponseHeaders(302, -1)
            it.close()
        }
        server.createContext("/ok") {
            backups.incrementAndGet()
            it.sendResponseHeaders(206, -1)
            it.close()
        }
        server.start()
        try {
            val track = MediaTrack("720p", "$base/redirect", listOf("$base/ok"))
            assertNull(resolveVideoTrack(track.copy(alternatives = emptyList())))
            assertEquals("$base/ok", resolveVideoTrack(track)?.url)
            assertEquals(1, backups.get())
            val healthy = MediaTrack("720p", "$base/ok", listOf("$base/ok?backup"))
            assertEquals(healthy, resolveVideoTrack(healthy))
            assertEquals(2, backups.get())
            assertEquals("$base/ok", resolveVideoTrack(track.copy(url = "$base/challenge"))?.url)
            assertEquals(3, backups.get())
        } finally {
            server.stop(0)
        }
    }
}
