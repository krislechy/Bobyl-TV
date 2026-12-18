package com.bobyl.tv.data

import java.io.BufferedInputStream
import java.io.InputStream

private const val HeaderLimit = 8192
private const val EndOfHeaders = 0x0D0A0D0A

internal sealed interface LoopbackHttpRequest {
    data class Complete(val method: String, val path: String?) : LoopbackHttpRequest {
        val isRead: Boolean get() = method == "GET" || method == "HEAD"
    }

    data object HeaderLimitReached : LoopbackHttpRequest
}

internal fun readLoopbackHttpRequest(source: InputStream): LoopbackHttpRequest? {
    val input = BufferedInputStream(source)
    val requestLine = StringBuilder()
    var ending = 0
    var requestLineComplete = false
    repeat(HeaderLimit) {
        val next = input.read()
        if (next < 0) return null
        ending = (ending shl 8) or next
        if (!requestLineComplete) {
            requestLine.append(next.toChar())
            requestLineComplete = (ending and 0xFFFF) == 0x0D0A
        }
        if (ending == EndOfHeaders) {
            val parts = requestLine.substring(0, requestLine.length - 2).split(' ', limit = 3)
            return LoopbackHttpRequest.Complete(parts[0], parts.getOrNull(1))
        }
    }
    return LoopbackHttpRequest.HeaderLimitReached
}
