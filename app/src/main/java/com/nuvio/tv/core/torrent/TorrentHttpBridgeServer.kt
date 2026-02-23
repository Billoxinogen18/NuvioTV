package com.nuvio.tv.core.torrent

import android.os.SystemClock
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URLConnection
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

internal data class TorrentBridgeDescriptor(
    val key: String,
    val file: File,
    val totalBytes: Long,
    val availableBytesProvider: () -> Long,
    val completedProvider: () -> Boolean,
    val validProvider: () -> Boolean
) {
    @Volatile
    private var cachedAvailableBytes: Long = 0L

    @Volatile
    private var lastProgressPollMs: Long = 0L

    fun availableBytes(): Long {
        val now = SystemClock.elapsedRealtime()
        if (now - lastProgressPollMs < 250L) {
            return cachedAvailableBytes.coerceIn(0L, totalBytes)
        }
        lastProgressPollMs = now
        cachedAvailableBytes = availableBytesProvider().coerceIn(0L, totalBytes)
        return cachedAvailableBytes
    }

    fun isComplete(): Boolean = completedProvider() || availableBytes() >= totalBytes
    fun isValid(): Boolean = validProvider()
}

internal class TorrentHttpBridgeServer : NanoHTTPD("127.0.0.1", 0) {
    private val descriptors = ConcurrentHashMap<String, TorrentBridgeDescriptor>()

    @Synchronized
    fun ensureStarted() {
        if (isAlive) return
        start(SOCKET_READ_TIMEOUT, false)
    }

    fun register(descriptor: TorrentBridgeDescriptor): String {
        ensureStarted()
        descriptors[descriptor.key] = descriptor
        return "http://127.0.0.1:$listeningPort/torrent/${descriptor.key}"
    }

    fun unregister(key: String?) {
        if (key.isNullOrBlank()) return
        descriptors.remove(key)
    }

    fun clear() {
        descriptors.clear()
    }

    @Synchronized
    fun shutdownIfIdle() {
        if (descriptors.isNotEmpty()) return
        if (isAlive) {
            stop()
        }
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.method != Method.GET && session.method != Method.HEAD) {
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "Method not allowed")
        }
        val uri = session.uri ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing URI")
        if (!uri.startsWith("/torrent/")) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
        val key = URLDecoder.decode(uri.removePrefix("/torrent/"), StandardCharsets.UTF_8.name())
        val descriptor = descriptors[key]
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Unknown stream")

        val total = descriptor.totalBytes.coerceAtLeast(0L)
        if (total <= 0L) {
            return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "Metadata not ready")
        }

        val rangeHeader = session.headers["range"]
        val (start, endInclusive, partial) = parseRange(rangeHeader, total)
        val contentLength = max(0L, endInclusive - start + 1L)
        val mime = URLConnection.guessContentTypeFromName(descriptor.file.name) ?: "video/mp4"

        val stream = ProgressiveTorrentInputStream(
            descriptor = descriptor,
            start = start,
            endInclusive = endInclusive
        )

        val response = newFixedLengthResponse(
            if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
            mime,
            stream as InputStream,
            contentLength
        )
        response.addHeader("Accept-Ranges", "bytes")
        if (partial) {
            response.addHeader("Content-Range", "bytes $start-$endInclusive/$total")
        }
        response.addHeader("Connection", "keep-alive")
        return response
    }

    private fun parseRange(rangeHeader: String?, total: Long): Triple<Long, Long, Boolean> {
        if (rangeHeader.isNullOrBlank() || !rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            return Triple(0L, total - 1L, false)
        }

        val value = rangeHeader.removePrefix("bytes=").trim()
        val parts = value.split("-", limit = 2)
        val start = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val end = parts.getOrNull(1)?.toLongOrNull() ?: (total - 1L)
        val fixedStart = start.coerceIn(0L, total - 1L)
        val fixedEnd = end.coerceIn(fixedStart, total - 1L)
        return Triple(fixedStart, fixedEnd, true)
    }

    private class ProgressiveTorrentInputStream(
        private val descriptor: TorrentBridgeDescriptor,
        start: Long,
        private val endInclusive: Long
    ) : InputStream() {
        private val raf = RandomAccessFile(descriptor.file, "r")
        private var position = start

        init {
            raf.seek(start)
        }

        override fun read(): Int {
            val single = ByteArray(1)
            val read = read(single, 0, 1)
            return if (read <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length <= 0) return 0
            if (position > endInclusive) return -1

            val waitStart = SystemClock.elapsedRealtime()
            while (true) {
                val available = descriptor.availableBytes()
                if (position < available) {
                    val maxReadable = min(
                        length.toLong(),
                        min(available - position, endInclusive - position + 1L)
                    ).toInt()
                    if (maxReadable <= 0) {
                        if (position > endInclusive) return -1
                        continue
                    }
                    val read = raf.read(buffer, offset, maxReadable)
                    if (read > 0) {
                        position += read
                        return read
                    }
                    if (descriptor.isComplete()) return -1
                } else if (descriptor.isComplete()) {
                    return -1
                } else if (!descriptor.isValid()) {
                    throw IOException("Torrent handle became invalid")
                }

                if (SystemClock.elapsedRealtime() - waitStart > STALL_TIMEOUT_MS) {
                    throw IOException("Torrent stream stalled waiting for data")
                }
                Thread.sleep(POLL_INTERVAL_MS)
            }
        }

        override fun close() {
            raf.close()
            super.close()
        }

        companion object {
            private const val POLL_INTERVAL_MS = 120L
            private const val STALL_TIMEOUT_MS = 60_000L
        }
    }
}
