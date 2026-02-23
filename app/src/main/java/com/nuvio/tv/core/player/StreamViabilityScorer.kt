package com.nuvio.tv.core.player

import com.nuvio.tv.domain.model.Stream
import kotlin.math.ln
import kotlin.math.roundToInt

object StreamViabilityScorer {

    fun rankStreams(
        streams: List<Stream>,
        downstreamMbps: Double,
        runtimeMinutes: Int?
    ): List<Stream> {
        if (streams.isEmpty()) return streams

        return streams
            .map { stream ->
                val estimatedBitrate = estimateBitrateMbps(stream, runtimeMinutes)
                val score = score(stream, downstreamMbps, estimatedBitrate)
                stream.copy(
                    viabilityScore = score.roundToInt(),
                    viabilityLabel = viabilityLabel(score),
                    estimatedBitrateMbps = estimatedBitrate
                )
            }
            .sortedWith(
                compareByDescending<Stream> { it.viabilityScore ?: Int.MIN_VALUE }
                    .thenByDescending { inferredSeeders(it) }
                    .thenByDescending { inferredPeers(it) }
                    .thenBy { it.getDisplayName() }
            )
    }

    fun viabilityLabel(score: Double): String = when {
        score >= 80 -> "Excellent"
        score >= 65 -> "Good"
        score >= 50 -> "Fair"
        score >= 35 -> "Risky"
        else -> "Poor"
    }

    fun score(
        stream: Stream,
        downstreamMbps: Double,
        estimatedBitrateMbps: Double?
    ): Double {
        val networkTier = NetworkTier.fromMbps(downstreamMbps)
        val text = streamText(stream)
        val seeders = inferredSeeders(stream)
        val peers = inferredPeers(stream)
        val resolution = inferredResolution(text)
        val codec = inferredCodec(text)

        var score = 50.0

        if (!stream.isTorrent()) {
            score += 8.0
        } else {
            score += ln(1.0 + seeders) * 6.5
            score += ln(1.0 + peers) * 3.25
            if (seeders <= 0) score -= 25.0
            if (peers <= 0) score -= 12.0
        }

        score += bitrateFitScore(estimatedBitrateMbps, downstreamMbps)
        score += resolutionTierScore(resolution, networkTier)
        score += codecScore(codec)

        if (stream.behaviorHints?.notWebReady == true && !stream.isTorrent()) {
            score -= 8.0
        }
        if (stream.getStreamUrl().isNullOrBlank() && !stream.isTorrent()) {
            score -= 22.0
        }

        return score.coerceIn(0.0, 100.0)
    }

    private fun bitrateFitScore(estimatedBitrateMbps: Double?, downstreamMbps: Double): Double {
        val bitrate = estimatedBitrateMbps ?: return 0.0
        val ratio = bitrate / downstreamMbps.coerceAtLeast(1.0)
        return when {
            ratio <= 0.35 -> 22.0
            ratio <= 0.55 -> 14.0
            ratio <= 0.75 -> 6.0
            ratio <= 1.0 -> -8.0
            ratio <= 1.2 -> -18.0
            else -> -32.0
        }
    }

    private fun resolutionTierScore(resolution: Int?, tier: NetworkTier): Double {
        if (resolution == null) return 0.0
        return when (tier) {
            NetworkTier.VERY_SLOW -> when {
                resolution >= 2160 -> -28.0
                resolution >= 1080 -> -14.0
                resolution >= 720 -> -4.0
                else -> 4.0
            }
            NetworkTier.SLOW -> when {
                resolution >= 2160 -> -24.0
                resolution >= 1080 -> -10.0
                resolution >= 720 -> 2.0
                else -> 4.0
            }
            NetworkTier.MEDIUM -> when {
                resolution >= 2160 -> -10.0
                resolution >= 1080 -> 6.0
                resolution >= 720 -> 4.0
                else -> 0.0
            }
            NetworkTier.FAST -> when {
                resolution >= 2160 -> 6.0
                resolution >= 1080 -> 6.0
                resolution >= 720 -> 1.0
                else -> -2.0
            }
            NetworkTier.VERY_FAST,
            NetworkTier.GIGABIT -> when {
                resolution >= 2160 -> 10.0
                resolution >= 1080 -> 6.0
                resolution >= 720 -> 1.0
                else -> -3.0
            }
        }
    }

    private fun codecScore(codec: String?): Double = when (codec) {
        "av1" -> 7.0
        "hevc" -> 5.0
        "h264" -> 0.0
        "mpeg2" -> -4.0
        else -> 0.0
    }

    private fun inferredSeeders(stream: Stream): Int {
        stream.seeders?.let { return it.coerceAtLeast(0) }
        val text = streamText(stream)
        return Regex("(\\d{1,6})\\s*(seeders?|seeds?)", RegexOption.IGNORE_CASE)
            .find(text)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.coerceAtLeast(0)
            ?: 0
    }

    private fun inferredPeers(stream: Stream): Int {
        stream.peers?.let { return it.coerceAtLeast(0) }
        val text = streamText(stream)
        return Regex("(\\d{1,6})\\s*(peers?)", RegexOption.IGNORE_CASE)
            .find(text)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.coerceAtLeast(0)
            ?: 0
    }

    private fun estimateBitrateMbps(stream: Stream, runtimeMinutes: Int?): Double? {
        val runtimeSec = runtimeMinutes?.takeIf { it > 0 }?.times(60)?.toDouble()
        val videoBytes = stream.behaviorHints?.videoSize
            ?: parseSizeToBytes(stream.size ?: stream.description ?: "")
        if (runtimeSec != null && videoBytes != null && videoBytes > 0L) {
            return ((videoBytes * 8.0) / runtimeSec) / 1_000_000.0
        }

        val text = streamText(stream)
        val resolution = inferredResolution(text) ?: 1080
        var bitrate = when {
            resolution >= 2160 -> 24.0
            resolution >= 1440 -> 14.0
            resolution >= 1080 -> 8.0
            resolution >= 720 -> 4.0
            else -> 2.0
        }

        when (inferredCodec(text)) {
            "av1" -> bitrate *= 0.72
            "hevc" -> bitrate *= 0.78
        }
        if (text.contains("remux", ignoreCase = true)) bitrate *= 1.45
        if (text.contains("hdr", ignoreCase = true) || text.contains("dolby vision", ignoreCase = true)) {
            bitrate *= 1.15
        }
        return bitrate
    }

    private fun inferredResolution(text: String): Int? = when {
        Regex("\\b(2160p|4k|uhd)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> 2160
        Regex("\\b1440p\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> 1440
        Regex("\\b1080p\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> 1080
        Regex("\\b720p\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> 720
        Regex("\\b(576p|480p)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> 576
        else -> null
    }

    private fun inferredCodec(text: String): String? = when {
        Regex("\\b(av1)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "av1"
        Regex("\\b(x265|h\\.265|hevc)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "hevc"
        Regex("\\b(x264|h\\.264|avc)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "h264"
        Regex("\\bmpeg2\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "mpeg2"
        else -> null
    }

    private fun parseSizeToBytes(text: String): Long? {
        val match = Regex("(\\d+(?:\\.\\d+)?)\\s*(tb|gb|mb|kb)", RegexOption.IGNORE_CASE)
            .find(text)
            ?: return null
        val value = match.groupValues[1].toDoubleOrNull() ?: return null
        val unit = match.groupValues[2].lowercase()
        val multiplier = when (unit) {
            "tb" -> 1_099_511_627_776.0
            "gb" -> 1_073_741_824.0
            "mb" -> 1_048_576.0
            "kb" -> 1_024.0
            else -> return null
        }
        return (value * multiplier).toLong()
    }

    private fun streamText(stream: Stream): String = buildString {
        append(stream.name.orEmpty()).append(' ')
        append(stream.title.orEmpty()).append(' ')
        append(stream.description.orEmpty()).append(' ')
        append(stream.quality.orEmpty()).append(' ')
        append(stream.size.orEmpty()).append(' ')
        append(stream.behaviorHints?.filename.orEmpty())
    }.trim()
}
