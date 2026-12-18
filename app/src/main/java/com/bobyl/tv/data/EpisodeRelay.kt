package com.bobyl.tv.data

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal val EpisodeSourceTtlNanos = TimeUnit.SECONDS.toNanos(60)
private val SubtitleExtensions = setOf("srt", "ass", "ssa", "vtt")

/** Loopback-only, session-scoped redirect server. Never forwards account cookies to players. */
class EpisodeRelay(
    val episodes: List<String>,
    private val resolveSubtitle: ((String) -> String?)? = null,
    private val resolve: (String) -> String,
) : AutoCloseable {
    private val token = UUID.randomUUID().toString()
    init { require(episodes.isNotEmpty() && episodes.all { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' } }) }
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    private val origin = "http://127.0.0.1:${server.localPort}"
    private val routePrefix = "/$token/"
    private val workers = Executors.newFixedThreadPool(3)
    // MX probes several adjacent subtitle extensions concurrently.
    private val slots = Semaphore(32)
    private val sockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private class Resolution {
        var video: CachedUrl<String>? = null
        var subtitle: CachedUrl<String?>? = null
    }
    private data class CachedUrl<T>(val storedAt: Long, val url: T) {
        fun fresh(): Boolean = System.nanoTime() - storedAt < EpisodeSourceTtlNanos
    }
    private val resolutions = ConcurrentHashMap(episodes.associateWith { Resolution() })
    private val knownUrls = ConcurrentHashMap<String, String>()
    val urls = episodes.associateWith { "$origin$routePrefix$it.mp4" }
    fun subtitleUrl(episode: String, source: String): String {
        require(episode in urls)
        return urls.getValue(episode).removeSuffix("mp4") + subtitleExtension(source)
    }
    private fun subtitleExtension(source: String): String = java.net.URI(source).path.orEmpty()
        .substringAfterLast('.', "srt").lowercase().takeIf { it in SubtitleExtensions } ?: "srt"
    init {
        Thread({
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                if (!slots.tryAcquire()) { socket.close(); continue }
                sockets.add(socket)
                try { workers.execute {
                    try { serve(socket) } finally { sockets.remove(socket); runCatching { socket.close() }; slots.release() }
                } } catch (_: Exception) { sockets.remove(socket); runCatching { socket.close() }; slots.release() }
            }
        }, "Bobyl-episode-relay").apply { isDaemon = true; start() }
    }
    fun episodeFor(url: String?): String? {
        if (url == null) return null
        val localPrefix = "$origin$routePrefix"
        if (url.startsWith(localPrefix) && url.endsWith(".mp4")) {
            val episode = url.substring(localPrefix.length, url.length - 4)
            if (episode in urls) return episode
        }
        return knownUrls[url]
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val request = when (val read = readLoopbackHttpRequest(socket.getInputStream())) {
                is LoopbackHttpRequest.Complete -> read
                LoopbackHttpRequest.HeaderLimitReached -> { reply(socket, "431 Request Header Fields Too Large"); return }
                null -> return
            }
            if (!request.isRead) { reply(socket, "405 Method Not Allowed"); return }
            val name = request.path?.takeIf { it.startsWith(routePrefix) }?.removePrefix(routePrefix).orEmpty()
            val episode = name.substringBeforeLast('.', "")
            val extension = name.substringAfterLast('.', "")
            val resolution = resolutions[episode]
            if (resolution == null || (extension != "mp4" && extension !in SubtitleExtensions)) {
                reply(socket, "404 Not Found")
                return
            }
            if (extension != "mp4") {
                val subtitle = synchronized(resolution) {
                    val cached = resolution.subtitle?.takeIf { it.fresh() }
                    if (cached != null) cached.url else resolveSubtitle?.invoke(episode).also {
                        if (it != null) require(PlaybackParser.isMediaUrl(it) && '\r' !in it && '\n' !in it)
                        resolution.subtitle = CachedUrl(System.nanoTime(), it)
                    }
                }
                if (subtitle == null || extension != subtitleExtension(subtitle)) {
                    reply(socket, "404 Not Found"); return
                }
                reply(socket, "307 Temporary Redirect", "Location: $subtitle\r\n")
                return
            }
            // Coalesce MX's HEAD/GET and Range probes; expire URLs independently of catalog cache.
            val url = synchronized(resolution) {
                resolution.video?.takeIf { it.fresh() }?.url
                    ?: resolve(episode).also {
                        require(PlaybackParser.isMediaUrl(it) && '\r' !in it && '\n' !in it)
                        resolution.video = CachedUrl(System.nanoTime(), it)
                        knownUrls[it] = episode
                    }
            }
            reply(socket, "307 Temporary Redirect", "Location: $url\r\n")
        } catch (_: Exception) { runCatching { reply(socket, "502 Bad Gateway") } }
    }
    private fun reply(socket: Socket, status: String, headers: String = "") {
        socket.getOutputStream().apply {
            write(("HTTP/1.1 $status\r\n${headers}Cache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8))
            flush()
        }
    }
    override fun close() {
        server.close()
        workers.shutdownNow()
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        resolutions.clear()
        knownUrls.clear()
    }
}
