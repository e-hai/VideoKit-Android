package com.kit.video.vod

import android.content.res.Configuration
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.RenderersFactory
import com.kit.video.AudioPolicy
import com.kit.video.VideoPlaybackState
import com.kit.video.VideoPlayerError
import com.kit.video.VideoScaleMode
import com.kit.video.VideoSurfaceType
import com.kit.video.ui.formatPlaybackTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * 声明式点播 / 通用播放器视图 (VodPlayerView)：
 *
 * - `showOverlay = true`（默认点播模式）：完整集成 2X 长按快进、亮度/音量手势、屏幕防误触锁、
 *   记忆续播、多清晰度切换、双语外挂字幕 (CC)、60fps Canvas 弹幕与画中画 (PiP) 防护；
 * - `showOverlay = false`（headless 无 UI 模式）：仅渲染纯视频帧，关闭全部控制层与手势拦截（触摸透传），
 *   零进度轮询，组件销毁自动 `release()`。
 */
@OptIn(UnstableApi::class)
@Composable
fun VodPlayerView(
    url: String,
    modifier: Modifier = Modifier,
    cacheKey: String? = null,
    title: String = "",
    showOverlay: Boolean = true,
    muted: Boolean = false,
    loop: Boolean = false,
    scaleMode: VideoScaleMode = VideoScaleMode.FIT,
    audioPolicy: AudioPolicy = AudioPolicy.EXCLUSIVE,
    surfaceType: VideoSurfaceType = if (showOverlay) VideoSurfaceType.SURFACE_VIEW else VideoSurfaceType.TEXTURE_VIEW,
    autoPlay: Boolean = true,
    renderersFactory: RenderersFactory? = null,
    speed: Float = 1.0f,
    lifecycleOwner: LifecycleOwner? = if (showOverlay) LocalLifecycleOwner.current else null,
    isInPipMode: Boolean = false,
    showDecoderBadge: Boolean = true,
    autoHideControlsMs: Long = 3500L,
    externalIsPlaying: Boolean? = null,
    initialSubtitles: List<SubtitleItem>? = null,
    qualities: List<VideoQuality>? = null,
    selectedQualityId: String = "1080p",
    onBackClick: () -> Unit = {},
    onStateChanged: ((VideoPlaybackState) -> Unit)? = null,
    onFirstFrameRendered: (() -> Unit)? = null,
    onError: ((VideoPlayerError) -> Unit)? = null,
    onPlayingStateChanged: (Boolean) -> Unit = {},
    onDecoderChanged: (decoderName: String, isHardware: Boolean) -> Unit = { _, _ -> },
    onPlayerError: (PlaybackException) -> Unit = {},
    onFullscreenChanged: (Boolean) -> Unit = {},
    onSpeedClick: () -> Unit = {},
    onQualityClick: () -> Unit = {},
    topTrailingContent: @Composable RowScope.() -> Unit = {},
    bannerContent: @Composable (() -> Unit)? = null
) {
    val ownedPlayer = remember {
        VodPlayer(
            muted = muted,
            loop = loop,
            scaleMode = scaleMode,
            audioPolicy = audioPolicy
        )
    }

    DisposableEffect(ownedPlayer) {
        onDispose {
            ownedPlayer.release()
        }
    }

    VodPlayerView(
        player = ownedPlayer,
        modifier = modifier,
        url = url,
        cacheKey = cacheKey,
        title = title,
        showOverlay = showOverlay,
        muted = muted,
        loop = loop,
        scaleMode = scaleMode,
        audioPolicy = audioPolicy,
        surfaceType = surfaceType,
        autoPlay = autoPlay,
        renderersFactory = renderersFactory,
        speed = speed,
        lifecycleOwner = lifecycleOwner,
        isInPipMode = isInPipMode,
        showDecoderBadge = showDecoderBadge,
        autoHideControlsMs = autoHideControlsMs,
        externalIsPlaying = externalIsPlaying,
        initialSubtitles = initialSubtitles,
        qualities = qualities,
        selectedQualityId = selectedQualityId,
        onBackClick = onBackClick,
        onStateChanged = onStateChanged,
        onFirstFrameRendered = onFirstFrameRendered,
        onError = onError,
        onPlayingStateChanged = onPlayingStateChanged,
        onDecoderChanged = onDecoderChanged,
        onPlayerError = onPlayerError,
        onFullscreenChanged = onFullscreenChanged,
        onSpeedClick = onSpeedClick,
        onQualityClick = onQualityClick,
        topTrailingContent = topTrailingContent,
        bannerContent = bannerContent
    )
}

/**
 * 受控式点播 / 通用播放器视图 (VodPlayerView)：
 * 由外部传入并托管 [VodPlayer] 实例。
 */
@OptIn(UnstableApi::class)
@Composable
fun VodPlayerView(
    player: VodPlayer,
    modifier: Modifier = Modifier,
    url: String? = null,
    cacheKey: String? = null,
    title: String = "",
    showOverlay: Boolean = true,
    muted: Boolean? = null,
    loop: Boolean? = null,
    scaleMode: VideoScaleMode = VideoScaleMode.FIT,
    audioPolicy: AudioPolicy? = null,
    surfaceType: VideoSurfaceType = if (showOverlay) VideoSurfaceType.SURFACE_VIEW else VideoSurfaceType.TEXTURE_VIEW,
    autoPlay: Boolean = true,
    renderersFactory: RenderersFactory? = null,
    speed: Float? = null,
    lifecycleOwner: LifecycleOwner? = null,
    isInPipMode: Boolean = false,
    showDecoderBadge: Boolean = true,
    autoHideControlsMs: Long = 3500L,
    externalIsPlaying: Boolean? = null,
    initialSubtitles: List<SubtitleItem>? = null,
    qualities: List<VideoQuality>? = null,
    selectedQualityId: String = "1080p",
    onBackClick: () -> Unit = {},
    onStateChanged: ((VideoPlaybackState) -> Unit)? = null,
    onFirstFrameRendered: (() -> Unit)? = null,
    onError: ((VideoPlayerError) -> Unit)? = null,
    onPlayingStateChanged: (Boolean) -> Unit = {},
    onDecoderChanged: (decoderName: String, isHardware: Boolean) -> Unit = { _, _ -> },
    onPlayerError: (PlaybackException) -> Unit = {},
    onFullscreenChanged: (Boolean) -> Unit = {},
    onSpeedClick: () -> Unit = {},
    onQualityClick: () -> Unit = {},
    topTrailingContent: @Composable RowScope.() -> Unit = {},
    bannerContent: @Composable (() -> Unit)? = null
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val isLandscapeLayout = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    val latestOnState by rememberUpdatedState(onStateChanged)
    val latestOnFirstFrame by rememberUpdatedState(onFirstFrameRendered)
    val latestOnError by rememberUpdatedState(onError)
    val latestOnPlayingChanged by rememberUpdatedState(onPlayingStateChanged)
    val latestOnDecoderChanged by rememberUpdatedState(onDecoderChanged)
    val latestOnPlayerError by rememberUpdatedState(onPlayerError)
    val latestOnFullscreenChanged by rememberUpdatedState(onFullscreenChanged)

    var hostView by remember { mutableStateOf<VodSurfaceHostView?>(null) }

    LaunchedEffect(player, muted) {
        if (muted != null) player.isMuted = muted
    }
    LaunchedEffect(player, loop) {
        if (loop != null) player.isLooping = loop
    }
    LaunchedEffect(player, scaleMode) {
        player.scaleMode = scaleMode
    }
    LaunchedEffect(player, audioPolicy) {
        if (audioPolicy != null) player.audioPolicy = audioPolicy
    }
    LaunchedEffect(player, speed) {
        if (speed != null) player.speed = speed
    }

    // 仅在 showOverlay = true 时初始化记忆续播、弹幕与画质列表状态；headless 模式零开销
    val resolvedQualities = remember(showOverlay, url, qualities) {
        if (!showOverlay) emptyList()
        else qualities ?: if (!url.isNullOrBlank()) VideoQuality.defaultQualities(url) else emptyList()
    }
    val resolvedSubtitles = remember(showOverlay, initialSubtitles) {
        if (!showOverlay) emptyList()
        else initialSubtitles ?: VodSubtitleHelper.getSampleSubtitles()
    }
    val selectedQuality = resolvedQualities.find { it.id == selectedQualityId }
    val activePlayUrl = if (showOverlay) (selectedQuality?.url ?: url.orEmpty()) else url.orEmpty()
    val progressKey = if (showOverlay && url != null) (cacheKey ?: url) else ""

    if (showOverlay) {
        LaunchedEffect(context) {
            VodProgressStore.init(context)
        }
    }

    var isControlsVisible by remember { mutableStateOf(showOverlay) }
    var isPlaying by remember { mutableStateOf(autoPlay) }
    var isBuffering by remember { mutableStateOf(false) }
    var isEnded by remember { mutableStateOf(false) }
    var currentPositionMs by remember { mutableLongStateOf(0L) }
    var bufferedPositionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var isHardwareDecoder by remember { mutableStateOf(true) }
    var isDraggingSlider by remember { mutableStateOf(false) }
    var interactionCounter by remember { mutableIntStateOf(0) }
    var isInternalFullscreen by remember { mutableStateOf(false) }
    var isLocked by remember { mutableStateOf(false) }
    var isLongPressing2x by remember { mutableStateOf(false) }
    var danmakuEnabled by remember { mutableStateOf(true) }
    var subtitleEnabled by remember { mutableStateOf(true) }
    var resumeBannerPositionMs by remember { mutableLongStateOf(0L) }
    var showResumeBanner by remember { mutableStateOf(false) }
    var lastUrlOrQualitySwitchPosMs by remember { mutableLongStateOf(0L) }

    val activeDanmakus = remember { mutableStateListOf<ActiveDanmaku>() }
    val triggeredDanmakuIds = remember { mutableSetOf<String>() }
    val sampleDanmakus = remember(showOverlay) {
        if (!showOverlay) emptyList()
        else listOf(
            DanmakuItem(text = "前方高能预警！！", timeMs = 1500L, color = Color(0xFFFFD54F)),
            DanmakuItem(text = "VideoKit 2.0 丝滑起播", timeMs = 3200L, color = Color.White),
            DanmakuItem(text = "Canvas 60fps 弹幕渲染毫无压力", timeMs = 5500L, color = Color(0xFF81D4FA)),
            DanmakuItem(text = "双语 CC 字幕质感太绝了", timeMs = 8000L, color = Color(0xFFA5D6A7)),
            DanmakuItem(text = "长按 2X 快进体验非常顺畅", timeMs = 11000L, color = Color.White)
        )
    }

    LaunchedEffect(hostView, externalIsPlaying) {
        if (externalIsPlaying == null) return@LaunchedEffect
        val host = hostView ?: return@LaunchedEffect
        if (externalIsPlaying) host.play() else host.pause()
    }

    LaunchedEffect(hostView, isLocked) {
        hostView?.isLocked = isLocked
    }

    LaunchedEffect(hostView, showOverlay) {
        val host = hostView ?: return@LaunchedEffect
        host.isOverlayEnabled = showOverlay
        host.enableAutoFullscreenOrientation(showOverlay)
    }

    LaunchedEffect(hostView, lifecycleOwner) {
        val host = hostView ?: return@LaunchedEffect
        if (lifecycleOwner != null) {
            host.bindLifecycle(lifecycleOwner)
        }
    }

    // URL 或清晰度变化时加载片源
    LaunchedEffect(hostView, activePlayUrl, cacheKey, renderersFactory, autoPlay) {
        val host = hostView ?: return@LaunchedEffect
        if (activePlayUrl.isBlank()) return@LaunchedEffect

        val startPos = if (lastUrlOrQualitySwitchPosMs > 0L) {
            val saved = lastUrlOrQualitySwitchPosMs
            lastUrlOrQualitySwitchPosMs = 0L
            saved
        } else if (showOverlay && progressKey.isNotEmpty()) {
            val saved = VodProgressStore.getProgress(progressKey)
            if (saved > 3000L) {
                resumeBannerPositionMs = saved
                showResumeBanner = true
            }
            saved
        } else {
            0L
        }

        if (showOverlay) {
            triggeredDanmakuIds.clear()
            activeDanmakus.clear()
        }

        host.playUrl(
            url = activePlayUrl,
            cacheKey = cacheKey,
            initialPositionMs = startPos,
            autoPlay = autoPlay,
            renderersFactory = renderersFactory
        )
    }

    LaunchedEffect(showOverlay, showResumeBanner) {
        if (showOverlay && showResumeBanner) {
            delay(4500L)
            showResumeBanner = false
        }
    }

    // 仅在 showOverlay = true 时定期轮询 UI 进度/弹幕与自动保存断点；headless 模式下绝不启动轮询！
    LaunchedEffect(showOverlay, hostView, danmakuEnabled, progressKey) {
        if (!showOverlay) return@LaunchedEffect
        val host = hostView ?: return@LaunchedEffect
        var tickCount = 0
        while (isActive) {
            val p = host.player
            if (p != null) {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.coerceAtLeast(0L)
                if (!isDraggingSlider) {
                    currentPositionMs = pos
                }
                bufferedPositionMs = p.bufferedPosition.coerceAtLeast(0L)
                durationMs = dur
                isPlaying = p.isPlaying

                if (tickCount % 5 == 0 && pos > 0L && dur > 0L && progressKey.isNotEmpty()) {
                    VodProgressStore.saveProgress(progressKey, pos, dur)
                }

                if (danmakuEnabled && p.isPlaying) {
                    sampleDanmakus.forEach { item ->
                        if (!triggeredDanmakuIds.contains(item.id) && pos >= item.timeMs && pos < item.timeMs + 1000L) {
                            triggeredDanmakuIds.add(item.id)
                            activeDanmakus.add(
                                ActiveDanmaku(
                                    item = item,
                                    trackIndex = activeDanmakus.size % 4,
                                    startPlaybackTimeMs = pos
                                )
                            )
                        }
                    }
                    activeDanmakus.removeAll { pos - it.startPlaybackTimeMs > it.durationMs || pos < it.startPlaybackTimeMs - 1000L }
                } else if (!danmakuEnabled) {
                    activeDanmakus.clear()
                }
            }
            tickCount++
            delay(200L)
        }
    }

    LaunchedEffect(showOverlay, isControlsVisible, isPlaying, isDraggingSlider, interactionCounter, isLocked) {
        if (showOverlay && isControlsVisible && isPlaying && !isDraggingSlider && !isLocked && autoHideControlsMs > 0L) {
            delay(autoHideControlsMs)
            isControlsVisible = false
        }
    }

    val effectiveSpeed = if (isLongPressing2x) 2.0f else (speed ?: player.speed)
    val activeSubtitle = if (showOverlay && subtitleEnabled) {
        VodSubtitleHelper.findActiveSubtitle(resolvedSubtitles, currentPositionMs)
    } else {
        null
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { ctx ->
                VodSurfaceHostView(ctx, surfaceType = surfaceType).apply {
                    isOverlayEnabled = showOverlay
                    isMuted = muted ?: player.isMuted
                    isLooping = loop ?: player.isLooping
                    this.scaleMode = scaleMode
                    this.audioPolicy = audioPolicy ?: player.audioPolicy
                    setSpeed(speed ?: player.speed)
                    enableAutoFullscreenOrientation(showOverlay)
                    if (lifecycleOwner != null) {
                        bindLifecycle(lifecycleOwner)
                    }
                    player.attachHost(this)
                    hostView = this
                }
            },
            update = { host ->
                hostView = host
                host.isOverlayEnabled = showOverlay
                host.isLocked = isLocked
                host.onUnifiedStateChanged = { s ->
                    player.playbackState = s
                    latestOnState?.invoke(s)
                }
                host.onUnifiedFirstFrame = {
                    latestOnFirstFrame?.invoke()
                }
                host.onUnifiedError = { err ->
                    latestOnError?.invoke(err)
                }
                host.onSingleTapListener = {
                    if (showOverlay) {
                        isControlsVisible = !isControlsVisible
                        interactionCounter++
                    }
                }
                host.onDoubleTapSeekListener = {
                    if (showOverlay) {
                        interactionCounter++
                        isEnded = false
                    }
                }
                host.onLongPressStartListener = { isLongPressing2x = true }
                host.onLongPressEndListener = { isLongPressing2x = false }
                host.onPlaybackStateChangedListener = { state ->
                    isBuffering = state == Player.STATE_BUFFERING
                    isEnded = state == Player.STATE_ENDED
                    if (state == Player.STATE_ENDED && !isControlsVisible && showOverlay) {
                        isControlsVisible = true
                    }
                }
                host.onPlayingChangedListener = { playing ->
                    isPlaying = playing
                    latestOnPlayingChanged(playing)
                }
                host.onDecoderChangedListener = { decoderName, isHw ->
                    isHardwareDecoder = isHw
                    latestOnDecoderChanged(decoderName, isHw)
                }
                host.onPlayerErrorListener = { error ->
                    isBuffering = false
                    latestOnPlayerError(error)
                }
                host.onFullscreenChangedListener = { fullscreen ->
                    isInternalFullscreen = fullscreen
                    latestOnFullscreenChanged(fullscreen)
                }
            },
            onRelease = { host ->
                player.detachHost(host)
                host.release()
            },
            modifier = Modifier.fillMaxSize()
        )

        if (showOverlay && !isInPipMode) {
            VodOverlay(
                state = VodOverlayState(
                    title = title,
                    isControlsVisible = isControlsVisible,
                    isPlaying = isPlaying,
                    isBuffering = isBuffering,
                    currentPositionMs = currentPositionMs,
                    bufferedPositionMs = bufferedPositionMs,
                    durationMs = durationMs,
                    speed = effectiveSpeed,
                    isLandscapeLayout = isLandscapeLayout,
                    isFullscreen = isInternalFullscreen,
                    isHardwareDecoder = isHardwareDecoder,
                    showDecoderBadge = showDecoderBadge,
                    isLocked = isLocked,
                    isLongPressing2x = isLongPressing2x,
                    isEnded = isEnded,
                    danmakuEnabled = danmakuEnabled,
                    subtitleEnabled = subtitleEnabled,
                    currentQualityName = selectedQuality?.name?.substringBefore(" ") ?: "1080P",
                    activeSubtitle = activeSubtitle,
                    activeDanmakus = activeDanmakus.toList()
                ),
                onBackClick = {
                    if (isLandscapeLayout) {
                        hostView?.setFullscreen(false)
                    } else {
                        onBackClick()
                    }
                },
                onPlayPauseClick = {
                    interactionCounter++
                    val p = hostView?.player
                    if (isEnded && p != null) {
                        p.seekTo(0L)
                        p.play()
                        isEnded = false
                    } else if (isPlaying) {
                        hostView?.pause()
                    } else {
                        hostView?.play()
                    }
                },
                onSeekBy = { deltaMs ->
                    interactionCounter++
                    val p = hostView?.player ?: return@VodOverlay
                    val target = (p.currentPosition + deltaMs).coerceIn(0L, durationMs.coerceAtLeast(0L))
                    p.seekTo(target)
                    currentPositionMs = target
                    isEnded = false
                },
                onSeekTo = { targetMs ->
                    interactionCounter++
                    hostView?.seekTo(targetMs)
                    currentPositionMs = targetMs
                    isEnded = false
                },
                onDraggingStateChanged = { dragging ->
                    isDraggingSlider = dragging
                    if (!dragging) interactionCounter++
                },
                onToggleFullscreen = {
                    interactionCounter++
                    hostView?.toggleFullscreen()
                },
                onSpeedClick = {
                    interactionCounter++
                    onSpeedClick()
                },
                onToggleLock = {
                    isLocked = !isLocked
                    isControlsVisible = !isLocked
                    interactionCounter++
                },
                onToggleDanmaku = {
                    danmakuEnabled = !danmakuEnabled
                    interactionCounter++
                },
                onToggleSubtitle = {
                    subtitleEnabled = !subtitleEnabled
                    interactionCounter++
                },
                onQualityClick = {
                    interactionCounter++
                    lastUrlOrQualitySwitchPosMs = currentPositionMs
                    onQualityClick()
                },
                topTrailingContent = topTrailingContent,
                bannerContent = bannerContent
            )

            AnimatedVisibility(
                visible = showResumeBanner && !isLocked,
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 20.dp, bottom = 92.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .background(Color(0xD91A1C20), RoundedCornerShape(20.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "已为你续播至 ${formatPlaybackTime(resumeBannerPositionMs)}",
                        color = Color.White,
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "重新开始",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable {
                            hostView?.seekTo(0L)
                            if (progressKey.isNotEmpty()) {
                                VodProgressStore.clearProgress(progressKey)
                            }
                            showResumeBanner = false
                        }
                    )
                }
            }
        }
    }
}
