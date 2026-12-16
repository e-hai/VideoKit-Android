package com.kit.video.feed

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.RawRes
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.PlayerView
import com.kit.video.AudioPolicy
import com.kit.video.AudioPolicyCoordinator
import com.kit.video.VideoPlaybackState
import com.kit.video.VideoPlayerError
import com.kit.video.VideoScaleMode

/**
 * 工业级 Feed 通用播放控制器 (FeedPlayerManager)
 *
 * 1. 支持独立无 Lifecycle 绑定模式 (`lifecycleOwner = null`) 或随宿主生命周期安全托管；
 * 2. 内置 `muted`、`loop`、`scaleMode`、`audioPolicy`（默认 [AudioPolicy.AMBIENT_MIX] 多实例混音不抢焦点）；
 * 3. 提供统一事件驱动回调（[onStateChanged] / [onFirstFrameRendered] / [onError]），无任何轮询定时器；
 * 4. Lifecycle 安全防护：`ON_PAUSE`/`ON_STOP` 仅调用 `pause()`；退出必须调用 [release]（或等价 [destroy]）防止 `ExoTimeoutException` 与资源泄漏。
 */
@OptIn(UnstableApi::class)
class FeedPlayerManager(
    private val lifecycleOwner: LifecycleOwner? = null,
    private val context: Context,
    loop: Boolean = true,
    private val listener: Player.Listener? = null
) {

    /**
     * 独立受控便捷构造器：不强制绑定 LifecycleOwner，适合列表卡片、多实例并发与后台预热。
     */
    @JvmOverloads
    constructor(
        context: Context,
        loop: Boolean = true,
        listener: Player.Listener? = null
    ) : this(lifecycleOwner = null, context = context, loop = loop, listener = listener)

    companion object {
        private const val TAG = "FeedPlayerManager"
    }

    var exoPlayer: ExoPlayer? = null
        private set

    private val appContext: Context = context.applicationContext ?: context
    private val audioCoordinator = AudioPolicyCoordinator(appContext)

    private var videoView: PlayerView? = null
    private var currentCoverView: FeedCoverPlayerView? = null
    private var lastMediaSource: MediaSource? = null
    var currentSpeed: Float = 1.0f
        internal set
    private var isFirstFrameRendered: Boolean = false
    private var isDestroyed: Boolean = false

    @Volatile
    var playbackState: VideoPlaybackState = VideoPlaybackState.IDLE
        private set

    var isMuted: Boolean = false
        set(value) {
            field = value
            exoPlayer?.volume = if (value) 0f else 1f
            applyAudioPolicy()
        }

    var isLooping: Boolean = loop
        set(value) {
            field = value
            exoPlayer?.repeatMode = if (value) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }

    var scaleMode: VideoScaleMode = VideoScaleMode.FILL
        set(value) {
            field = value
            val resize = value.toMedia3ResizeMode()
            videoView?.resizeMode = resize
            currentCoverView?.setScaleMode(value)
        }

    var audioPolicy: AudioPolicy = AudioPolicy.AMBIENT_MIX
        set(value) {
            field = value
            applyAudioPolicy()
        }

    var onStateChanged: ((VideoPlaybackState) -> Unit)? = null
    var onFirstFrameRendered: (() -> Unit)? = null
    var onError: ((VideoPlayerError) -> Unit)? = null

    internal val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(1500, 15000, 300, 800)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                pause()
            }
            Lifecycle.Event.ON_DESTROY -> {
                release()
            }
            else -> {}
        }
    }

    init {
        lifecycleOwner?.lifecycle?.addObserver(lifecycleObserver)
    }

    private fun emitState(newState: VideoPlaybackState) {
        if (playbackState == newState) return
        playbackState = newState
        onStateChanged?.invoke(newState)
    }

    private fun applyAudioPolicy() {
        val player = exoPlayer ?: return
        val handleFocus = audioCoordinator.shouldExoHandleAudioFocus(audioPolicy, isMuted)
        player.setAudioAttributes(audioCoordinator.media3AudioAttributes, handleFocus)
        audioCoordinator.updatePlaybackFocus(audioPolicy, isMuted, player.playWhenReady)
    }

    private fun initPlayerIfNeeded() {
        if (exoPlayer == null && !isDestroyed) {
            exoPlayer = ExoPlayer.Builder(appContext)
                .setLoadControl(loadControl)
                .build().apply {
                    repeatMode = if (isLooping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                    volume = if (isMuted) 0f else 1f
                    setAudioAttributes(
                        audioCoordinator.media3AudioAttributes,
                        audioCoordinator.shouldExoHandleAudioFocus(audioPolicy, isMuted)
                    )
                    addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(state: Int) {
                            when (state) {
                                Player.STATE_IDLE -> {
                                    emitState(VideoPlaybackState.IDLE)
                                }
                                Player.STATE_BUFFERING -> {
                                    emitState(VideoPlaybackState.BUFFERING)
                                    currentCoverView?.onVideoBufferingStart(isFirstFrameRendered)
                                }
                                Player.STATE_READY -> {
                                    currentCoverView?.onVideoBufferingEnd()
                                    emitState(if (playWhenReady) VideoPlaybackState.PLAYING else VideoPlaybackState.READY)
                                }
                                Player.STATE_ENDED -> {
                                    currentCoverView?.onVideoBufferingEnd()
                                    audioCoordinator.abandonDuckFocus()
                                    emitState(VideoPlaybackState.ENDED)
                                }
                            }
                            listener?.onPlaybackStateChanged(state)
                        }

                        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                            audioCoordinator.updatePlaybackFocus(audioPolicy, isMuted, playWhenReady)
                            val pState = this@FeedPlayerManager.playbackState
                            if (pState == VideoPlaybackState.PLAYING || pState == VideoPlaybackState.PAUSED || pState == VideoPlaybackState.READY) {
                                emitState(if (playWhenReady) VideoPlaybackState.PLAYING else VideoPlaybackState.PAUSED)
                            }
                            listener?.onPlayWhenReadyChanged(playWhenReady, reason)
                        }

                        override fun onRenderedFirstFrame() {
                            if (!isFirstFrameRendered) {
                                isFirstFrameRendered = true
                                currentCoverView?.onFirstFrameRendered()
                                onFirstFrameRendered?.invoke()
                            } else {
                                currentCoverView?.onFirstFrameRendered()
                            }
                            listener?.onRenderedFirstFrame()
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            Log.e(TAG, "ExoPlayer 播放异常: ${error.errorCodeName}", error)
                            audioCoordinator.abandonDuckFocus()
                            currentCoverView?.onVideoBufferingEnd()
                            emitState(VideoPlaybackState.ERROR)
                            onError?.invoke(VideoPlayerError.from(error))
                            listener?.onPlayerError(error)
                        }
                    })
                }
        }
    }

    /**
     * 绑定外部 Media3 [PlayerView]（用于无预设 Overlay 宿主或自定义 View 复用）。
     */
    fun attachPlayerView(playerView: PlayerView?) {
        if (isDestroyed) return
        initPlayerIfNeeded()
        if (this.videoView != null && this.videoView !== playerView) {
            this.videoView?.player = null
        }
        this.videoView = playerView
        playerView?.let { pv ->
            pv.useController = false
            pv.resizeMode = scaleMode.toMedia3ResizeMode()
            pv.player = exoPlayer
        }
    }

    internal fun attachCoverView(coverView: FeedCoverPlayerView?) {
        if (this.currentCoverView !== coverView) {
            this.currentCoverView?.playerView?.player = null
        }
        this.currentCoverView = coverView
        coverView?.setScaleMode(scaleMode)
        attachPlayerView(coverView?.playerView)
    }

    /**
     * 纯播放器设置并加载片源（支持自定义 cacheKey，无 View 绑定时亦可独立音频/缓冲准备）。
     */
    @JvmOverloads
    fun setSource(
        url: String,
        cacheKey: String? = null,
        autoPlay: Boolean = true
    ) {
        if (isDestroyed || url.isBlank()) return
        val mediaSource = FeedMediaHelper.createMediaSource(appContext, Uri.parse(url), cacheKey)
        startMediaSource(mediaSource, autoPlay)
    }

    internal fun playVideoFromUrl(
        coverView: FeedCoverPlayerView,
        url: String,
        cacheKey: String? = null
    ) {
        if (isDestroyed) return
        attachCoverView(coverView)
        coverView.showCover()
        coverView.showBuffering()
        setSource(url, cacheKey = cacheKey, autoPlay = true)
    }

    @JvmOverloads
    fun playVideoFromUrl(
        playerView: PlayerView,
        url: String,
        cacheKey: String? = null
    ) {
        if (isDestroyed) return
        currentCoverView = null
        attachPlayerView(playerView)
        setSource(url, cacheKey = cacheKey, autoPlay = true)
    }

    fun playVideoFromRaw(playerView: PlayerView, @RawRes rawRes: Int) {
        if (isDestroyed) return
        currentCoverView = null
        attachPlayerView(playerView)
        val mediaSource = FeedMediaHelper.createRawMediaSource(appContext, rawRes)
        startMediaSource(mediaSource, autoPlay = true)
    }

    private fun startMediaSource(mediaSource: MediaSource, autoPlay: Boolean) {
        initPlayerIfNeeded()
        val player = exoPlayer ?: return
        isFirstFrameRendered = false
        lastMediaSource = mediaSource
        player.repeatMode = if (isLooping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.volume = if (isMuted) 0f else 1f
        player.setMediaSource(mediaSource)
        player.playbackParameters = PlaybackParameters(currentSpeed)
        player.playWhenReady = autoPlay
        applyAudioPolicy()
        emitState(VideoPlaybackState.BUFFERING)
        player.prepare()
    }

    fun play() {
        exoPlayer?.let {
            it.playWhenReady = true
            it.play()
            audioCoordinator.updatePlaybackFocus(audioPolicy, isMuted, true)
        }
    }

    fun pause() {
        exoPlayer?.let {
            it.pause()
            audioCoordinator.abandonDuckFocus()
            if (playbackState == VideoPlaybackState.PLAYING) {
                emitState(VideoPlaybackState.PAUSED)
            }
        }
    }

    fun stop() {
        exoPlayer?.let {
            it.stop()
            audioCoordinator.abandonDuckFocus()
            emitState(VideoPlaybackState.IDLE)
        }
    }

    fun seekTo(positionMs: Long) {
        exoPlayer?.seekTo(positionMs.coerceAtLeast(0L))
    }

    @JvmOverloads
    fun preloadNextVideo(videoUrl: String?, cacheKey: String? = null) {
        FeedMediaHelper.preloadNextVideo(appContext, videoUrl, cacheKey)
    }

    fun preloadBidirectional(prevVideoUrl: String?, nextVideoUrl: String?) {
        FeedMediaHelper.preloadBidirectional(appContext, prevVideoUrl, nextVideoUrl)
    }

    fun setSpeed(speed: Float) {
        if (isDestroyed || !speed.isFinite() || speed <= 0f) return
        val target = speed.coerceIn(0.5f, 3.0f)
        currentSpeed = target
        exoPlayer?.playbackParameters = PlaybackParameters(target)
    }

    fun currentSpeed(): Float = currentSpeed

    val currentPositionMs: Long
        get() = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L

    val bufferedPositionMs: Long
        get() = exoPlayer?.bufferedPosition?.coerceAtLeast(0L) ?: 0L

    val durationMs: Long
        get() = exoPlayer?.duration?.takeIf { it > 0L } ?: 0L

    val isPlaying: Boolean
        get() = exoPlayer?.isPlaying == true

    /**
     * 释放内部 ExoPlayer 硬件资源（不移除 lifecycleObserver，如需彻底销毁请调用 [release]）。
     */
    fun releasePlayer() {
        try {
            audioCoordinator.abandonDuckFocus()
            exoPlayer?.release()
        } catch (e: Throwable) {
            Log.e(TAG, "ExoPlayer 释放异常: ${e.message}", e)
        } finally {
            exoPlayer = null
        }
    }

    /**
     * 彻底销毁并释放独立播放器实例，幂等安全。
     */
    fun release() {
        if (isDestroyed) return
        isDestroyed = true
        try {
            lifecycleOwner?.lifecycle?.removeObserver(lifecycleObserver)
        } catch (e: Throwable) {
            Log.e(TAG, "移除 LifecycleObserver 失败: ${e.message}", e)
        }
        releasePlayer()
        videoView?.player = null
        videoView = null
        currentCoverView = null
        lastMediaSource = null
        onStateChanged = null
        onFirstFrameRendered = null
        onError = null
        emitState(VideoPlaybackState.IDLE)
    }

    /**
     * [release] 的兼容别名。宿主必须在页面或实例销毁时调用以解除 Lifecycle 观察并释放 Media3 资源。
     */
    fun destroy() {
        release()
    }
}
