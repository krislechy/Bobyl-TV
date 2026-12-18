package com.bobyl.tv.data

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** Session snapshots only: no directory traversal, filesystem access or upstream requests. */
class LocalSubtitleServer private constructor(files: List<Pair<String, ByteArray>>, copyBytes: Boolean) : AutoCloseable {
    constructor(files: List<Pair<String, ByteArray>>) : this(files, copyBytes = true)

    companion object {
        /** Takes ownership of freshly read arrays that the caller no longer needs. */
        internal fun fromOwnedSnapshots(files: List<Pair<String, ByteArray>>): LocalSubtitleServer =
            LocalSubtitleServer(files, copyBytes = false)
    }

    init {
        require(files.isNotEmpty() && files.size <= 32)
        require(files.all { CustomSubtitleFormat.supported(it.first) && it.second.size <= 4 * 1024 * 1024 })
        require(files.sumOf { it.second.size.toLong() } <= 16 * 1024 * 1024)
    }
    private val token = UUID.randomUUID().toString()
    private val paths = files.mapIndexed { i, file -> "/$token/$i.${file.first.substringAfterLast('.').lowercase()}" }
    private val content = paths.zip(files.map { (_, bytes) -> if (copyBytes) bytes.copyOf() else bytes }).toMap()
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val urls = paths.map { "http://127.0.0.1:${server.localPort}$it" }
    private val workers = Executors.newFixedThreadPool(2)
    private val slots = Semaphore(16)
    private val sockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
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
        }, "Bobyl-local-subtitles").apply { isDaemon = true; start() }
    }
    private fun serve(socket: Socket) {
        runCatching {
            socket.soTimeout = 5000
            val parsed = readLoopbackHttpRequest(socket.getInputStream()) ?: return
            val request = parsed as? LoopbackHttpRequest.Complete
            val path = request?.path
            val bytes = content[path]
            val status = when {
                request == null -> "431 Request Header Fields Too Large"
                !request.isRead -> "405 Method Not Allowed"
                bytes == null -> "404 Not Found"
                else -> "200 OK"
            }
            val body = if (status == "200 OK") bytes!! else ByteArray(0)
            val mime = if (path?.endsWith(".vtt") == true) "text/vtt" else "text/plain"
            socket.getOutputStream().apply {
                write(("HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                if (request?.method != "HEAD") write(body)
                flush()
            }
        }
    }
    override fun close() {
        server.close()
        workers.shutdownNow()
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}

internal object CustomSubtitleFormat {
    fun supported(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("srt", "ass", "ssa", "vtt")
}
