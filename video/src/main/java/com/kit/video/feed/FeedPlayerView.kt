package com.kit.video.feed

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kit.video.AudioPolicy
import com.kit.video.VideoPlaybackState
import com.kit.video.VideoPlayerError
import com.kit.video.VideoScaleMode
import com.kit.video.VideoSurfaceType
import kotlinx.coroutines.delay

/**
 * 声明式 Feed 播放器视图（独立实例模式）：
 * 自动创建并托管独立 [FeedPlayerManager]，组件退出组合时自动调用 `release()`。
 *
 * 当 `showOverlay = false`（默认 headless 模式）时：
 * - 隐藏封面、居中 Loading、底部呼吸灯、暂停图标与底部进度条；
 * - 不注册任何触摸/手势监听（触摸完全透传给外层卡片或按钮）；
 * - 零进度轮询定时器，仅保留事件驱动回调。
 */
@Composable
fun FeedPlayerView(
    url: String,
    modifier: Modifier = Modifier,
    cacheKey: String? = null,
    showOverlay: Boolean = false,
    muted: Boolean = false,
    loop: Boolean = true,
    scaleMode: VideoScaleMode = VideoScaleMode.FILL,
    audioPolicy: AudioPolicy = AudioPolicy.AMBIENT_MIX,
    surfaceType: VideoSurfaceType = VideoSurfaceType.TEXTURE_VIEW,
    autoPlay: Boolean = true,
    bindLifecycle: Boolean = false,
    onStateChanged: ((VideoPlaybackState) -> Unit)? = null,
    onFirstFrameRendered: (() -> Unit)? = null,
    onError: ((VideoPlayerError) -> Unit)? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = if (bindLifecycle) LocalLifecycleOwner.current else null
    val manager = remember(lifecycleOwner) {
        FeedPlayerManager(
            lifecycleOwner = lifecycleOwner,
            context = context,
            loop = loop
        )
    }

    DisposableEffect(manager) {
        onDispose {
            manager.release()
        }
    }

    FeedPlayerView(
        manager = manager,
        modifier = modifier,
        url = url,
        cacheKey = cacheKey,
        showOverlay = showOverlay,
        muted = muted,
        loop = loop,
        scaleMode = scaleMode,
        audioPolicy = audioPolicy,
        surfaceType = surfaceType,
        autoPlay = autoPlay,
        isActivePage = true,
        onStateChanged = onStateChanged,
        onFirstFrameRendered = onFirstFrameRendered,
        onError = onError
    )
}

/**
 * 受控式 Feed 播放器视图（外部共享/托管 [FeedPlayerManager] 模式）：
 * 适合 VerticalPager 滑屏复用单内核或列表多卡片精细控制场景。
 */
@Composable
fun FeedPlayerView(
    manager: FeedPlayerManager,
    modifier: Modifier = Modifier,
    url: String? = null,
    cacheKey: String? = null,
    showOverlay: Boolean = true,
    muted: Boolean? = null,
    loop: Boolean? = null,
    scaleMode: VideoScaleMode = VideoScaleMode.FILL,
    audioPolicy: AudioPolicy? = null,
    surfaceType: VideoSurfaceType = VideoSurfaceType.TEXTURE_VIEW,
    autoPlay: Boolean = true,
    isActivePage: Boolean = true,
    externalIsPaused: Boolean? = null,
    onTogglePlayPause: (() -> Unit)? = null,
    onStateChanged: ((VideoPlaybackState) -> Unit)? = null,
    onFirstFrameRendered: (() -> Unit)? = null,
    onError: ((VideoPlayerError) -> Unit)? = null
) {
    val latestOnState by rememberUpdatedState(onStateChanged)
    val latestOnFirstFrame by rememberUpdatedState(onFirstFrameRendered)
    val latestOnError by rememberUpdatedState(onError)
    val latestOnToggle by rememberUpdatedState(onTogglePlayPause)

    var coverViewRef by remember { mutableStateOf<FeedCoverPlayerView?>(null) }
    var internalPaused by remember { mutableStateOf(false) }
    var currentPosMs by remember { mutableLongStateOf(0L) }
    var bufferedPosMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }

    val effectivePaused = externalIsPaused ?: internalPaused

    LaunchedEffect(manager, muted) {
        if (muted != null) manager.isMuted = muted
    }
    LaunchedEffect(manager, loop) {
        if (loop != null) manager.isLooping = loop
    }
    LaunchedEffect(manager, scaleMode) {
        manager.scaleMode = scaleMode
        coverViewRef?.setScaleMode(scaleMode)
    }
    LaunchedEffect(manager, audioPolicy) {
        if (audioPolicy != null) manager.audioPolicy = audioPolicy
    }

    LaunchedEffect(manager, latestOnState, latestOnFirstFrame, latestOnError) {
        if (latestOnState != null) {
            manager.onStateChanged = { latestOnState?.invoke(it) }
        }
        if (latestOnFirstFrame != null) {
            manager.onFirstFrameRendered = { latestOnFirstFrame?.invoke() }
        }
        if (latestOnError != null) {
            manager.onError = { latestOnError?.invoke(it) }
        }
    }

    LaunchedEffect(manager, coverViewRef, url, cacheKey, isActivePage, autoPlay) {
        val coverView = coverViewRef ?: return@LaunchedEffect
        if (isActivePage && !url.isNullOrBlank()) {
            internalPaused = !autoPlay
            if (showOverlay) {
                manager.playVideoFromUrl(coverView, url, cacheKey)
                if (!autoPlay) manager.pause()
            } else {
                manager.attachCoverView(coverView)
                manager.setSource(url, cacheKey = cacheKey, autoPlay = autoPlay)
            }
        }
    }

    // 仅在 showOverlay = true 且当前处于激活页时刷新底部微型进度条；headless 模式零轮询
    LaunchedEffect(showOverlay, isActivePage, effectivePaused, manager) {
        if (!showOverlay || !isActivePage) return@LaunchedEffect
        while (true) {
            currentPosMs = manager.currentPositionMs
            bufferedPosMs = manager.bufferedPositionMs
            durationMs = manager.durationMs
            delay(150L)
        }
    }

    val containerModifier = if (showOverlay) {
        modifier.pointerInput(manager, isActivePage) {
            detectTapGestures(
                onTap = {
                    val customToggle = latestOnToggle
                    if (customToggle != null) {
                        customToggle()
                    } else if (isActivePage) {
                        if (manager.isPlaying) {
                            manager.pause()
                            internalPaused = true
                        } else {
                            manager.play()
                            internalPaused = false
                        }
                    }
                }
            )
        }
    } else {
        modifier
    }

    Box(modifier = containerModifier) {
        AndroidView(
            factory = { ctx ->
                FeedCoverPlayerView(ctx, surfaceType = surfaceType).apply {
                    setScaleMode(scaleMode)
                    setHeadlessMode(!showOverlay)
                    coverViewRef = this
                }
            },
            update = { view ->
                coverViewRef = view
                view.setScaleMode(scaleMode)
                view.setHeadlessMode(!showOverlay)
            },
            modifier = Modifier.fillMaxSize()
        )

        if (showOverlay) {
            AnimatedVisibility(
                visible = isActivePage && effectivePaused,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "已暂停",
                    tint = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(72.dp)
                )
            }

            if (isActivePage && durationMs > 0L) {
                FeedMicroProgressBar(
                    currentPositionMs = currentPosMs,
                    bufferedPositionMs = bufferedPosMs,
                    durationMs = durationMs,
                    onSeekTo = { targetMs ->
                        manager.seekTo(targetMs)
                        currentPosMs = targetMs
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                )
            }
        }
    }
}
