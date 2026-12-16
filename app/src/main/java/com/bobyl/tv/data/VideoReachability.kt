package com.bobyl.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

private enum class ProbeResult { Available, Uncertain, Unreachable }

/** Try another origin before retrying the same CDN with a different container. */
internal suspend fun resolveVideoTrack(track: MediaTrack): MediaTrack? {
    val originalHost = URI(track.url).host
    val backups = track.alternatives.sortedBy { URI(it).host.equals(originalHost, ignoreCase = true) }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
    var uncertain: MediaTrack? = null
    for (url in listOf(track.url) + backups) {
        currentCoroutineContext().ensureActive()
        if (System.nanoTime() >= deadline) break
        val candidate = if (url == track.url) track else track.copy(url = url, alternatives = emptyList())
        val connectLimit = if (url == track.url && backups.isNotEmpty()) 2500 else 8500
        when (probeVideo(url, deadline, connectLimit)) {
            ProbeResult.Available -> return candidate
            ProbeResult.Uncertain -> if (uncertain == null) uncertain = candidate
            ProbeResult.Unreachable -> Unit
        }
    }
    // Some servers reject the probe but accept the player's own request.
    return uncertain
}

private suspend fun probeVideo(url: String, deadline: Long, connectLimit: Int): ProbeResult {
    val callerContext = currentCoroutineContext()
    return runInterruptible(Dispatchers.IO) {
        var target = URI(url)
        repeat(5) {
            callerContext.ensureActive()
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).toInt()
            if (remainingMs < 2) return@runInterruptible ProbeResult.Unreachable
            if (!PlaybackParser.isMediaUrl(target.toString())) return@runInterruptible ProbeResult.Uncertain

            val redirect = try {
                val connection = (target.toURL().openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = minOf(connectLimit, remainingMs - minOf(1500, remainingMs / 2))
                    readTimeout = minOf(2500, remainingMs - connectTimeout)
                    useCaches = false
                    requestMethod = "GET"
                    setRequestProperty("Range", "bytes=0-0")
                }
                try {
                    when (connection.responseCode) {
                        200, 206 -> {
                            val mime = connection.contentType.orEmpty().substringBefore(';').trim()
                            if (mime.equals("text/html", true) || mime.equals("application/json", true)) {
                                return@runInterruptible ProbeResult.Uncertain
                            }
                            return@runInterruptible ProbeResult.Available
                        }
                        301, 302, 303, 307, 308 -> connection.getHeaderField("Location")
                        else -> null
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (failure: IOException) {
                return@runInterruptible when (failure) {
                    is SocketTimeoutException, is UnknownHostException, is ConnectException,
                    is NoRouteToHostException -> ProbeResult.Unreachable
                    else -> ProbeResult.Uncertain
                }
            }
            if (redirect.isNullOrBlank()) return@runInterruptible ProbeResult.Uncertain
            target = try { target.resolve(redirect) } catch (_: IllegalArgumentException) {
                return@runInterruptible ProbeResult.Uncertain
            }
        }
        ProbeResult.Uncertain
    }
}
