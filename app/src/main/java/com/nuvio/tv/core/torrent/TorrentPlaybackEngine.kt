package com.nuvio.tv.core.torrent

import android.content.Context
import android.os.Environment
import com.frostwire.jlibtorrent.Priority
import com.frostwire.jlibtorrent.SessionHandle
import com.frostwire.jlibtorrent.SessionManager
import com.frostwire.jlibtorrent.SessionParams
import com.frostwire.jlibtorrent.SettingsPack
import com.frostwire.jlibtorrent.Sha1Hash
import com.frostwire.jlibtorrent.TorrentFlags
import com.frostwire.jlibtorrent.TorrentHandle
import com.frostwire.jlibtorrent.TorrentInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min

data class TorrentPlaybackResolution(
    val playbackUrl: String,
    val bridgeKey: String,
    val selectedFileIdx: Int,
    val totalBytes: Long,
    val availableBytes: Long
)

@Singleton
class TorrentPlaybackEngine @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val lock = Mutex()
    private val bridgeServer = TorrentHttpBridgeServer()
    private var sessionManager: SessionManager? = null
    private val handleByInfoHash = ConcurrentHashMap<String, TorrentHandle>()
    private val playbackEntries = ConcurrentHashMap<String, PlaybackEntry>()
    private val torrentsDir by lazy {
        val root = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        File(root, "torrent-stream-cache").apply { mkdirs() }
    }

    suspend fun resolvePlayback(
        infoHash: String,
        requestedFileIdx: Int?,
        sources: List<String>?
    ): TorrentPlaybackResolution = withContext(Dispatchers.IO) {
        val normalizedInfoHash = normalizeInfoHash(infoHash)
        val manager = ensureSessionManager()
        val handle = ensureTorrentHandle(
            manager = manager,
            infoHash = normalizedInfoHash,
            sources = sources
        )

        val torrentInfo = waitForMetadata(handle)
        val selectedFileIdx = pickTargetFileIndex(torrentInfo, requestedFileIdx)
        configureFileSelection(handle, torrentInfo, selectedFileIdx)

        val files = torrentInfo.files()
        val totalBytes = files.fileSize(selectedFileIdx).coerceAtLeast(0L)
        if (totalBytes <= 0L) {
            throw IllegalStateException("Torrent file metadata has invalid size")
        }

        val relativePath = files.filePath(selectedFileIdx)
        val targetFile = File(torrentsDir, relativePath).canonicalFile
        targetFile.parentFile?.mkdirs()

        val prebufferTargetBytes = computePrebufferTarget(totalBytes)
        val availableBytes = waitForPrebuffer(
            handle = handle,
            fileIdx = selectedFileIdx,
            requiredBytes = prebufferTargetBytes
        )

        val bridgeKey = "$normalizedInfoHash:$selectedFileIdx"
        val entry = PlaybackEntry(
            key = bridgeKey,
            infoHash = normalizedInfoHash,
            fileIdx = selectedFileIdx,
            file = targetFile,
            totalBytes = totalBytes,
            handle = handle
        )
        playbackEntries[bridgeKey] = entry

        val playbackUrl = bridgeServer.register(
            TorrentBridgeDescriptor(
                key = bridgeKey,
                file = targetFile,
                totalBytes = totalBytes,
                availableBytesProvider = { entry.availableBytes() },
                completedProvider = { entry.isComplete() },
                validProvider = { entry.isValid() }
            )
        )

        TorrentPlaybackResolution(
            playbackUrl = playbackUrl,
            bridgeKey = bridgeKey,
            selectedFileIdx = selectedFileIdx,
            totalBytes = totalBytes,
            availableBytes = availableBytes
        )
    }

    fun progressForBridgeKey(bridgeKey: String?): Float? {
        if (bridgeKey.isNullOrBlank()) return null
        val entry = playbackEntries[bridgeKey] ?: return null
        if (entry.totalBytes <= 0L) return null
        return (entry.availableBytes().toDouble() / entry.totalBytes.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
    }

    fun unregisterPlayback(bridgeKey: String?) {
        if (bridgeKey.isNullOrBlank()) return
        bridgeServer.unregister(bridgeKey)
        playbackEntries.remove(bridgeKey)
        bridgeServer.shutdownIfIdle()
    }

    fun shutdown() {
        bridgeServer.clear()
        bridgeServer.shutdownIfIdle()
        playbackEntries.clear()
        handleByInfoHash.clear()
        val locked = lock.tryLock()
        if (!locked) return
        try {
            sessionManager?.stop()
            sessionManager = null
        } catch (_: Exception) {
            // Session teardown best-effort on app shutdown.
        } finally {
            lock.unlock()
        }
    }

    private suspend fun ensureSessionManager(): SessionManager = lock.withLock {
        sessionManager?.let { existing ->
            if (existing.isRunning) return existing
        }

        val params = SessionParams()
        val settings = params.getSettings()
        settings.activeDownloads(8)
        settings.activeSeeds(8)
        settings.activeLimit(16)
        settings.connectionsLimit(280)
        settings.maxPeerlistSize(5_000)
        settings.maxQueuedDiskBytes(192 * 1024 * 1024)
        settings.sendBufferWatermark(4 * 1024 * 1024)
        settings.alertQueueSize(5_000)
        settings.tickInterval(250)
        settings.inactivityTimeout(30)
        settings.stopTrackerTimeout(8)
        settings.validateHttpsTrackers(true)
        params.setSettings(settings)

        val manager = SessionManager(false)
        manager.start(params)
        manager.startDht()
        sessionManager = manager
        manager
    }

    private fun ensureTorrentHandle(
        manager: SessionManager,
        infoHash: String,
        sources: List<String>?
    ): TorrentHandle {
        handleByInfoHash[infoHash]?.let { cached ->
            if (cached.isValid()) return cached
            handleByInfoHash.remove(infoHash)
        }

        val found = runCatching { manager.find(Sha1Hash(infoHash)) }.getOrNull()
        if (found != null && found.isValid()) {
            handleByInfoHash[infoHash] = found
            return found
        }

        val magnetUri = buildMagnetUri(infoHash, sources)
        manager.download(magnetUri, torrentsDir, TorrentFlags.SEQUENTIAL_DOWNLOAD)

        repeat(HANDLE_DISCOVERY_RETRIES) {
            val handle = runCatching { manager.find(Sha1Hash(infoHash)) }.getOrNull()
            if (handle != null && handle.isValid()) {
                handle.resume()
                handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                handleByInfoHash[infoHash] = handle
                return handle
            }
            Thread.sleep(HANDLE_DISCOVERY_INTERVAL_MS)
        }

        throw IllegalStateException("Torrent handle not available for $infoHash")
    }

    private suspend fun waitForMetadata(handle: TorrentHandle): TorrentInfo {
        repeat(METADATA_WAIT_RETRIES) {
            if (handle.isValid()) {
                val info = handle.torrentFile()
                if (info != null && info.isValid()) {
                    return info
                }
            }
            delay(METADATA_WAIT_INTERVAL_MS)
        }
        throw IllegalStateException("Timed out waiting for torrent metadata")
    }

    private fun pickTargetFileIndex(torrentInfo: TorrentInfo, requestedFileIdx: Int?): Int {
        val files = torrentInfo.files()
        val filesCount = files.numFiles()
        if (filesCount <= 0) {
            throw IllegalStateException("Torrent metadata contains no files")
        }

        requestedFileIdx?.takeIf { it in 0 until filesCount && !files.padFileAt(it) }?.let {
            return it
        }

        var bestIdx = -1
        var bestScore = Long.MIN_VALUE
        for (idx in 0 until filesCount) {
            if (files.padFileAt(idx)) continue
            val fileSize = files.fileSize(idx).coerceAtLeast(0L)
            val filePath = files.filePath(idx).lowercase(Locale.US)
            val isVideo = VIDEO_EXTENSIONS.any { filePath.endsWith(it) }
            val score = if (isVideo) {
                Long.MAX_VALUE / 4 + fileSize
            } else {
                fileSize
            }
            if (score > bestScore) {
                bestScore = score
                bestIdx = idx
            }
        }

        if (bestIdx >= 0) return bestIdx
        return 0
    }

    private fun configureFileSelection(
        handle: TorrentHandle,
        torrentInfo: TorrentInfo,
        fileIdx: Int
    ) {
        val filesCount = torrentInfo.numFiles()
        val priorities = Array(filesCount) { Priority.IGNORE }
        priorities[fileIdx] = Priority.NORMAL
        handle.prioritizeFiles(priorities)
        handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        handle.resume()

        val fileSize = torrentInfo.files().fileSize(fileIdx).coerceAtLeast(0L)
        if (fileSize <= 0L) return

        val pieceLength = torrentInfo.pieceLength().coerceAtLeast(16 * 1024)
        val prebufferBytes = computePrebufferTarget(fileSize)
        val piecesToPrioritize = min(
            MAX_DEADLINE_PIECES,
            max(8, (prebufferBytes / pieceLength).toInt() + 1)
        )
        val startRequest = torrentInfo.mapFile(
            fileIdx,
            0L,
            min(prebufferBytes, Int.MAX_VALUE.toLong()).toInt()
        )
        val firstPiece = startRequest.piece().coerceAtLeast(0)
        val lastPiece = min(torrentInfo.numPieces() - 1, firstPiece + piecesToPrioritize)
        var deadlineMs = 0
        for (piece in firstPiece..lastPiece) {
            handle.setPieceDeadline(piece, deadlineMs)
            deadlineMs += 80
        }
    }

    private suspend fun waitForPrebuffer(
        handle: TorrentHandle,
        fileIdx: Int,
        requiredBytes: Long
    ): Long {
        val required = requiredBytes.coerceAtLeast(1L)
        var latest = 0L
        repeat(PREBUFFER_WAIT_RETRIES) {
            if (!handle.isValid()) {
                throw IllegalStateException("Torrent handle became invalid before prebuffer")
            }
            latest = downloadedBytes(handle, fileIdx)
            if (latest >= required) {
                return latest
            }

            val status = runCatching { handle.status() }.getOrNull()
            if (status != null && status.isFinished) {
                return latest
            }
            delay(PREBUFFER_WAIT_INTERVAL_MS)
        }

        if (latest > 0L) return latest
        throw IllegalStateException("Prebuffer timed out for torrent stream")
    }

    private fun downloadedBytes(handle: TorrentHandle, fileIdx: Int): Long {
        return runCatching {
            val progress = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
            progress.getOrNull(fileIdx)?.coerceAtLeast(0L) ?: 0L
        }.getOrElse { 0L }
    }

    private fun buildMagnetUri(infoHash: String, sources: List<String>?): String {
        val trackers = extractTrackers(sources)
        val builder = StringBuilder("magnet:?xt=urn:btih:$infoHash")
        builder.append("&dn=").append(urlEncode(infoHash))
        trackers.forEach { tracker ->
            builder.append("&tr=").append(urlEncode(tracker))
        }
        return builder.toString()
    }

    private fun extractTrackers(sources: List<String>?): List<String> {
        return sources
            .orEmpty()
            .mapNotNull { raw ->
                val value = raw.trim()
                when {
                    value.isBlank() -> null
                    value.startsWith("tracker:", ignoreCase = true) ->
                        value.substringAfter("tracker:", "").trim().takeIf { it.isNotBlank() }
                    value.startsWith("udp://", ignoreCase = true) ||
                        value.startsWith("http://", ignoreCase = true) ||
                        value.startsWith("https://", ignoreCase = true) -> value
                    value.startsWith("tr=", ignoreCase = true) ->
                        value.substringAfter("tr=", "").trim().takeIf { it.isNotBlank() }
                    else -> null
                }
            }
            .distinct()
            .take(MAX_TRACKERS_FROM_SOURCE)
    }

    private fun normalizeInfoHash(infoHash: String): String {
        val cleaned = infoHash.trim().removePrefix("btih:").lowercase(Locale.US)
        require(cleaned.matches(INFO_HASH_PATTERN)) {
            "Unsupported infoHash format for torrent playback"
        }
        return cleaned
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun computePrebufferTarget(totalBytes: Long): Long {
        val percentTarget = totalBytes / 25L // ~4%
        return min(
            PREBUFFER_MAX_BYTES,
            max(PREBUFFER_MIN_BYTES, percentTarget)
        )
    }

    private data class PlaybackEntry(
        val key: String,
        val infoHash: String,
        val fileIdx: Int,
        val file: File,
        val totalBytes: Long,
        val handle: TorrentHandle
    ) {
        fun availableBytes(): Long {
            return runCatching {
                val progress = handle.fileProgress(TorrentHandle.PIECE_GRANULARITY)
                progress.getOrNull(fileIdx)?.coerceAtLeast(0L) ?: 0L
            }.getOrElse { 0L }
        }

        fun isComplete(): Boolean {
            return runCatching {
                val status = handle.status()
                status.isFinished || status.isSeeding || availableBytes() >= totalBytes
            }.getOrElse { false }
        }

        fun isValid(): Boolean {
            return runCatching { handle.isValid() }.getOrElse { false }
        }
    }

    companion object {
        private const val HANDLE_DISCOVERY_RETRIES = 60
        private const val HANDLE_DISCOVERY_INTERVAL_MS = 250L
        private const val METADATA_WAIT_RETRIES = 240
        private const val METADATA_WAIT_INTERVAL_MS = 350L
        private const val PREBUFFER_WAIT_RETRIES = 320
        private const val PREBUFFER_WAIT_INTERVAL_MS = 350L
        private const val MAX_DEADLINE_PIECES = 256
        private const val MAX_TRACKERS_FROM_SOURCE = 32
        private val INFO_HASH_PATTERN = Regex("^[a-f0-9]{40}$")
        private const val PREBUFFER_MIN_BYTES = 12L * 1024L * 1024L
        private const val PREBUFFER_MAX_BYTES = 96L * 1024L * 1024L
        private val VIDEO_EXTENSIONS = setOf(
            ".mkv", ".mp4", ".mov", ".avi", ".m4v", ".ts", ".m2ts", ".webm", ".wmv"
        )
    }
}
