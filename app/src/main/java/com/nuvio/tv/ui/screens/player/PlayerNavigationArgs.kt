package com.nuvio.tv.ui.screens.player

import androidx.lifecycle.SavedStateHandle
import java.net.URLDecoder

internal data class PlayerNavigationArgs(
    val streamUrl: String?,
    val title: String,
    val streamName: String?,
    val year: String?,
    val headersJson: String?,
    val infoHash: String?,
    val fileIdx: Int?,
    val sources: List<String>?,
    val contentId: String?,
    val contentType: String?,
    val contentName: String?,
    val poster: String?,
    val backdrop: String?,
    val logo: String?,
    val videoId: String?,
    val initialSeason: Int?,
    val initialEpisode: Int?,
    val initialEpisodeTitle: String?,
    val bingeGroup: String?,
    val rememberedAudioLanguage: String?,
    val rememberedAudioName: String?
) {
    companion object {
        private const val TORRENT_PLACEHOLDER_STREAM_URL = "__nuvio_torrent__"

        fun from(savedStateHandle: SavedStateHandle): PlayerNavigationArgs {
            fun decodedOrNull(key: String): String? {
                val value = savedStateHandle.get<String>(key) ?: return null
                return if (value.isNotEmpty()) URLDecoder.decode(value, "UTF-8") else null
            }

            val rawStreamUrl = savedStateHandle.get<String>("streamUrl")
                ?.takeIf { it.isNotBlank() && it != TORRENT_PLACEHOLDER_STREAM_URL }
            val decodedSources = decodedOrNull("sources")
                ?.split('\n')
                ?.mapNotNull { it.takeIf { source -> source.isNotBlank() } }
                ?.takeIf { it.isNotEmpty() }

            return PlayerNavigationArgs(
                streamUrl = rawStreamUrl,
                title = decodedOrNull("title") ?: "",
                streamName = decodedOrNull("streamName"),
                year = decodedOrNull("year"),
                headersJson = decodedOrNull("headers"),
                infoHash = decodedOrNull("infoHash"),
                fileIdx = savedStateHandle.get<String>("fileIdx")?.toIntOrNull(),
                sources = decodedSources,
                // NavController already decodes these IDs.
                contentId = savedStateHandle.get<String>("contentId")?.takeIf { it.isNotEmpty() },
                contentType = savedStateHandle.get<String>("contentType")?.takeIf { it.isNotEmpty() },
                contentName = decodedOrNull("contentName"),
                poster = decodedOrNull("poster"),
                backdrop = decodedOrNull("backdrop"),
                logo = decodedOrNull("logo"),
                videoId = savedStateHandle.get<String>("videoId")?.takeIf { it.isNotEmpty() },
                initialSeason = savedStateHandle.get<String>("season")?.toIntOrNull(),
                initialEpisode = savedStateHandle.get<String>("episode")?.toIntOrNull(),
                initialEpisodeTitle = decodedOrNull("episodeTitle"),
                bingeGroup = decodedOrNull("bingeGroup"),
                rememberedAudioLanguage = decodedOrNull("rememberedAudioLanguage"),
                rememberedAudioName = decodedOrNull("rememberedAudioName")
            )
        }
    }
}
