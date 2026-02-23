package com.nuvio.tv.data.mapper

import com.nuvio.tv.data.remote.dto.BehaviorHintsDto
import com.nuvio.tv.data.remote.dto.ProxyHeadersDto
import com.nuvio.tv.data.remote.dto.StreamDto
import com.nuvio.tv.domain.model.ProxyHeaders
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import java.net.URLDecoder

fun StreamDto.toDomain(addonName: String, addonLogo: String?): Stream {
    val (normalizedUrl, embeddedUrlHeaders) = extractUrlAndEmbeddedHeaders(url)
    val mergedRequestHeaders = mergeRequestHeaders(
        embeddedUrlHeaders = embeddedUrlHeaders,
        streamHeaders = headers,
        behaviorHeaders = behaviorHints?.headers,
        proxyHeaders = behaviorHints?.proxyHeaders?.request
    )
    val mergedProxyHeaders = buildMergedProxyHeaders(
        requestHeaders = mergedRequestHeaders,
        responseHeaders = behaviorHints?.proxyHeaders?.response
    )
    val mappedBehaviorHints = behaviorHints?.toDomain(mergedProxyHeaders)
        ?: mergedProxyHeaders?.let {
            StreamBehaviorHints(
                notWebReady = null,
                bingeGroup = null,
                countryWhitelist = null,
                proxyHeaders = it,
                videoHash = null,
                videoSize = null,
                filename = null
            )
        }

    return Stream(
        name = name,
        title = title,
        description = description,
        url = normalizedUrl,
        ytId = ytId,
        infoHash = infoHash,
        fileIdx = fileIdx,
        sources = sources,
        externalUrl = externalUrl,
        behaviorHints = mappedBehaviorHints,
        addonName = addonName,
        addonLogo = addonLogo
    )
}

fun BehaviorHintsDto.toDomain(mergedProxyHeaders: ProxyHeaders? = proxyHeaders?.toDomain()): StreamBehaviorHints =
    StreamBehaviorHints(
        notWebReady = notWebReady,
        bingeGroup = bingeGroup,
        countryWhitelist = countryWhitelist,
        proxyHeaders = mergedProxyHeaders,
        videoHash = videoHash,
        videoSize = videoSize,
        filename = filename
    )

fun ProxyHeadersDto.toDomain(): ProxyHeaders = ProxyHeaders(
    request = request,
    response = response
)

private fun buildMergedProxyHeaders(
    requestHeaders: Map<String, String>,
    responseHeaders: Map<String, String>?
): ProxyHeaders? {
    if (requestHeaders.isEmpty() && responseHeaders.isNullOrEmpty()) return null
    return ProxyHeaders(
        request = requestHeaders.takeIf { it.isNotEmpty() },
        response = responseHeaders
    )
}

private fun mergeRequestHeaders(
    embeddedUrlHeaders: Map<String, String>,
    streamHeaders: Map<String, String>?,
    behaviorHeaders: Map<String, String>?,
    proxyHeaders: Map<String, String>?
): Map<String, String> {
    val merged = linkedMapOf<String, String>()
    merged.putAll(embeddedUrlHeaders)
    merged.putAll(streamHeaders.orEmpty())
    merged.putAll(behaviorHeaders.orEmpty())
    merged.putAll(proxyHeaders.orEmpty())
    return merged
}

private fun extractUrlAndEmbeddedHeaders(rawUrl: String?): Pair<String?, Map<String, String>> {
    val source = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null to emptyMap()
    val separatorIndex = source.indexOf('|')
    if (separatorIndex <= 0 || separatorIndex >= source.lastIndex) {
        return source to emptyMap()
    }

    val baseUrl = source.substring(0, separatorIndex).trim()
    val headerPart = source.substring(separatorIndex + 1)
    val parsedHeaders = parseHeaderPairs(headerPart)

    return baseUrl to parsedHeaders
}

private fun parseHeaderPairs(rawHeaderPart: String): Map<String, String> {
    if (rawHeaderPart.isBlank()) return emptyMap()

    val parsed = linkedMapOf<String, String>()
    rawHeaderPart
        .split('&', '|')
        .forEach { pair ->
            val cleanPair = pair.trim()
            if (cleanPair.isBlank()) return@forEach
            val parts = cleanPair.split("=", limit = 2)
            if (parts.size != 2) return@forEach

            val key = decodeHeaderToken(parts[0]).trim()
            val value = decodeHeaderToken(parts[1]).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                parsed[key] = value
            }
        }
    return parsed
}

private fun decodeHeaderToken(value: String): String {
    return runCatching { URLDecoder.decode(value, "UTF-8") }
        .getOrElse { value }
}
