package com.kit.video.vod

import androidx.media3.exoplayer.RenderersFactory
import com.kit.video.AudioPolicy
import com.kit.video.VideoPlaybackState
import com.kit.video.VideoPlayerError
import com.kit.video.VideoScaleMode

/**
 * 工业级 VOD 播放控制器 (VodPlayer)
 *
 * 与 [VodPlayerView] 配合实现受控播放（也可由 [VodPlayerView] 声明式重载内部自动托管）。
 * 支持 `muted`、`loop`、`scaleMode`、`audioPolicy`（默认 [AudioPolicy.EXCLUSIVE] 独占音频焦点）、
 * 事件驱动回调（无轮询）以及独立实例 `release()`。
 */
class VodPlayer(
    muted: Boolean = false,
    loop: Boolean = false,
    scaleMode: VideoScaleMode = VideoScaleMode.FIT,
    audioPolicy: AudioPolicy = AudioPolicy.EXCLUSIVE
) {
    internal var hostView: VodSurfaceHostView? = null
        private set

    var isMuted: Boolean = muted
        set(value) {
            field = value
            hostView?.isMuted = value
        }

    var isLooping: Boolean = loop
        set(value) {
            field = value
            hostView?.isLooping = value
        }

    var scaleMode: VideoScaleMode = scaleMode
        set(value) {
            field = value
            hostView?.scaleMode = value
        }

    var audioPolicy: AudioPolicy = audioPolicy
        set(value) {
            field = value
            hostView?.audioPolicy = value
        }

    var speed: Float = 1.0f
        set(value) {
            val clamped = value.coerceIn(0.25f, 4.0f)
            field = clamped
            hostView?.setSpeed(clamped)
        }

    var playbackState: VideoPlaybackState = VideoPlaybackState.IDLE
        internal set

    var onStateChanged: ((VideoPlaybackState) -> Unit)? = null
    var onFirstFrameRendered: (() -> Unit)? = null
    var onError: ((VideoPlayerError) -> Unit)? = null

    val isPlaying: Boolean
        get() = hostView?.player?.isPlaying == true

    val currentPositionMs: Long
        get() = hostView?.player?.currentPosition?.coerceAtLeast(0L) ?: 0L

    val bufferedPositionMs: Long
        get() = hostView?.player?.bufferedPosition?.coerceAtLeast(0L) ?: 0L

    val durationMs: Long
        get() = hostView?.player?.duration?.takeIf { it > 0L } ?: 0L

    internal fun attachHost(host: VodSurfaceHostView) {
        hostView = host
        host.isMuted = isMuted
        host.isLooping = isLooping
        host.scaleMode = scaleMode
        host.audioPolicy = audioPolicy
        host.setSpeed(speed)
    }

    internal fun detachHost(host: VodSurfaceHostView) {
        if (hostView === host) {
            hostView = null
        }
    }

    fun setSource(
        url: String,
        cacheKey: String? = null,
        initialPositionMs: Long = 0L,
        autoPlay: Boolean = true,
        renderersFactory: RenderersFactory? = null
    ) {
        hostView?.playUrl(
            url = url,
            cacheKey = cacheKey,
            initialPositionMs = initialPositionMs,
            autoPlay = autoPlay,
            renderersFactory = renderersFactory
        )
    }

    fun play() {
        hostView?.play()
    }

    fun pause() {
        hostView?.pause()
    }

    fun stop() {
        hostView?.stop()
    }

    fun seekTo(positionMs: Long) {
        hostView?.seekTo(positionMs)
    }

    fun setPlaybackSpeed(speed: Float) {
        this.speed = speed
    }

    fun release() {
        hostView?.release()
        hostView = null
        onStateChanged = null
        onFirstFrameRendered = null
        onError = null
        playbackState = VideoPlaybackState.IDLE
    }
}
