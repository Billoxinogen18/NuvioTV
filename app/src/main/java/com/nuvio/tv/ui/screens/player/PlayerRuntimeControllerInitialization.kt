package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.content.res.Resources
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.view.accessibility.CaptioningManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.session.MediaSession
import com.nuvio.tv.data.local.AudioLanguageOption
import com.nuvio.tv.data.local.FrameRateMatchingMode
import io.github.peerless2012.ass.media.kt.buildWithAssSupport
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(UnstableApi::class)
internal fun PlayerRuntimeController.initializePlayer(url: String, headers: Map<String, String>) {
    if (url.isEmpty()) {
        val infoHash = currentInfoHash
        if (infoHash.isNullOrBlank()) {
            _uiState.update {
                it.copy(
                    error = "No stream URL provided",
                    showLoadingOverlay = false,
                    loadingProgress = 0f
                )
            }
            return
        }

        scope.launch {
            try {
                resetLoadingOverlayForNewStream()
                _uiState.update { it.copy(error = null, loadingProgress = 0.03f) }
                val resolution = torrentPlaybackEngine.resolvePlayback(
                    infoHash = infoHash,
                    requestedFileIdx = currentTorrentFileIdx,
                    sources = currentTorrentSources
                )
                if (currentTorrentBridgeKey != null && currentTorrentBridgeKey != resolution.bridgeKey) {
                    torrentPlaybackEngine.unregisterPlayback(currentTorrentBridgeKey)
                }
                currentTorrentBridgeKey = resolution.bridgeKey
                currentTorrentFileIdx = resolution.selectedFileIdx
                currentStreamUrl = resolution.playbackUrl
                currentHeaders = emptyMap()
                _uiState.update {
                    it.copy(
                        loadingProgress = if (resolution.totalBytes > 0L) {
                            (resolution.availableBytes.toDouble() / resolution.totalBytes.toDouble())
                                .toFloat()
                                .coerceIn(0f, 0.95f)
                        } else {
                            0.2f
                        }
                    )
                }
                initializePlayer(resolution.playbackUrl, emptyMap())
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        error = e.message ?: "Torrent playback initialization failed",
                        showLoadingOverlay = false,
                        loadingProgress = 0f
                    )
                }
            }
        }
        return
    }

    scope.launch {
        try {
            autoSubtitleSelected = false
            hasScannedTextTracksOnce = false
            resetLoadingOverlayForNewStream()
            val playerSettings = playerSettingsDataStore.playerSettings.first()
            val useLibass = false // Temporarily disabled for maintenance
            val libassRenderType = playerSettings.libassRenderType.toAssRenderType()
            val bufferSettings = playerSettings.bufferSettings
            val networkSnapshot = networkProfileProvider.snapshot()
            val (minBufferFloorMs, maxBufferFloorMs, targetBufferFloorMb) = when (networkSnapshot.tier) {
                com.nuvio.tv.core.player.NetworkTier.VERY_SLOW -> Triple(50_000, 100_000, 96)
                com.nuvio.tv.core.player.NetworkTier.SLOW -> Triple(60_000, 130_000, 120)
                com.nuvio.tv.core.player.NetworkTier.MEDIUM -> Triple(75_000, 180_000, 160)
                com.nuvio.tv.core.player.NetworkTier.FAST -> Triple(100_000, 260_000, 220)
                com.nuvio.tv.core.player.NetworkTier.VERY_FAST -> Triple(120_000, 360_000, 300)
                com.nuvio.tv.core.player.NetworkTier.GIGABIT -> Triple(150_000, 480_000, 420)
            }
            val tunedMinBufferMs = max(bufferSettings.minBufferMs, minBufferFloorMs)
            val tunedMaxBufferMs = max(max(bufferSettings.maxBufferMs, maxBufferFloorMs), tunedMinBufferMs)
            val tunedPlaybackBufferMs = max(bufferSettings.bufferForPlaybackMs, min(12_000, tunedMinBufferMs / 4))
            val tunedPlaybackAfterRebufferMs =
                max(bufferSettings.bufferForPlaybackAfterRebufferMs, min(18_000, tunedMinBufferMs / 3))
            val tunedTargetBufferMb = max(bufferSettings.targetBufferSizeMb, targetBufferFloorMb)
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    tunedMinBufferMs,
                    tunedMaxBufferMs,
                    tunedPlaybackBufferMs,
                    tunedPlaybackAfterRebufferMs
                )
                .setTargetBufferBytes(tunedTargetBufferMb * 1024 * 1024)
                .setBackBuffer(
                    bufferSettings.backBufferDurationMs,
                    bufferSettings.backBufferDurationMs > 0
                )
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()

            mediaSourceFactory.useParallelConnections = playerSettings.useParallelConnections
            mediaSourceFactory.parallelConnectionCount = playerSettings.parallelConnectionCount
            mediaSourceFactory.parallelChunkSizeMb = playerSettings.parallelChunkSizeMb

            if (currentInfoHash.isNullOrBlank()) {
                torrentPlaybackEngine.unregisterPlayback(currentTorrentBridgeKey)
                currentTorrentBridgeKey = null
            }


            trackSelector = DefaultTrackSelector(context).apply {
                setParameters(
                    buildUponParameters()
                        .setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
                )
                if (playerSettings.tunnelingEnabled) {
                    setParameters(
                        buildUponParameters().setTunnelingEnabled(true)
                    )
                }
                
                when (playerSettings.preferredAudioLanguage) {
                    AudioLanguageOption.DEFAULT -> {   }
                    AudioLanguageOption.DEVICE -> {
                        
                        val deviceLanguages = if (Build.VERSION.SDK_INT >= 24) {
                            val localeList = Resources.getSystem().configuration.locales
                            Array(localeList.size()) { localeList[it].isO3Language }
                        } else {
                            arrayOf(Resources.getSystem().configuration.locale.isO3Language)
                        }
                        setParameters(
                            buildUponParameters().setPreferredAudioLanguages(*deviceLanguages)
                        )
                    }
                    else -> {
                        setParameters(
                            buildUponParameters().setPreferredAudioLanguages(
                                playerSettings.preferredAudioLanguage
                            )
                        )
                    }
                }

                
                val appContext = this@initializePlayer.context
                val captioningManager = appContext.getSystemService(Context.CAPTIONING_SERVICE) as? CaptioningManager
                if (captioningManager != null) {
                    if (!captioningManager.isEnabled) {
                        setParameters(
                            buildUponParameters().setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        )
                    }
                    captioningManager.locale?.let { locale ->
                        setParameters(
                            buildUponParameters().setPreferredTextLanguage(locale.isO3Language)
                        )
                    }
                }
            }

            
            val extractorsFactory = DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
                .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE)

            
            subtitleDelayUs.set(_uiState.value.subtitleDelayMs.toLong() * 1000L)
            val renderersFactory = SubtitleOffsetRenderersFactory(
                context = context,
                subtitleDelayUsProvider = subtitleDelayUs::get
            )
                .setExtensionRendererMode(playerSettings.decoderPriority)
                .setMapDV7ToHevc(playerSettings.mapDV7ToHevc)

            _exoPlayer = if (useLibass) {
                
                ExoPlayer.Builder(context)
                    .setLoadControl(loadControl)
                    .setTrackSelector(trackSelector!!)
                    .setMediaSourceFactory(DefaultMediaSourceFactory(context, extractorsFactory))
                    .buildWithAssSupport(
                        context = context,
                        renderType = libassRenderType,
                        renderersFactory = renderersFactory
                    )
            } else {
                
                ExoPlayer.Builder(context)
                    .setTrackSelector(trackSelector!!)
                    .setMediaSourceFactory(DefaultMediaSourceFactory(context, extractorsFactory))
                    .setRenderersFactory(renderersFactory)
                    .setLoadControl(loadControl)
                    .build()
            }

            _exoPlayer?.apply {
                
                val audioAttributes = AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build()
                setAudioAttributes(audioAttributes, true)

                
                if (playerSettings.skipSilence) {
                    skipSilenceEnabled = true
                }

                
                setHandleAudioBecomingNoisy(true)

                
                try {
                    currentMediaSession?.release()
                    if (canAdvertiseSession()) {
                        currentMediaSession = MediaSession.Builder(context, this).build()
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }

                
                _uiState.update { it.copy(frameRateMatchingMode = playerSettings.frameRateMatchingMode) }

                
                try {
                    loudnessEnhancer?.release()
                    loudnessEnhancer = LoudnessEnhancer(audioSessionId)
                } catch (e: Exception) {
                    e.printStackTrace()
                }

                
                notifyAudioSessionUpdate(true)

                val preferred = playerSettings.subtitleStyle.preferredLanguage
                val secondary = playerSettings.subtitleStyle.secondaryPreferredLanguage
                applySubtitlePreferences(preferred, secondary)
                setMediaSource(mediaSourceFactory.createMediaSource(url, headers))

                playWhenReady = true
                prepare()
                startFrameRateProbe(
                    url,
                    headers,
                    playerSettings.frameRateMatchingMode != FrameRateMatchingMode.OFF
                )

                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        val playerDuration = duration
                        if (playerDuration > lastKnownDuration) {
                            lastKnownDuration = playerDuration
                        }
                        val isBuffering = playbackState == Player.STATE_BUFFERING
                        val loadingProgress = computeLoadingProgress(
                            durationMs = playerDuration,
                            bufferedPositionMs = bufferedPosition
                        )
                        _uiState.update { 
                            it.copy(
                                isBuffering = isBuffering,
                                duration = playerDuration.coerceAtLeast(0L),
                                loadingProgress = loadingProgress
                            )
                        }

                        if (playbackState == Player.STATE_BUFFERING && !hasRenderedFirstFrame) {
                            _uiState.update { state ->
                                if (state.loadingOverlayEnabled && !state.showLoadingOverlay) {
                                    state.copy(showLoadingOverlay = true, showControls = false)
                                } else {
                                    state
                                }
                            }
                        }
                    
                        
                        if (playbackState == Player.STATE_READY) {
                            if (shouldEnforceAutoplayOnFirstReady) {
                                shouldEnforceAutoplayOnFirstReady = false
                                if (!userPausedManually && !isPlaying) {
                                    if (!playWhenReady) {
                                        playWhenReady = true
                                    }
                                    play()
                                }
                            }
                            _uiState.update {
                                it.copy(loadingProgress = it.loadingProgress.coerceAtLeast(0.85f))
                            }
                            tryApplyPendingResumeProgress(this@apply)
                            _uiState.value.pendingSeekPosition?.let { position ->
                                seekTo(position)
                                _uiState.update { it.copy(pendingSeekPosition = null) }
                            }
                            // Re-evaluate subtitle auto-selection once player is ready.
                            tryAutoSelectPreferredSubtitleFromAvailableTracks()
                        }
                    
                        
                        if (playbackState == Player.STATE_ENDED) {
                            handlePlaybackCompletion()
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        _uiState.update { it.copy(isPlaying = isPlaying) }
                        if (isPlaying) {
                            userPausedManually = false
                            cancelPauseOverlay()
                            startProgressUpdates()
                            startWatchProgressSaving()
                            scheduleHideControls()
                            tryShowParentalGuide()
                            emitScrobbleStart()
                        } else {
                            if (userPausedManually) {
                                schedulePauseOverlay()
                            } else {
                                cancelPauseOverlay()
                            }
                            stopProgressUpdates()
                            stopWatchProgressSaving()
                            if (playbackState != Player.STATE_BUFFERING) {
                                emitStopScrobbleForCurrentProgress()
                            }
                            
                            saveWatchProgress()
                        }
                    }

                    override fun onTracksChanged(tracks: Tracks) {
                        updateAvailableTracks(tracks)
                    }

                    override fun onIsLoadingChanged(isLoading: Boolean) {
                        if (!hasRenderedFirstFrame) {
                            _uiState.update {
                                it.copy(
                                    isBuffering = isLoading || it.isBuffering,
                                    loadingProgress = computeLoadingProgress(
                                        durationMs = duration,
                                        bufferedPositionMs = bufferedPosition
                                    )
                                )
                            }
                        }
                    }

                    override fun onRenderedFirstFrame() {
                        hasRenderedFirstFrame = true
                        _uiState.update {
                            it.copy(
                                showLoadingOverlay = false,
                                loadingProgress = 1f
                            )
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (shouldTreatErrorAsEndOfStream(error)) {
                            completePlaybackFromError()
                            return
                        }
                        val detailedError = buildString {
                            append(error.message ?: "Playback error")
                            val cause = error.cause
                            if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                                append(" (HTTP ${cause.responseCode})")
                            } else if (cause != null) {
                                append(": ${cause.message}")
                            }
                            append(" [${error.errorCode}]")
                        }
                        val responseCode =
                            (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                        if (responseCode == 416 && !hasRetriedCurrentStreamAfter416) {
                            retryCurrentStreamFromStartAfter416()
                            return
                        }
                        if (attemptAutoFailoverAfterError(detailedError)) {
                            return
                        }
                        _uiState.update {
                            it.copy(
                                error = detailedError,
                                showLoadingOverlay = false,
                                showPauseOverlay = false,
                                loadingProgress = 0f
                            )
                        }
                    }
                })
            }
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    error = e.message ?: "Failed to initialize player",
                    showLoadingOverlay = false,
                    loadingProgress = 0f
                )
            }
        }
    }
}

internal fun PlayerRuntimeController.resetLoadingOverlayForNewStream() {
    hasRenderedFirstFrame = false
    shouldEnforceAutoplayOnFirstReady = true
    userPausedManually = false
    hasHandledStreamCompletion = false
    lastKnownDuration = 0L
    _uiState.update { state ->
        state.copy(
            showLoadingOverlay = state.loadingOverlayEnabled,
            showControls = false,
            loadingProgress = 0f,
            exitPlayerRequested = false
        )
    }
}

internal fun PlayerRuntimeController.computeLoadingProgress(
    durationMs: Long,
    bufferedPositionMs: Long
): Float {
    val playerRatio = if (durationMs > 0L) {
        (bufferedPositionMs.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
    } else {
        0f
    }
    val torrentRatio = torrentPlaybackEngine.progressForBridgeKey(currentTorrentBridgeKey) ?: 0f
    return max(playerRatio, torrentRatio).coerceIn(0f, 1f)
}

internal fun PlayerRuntimeController.shouldTreatErrorAsEndOfStream(error: PlaybackException): Boolean {
    val player = _exoPlayer ?: return false
    val duration = (player.duration.takeIf { it > 0 } ?: lastKnownDuration).coerceAtLeast(0L)
    if (duration <= 0L) return false
    val remaining = (duration - player.currentPosition).coerceAtLeast(0L)
    val nearEnd = remaining <= 15_000L || remaining <= (duration * 0.035f).toLong()
    if (!nearEnd) return false
    return error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
}

internal fun PlayerRuntimeController.completePlaybackFromError() {
    handlePlaybackCompletion()
}

internal fun PlayerRuntimeController.handlePlaybackCompletion() {
    if (hasHandledStreamCompletion) return
    hasHandledStreamCompletion = true

    val player = _exoPlayer
    val duration = (player?.duration?.takeIf { it > 0L } ?: lastKnownDuration).coerceAtLeast(0L)
    if (duration > 0L) {
        saveWatchProgressInternal(position = duration, duration = duration)
    } else {
        saveWatchProgress()
    }
    emitCompletionScrobbleStop(progressPercent = 99.5f)
    _uiState.update {
        it.copy(
            error = null,
            isPlaying = false,
            isBuffering = false,
            showLoadingOverlay = false,
            showPauseOverlay = false,
            loadingProgress = 1f
        )
    }
    resetNextEpisodeCardState(clearEpisode = false)
    if (streamAutoPlayNextEpisodeEnabledSetting && nextEpisodeVideo != null) {
        playNextEpisode()
        return
    }
    _uiState.update { it.copy(exitPlayerRequested = true) }
}

private class SubtitleOffsetRenderersFactory(
    context: Context,
    private val subtitleDelayUsProvider: () -> Long
) : DefaultRenderersFactory(context) {

    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: android.os.Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>
    ) {
        val startIndex = out.size
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
        for (index in startIndex until out.size) {
            out[index] = SubtitleOffsetRenderer(out[index], subtitleDelayUsProvider)
        }
    }
}

private class SubtitleOffsetRenderer(
    renderer: Renderer,
    private val subtitleDelayUsProvider: () -> Long
) : ForwardingRenderer(renderer) {

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val adjustedPositionUs = (positionUs - subtitleDelayUsProvider()).coerceAtLeast(0L)
        super.render(adjustedPositionUs, elapsedRealtimeUs)
    }
}
