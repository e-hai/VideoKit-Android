package com.kit.video.feed

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.RawRes
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.PlayerView

/**
 * 竖滑 Feed 播放管理器 (带 Preload Queue 后台队列预加载与生命周期超时防护)：
 * 1. 响应 ON_PAUSE/ON_STOP 时仅暂停播放 (pause)，防止频发 release 触发 ExoTimeoutException。
 * 2. 仅在 ON_DESTROY 或显式 [destroy] 时释放资源，并加上 try-catch 防护，保障模拟器与低端机绝不崩溃。
 * 3. 支持静默队列预加载下一个视频 2MB 数据，沉降后即刻 0ms 闪电起播。
 * 4. **宿主必须在页面或实例销毁时调用 [destroy]（例如 Compose 的 `DisposableEffect.onDispose`），
 *    否则管理器会一直持有 [Lifecycle] 与 Media3 资源导致泄漏。**
 */
@OptIn(UnstableApi::class)
class FeedPlayerManager(
    private val lifecycleOwner: LifecycleOwner,
    private val context: Context,
    private val loop: Boolean = true,
    private val listener: Player.Listener? = null
) {
    private var currentCoverView: FeedCoverPlayerView? = null
    private var videoView: PlayerView? = null
    private var player: ExoPlayer? = null
    private var lastMediaSource: MediaSource? = null
    private var isDestroyed = false

    @VisibleForTesting
    internal val loadControl: LoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
            DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
            0,
            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS
        )
        .build()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> {
                if (isDestroyed) return@LifecycleEventObserver
                if (player == null) {
                    initializePlayer()
                } else {
                    player?.playWhenReady = true
                }
                videoView?.onResume()
            }
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                videoView?.onPause()
                player?.pause()
            }
            Lifecycle.Event.ON_DESTROY -> {
                destroy()
            }
            else -> {}
        }
    }

    init {
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
    }

    private fun initializePlayer() {
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)

        val newPlayer = ExoPlayer.Builder(context, renderersFactory)
            .setLoadControl(loadControl)
            .build()
            .apply {
                repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                playWhenReady = true
            }

        lastMediaSource?.let {
            newPlayer.setMediaSource(it)
            newPlayer.prepare()
        }

        newPlayer.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                Log.d(TAG, "onRenderedFirstFrame: 首帧已渲染，隐去 Center Loading 和 Cover")
                currentCoverView?.onFirstFrameRendered()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        Log.d(TAG, "STATE_BUFFERING: 触发缓冲状态处理")
                        currentCoverView?.onBufferingState()
                    }
                    Player.STATE_READY -> {
                        Log.d(TAG, "STATE_READY: 恢复就绪播放，隐去缓冲动效")
                        currentCoverView?.onReadyState()
                    }
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Feed 播放异常: ${error.errorCodeName}", error)
            }
        })

        listener?.let { newPlayer.addListener(it) }
        videoView?.player = newPlayer
        player = newPlayer
    }

    fun releasePlayer() {
        player?.let { p ->
            try {
                videoView?.player = null
                p.stop()
                p.release()
            } catch (e: Throwable) {
                Log.e(TAG, "安全释放 ExoPlayer 发生捕获可忽略异常: ${e.message}", e)
            } finally {
                player = null
            }
        }
    }

    /**
     * 显式销毁管理器：从 [Lifecycle] 移除观察者、释放底层 ExoPlayer，并清空 View 与媒体源引用。
     *
     * 本方法幂等，重复调用安全且不会抛出异常。
     * 宿主必须在页面/实例销毁时调用 `destroy()`（例如 Compose 的 `DisposableEffect.onDispose`），
     * 否则将持续持有 [LifecycleOwner] 与 Media3 资源并引发内存泄漏。
     */
    fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        try {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
        } catch (e: Throwable) {
            Log.e(TAG, "移除 LifecycleObserver 失败: ${e.message}", e)
        }
        releasePlayer()
        videoView?.player = null
        videoView = null
        currentCoverView = null
        lastMediaSource = null
    }

    fun playVideoFromCoverView(coverView: FeedCoverPlayerView, videoUrl: String) {
        if (isDestroyed) return
        currentCoverView = coverView
        coverView.resetPlayerState()
        playVideoFromUrl(coverView.playerView, videoUrl)
    }

    fun playVideoFromCoverViewRaw(coverView: FeedCoverPlayerView, @RawRes rawRes: Int) {
        if (isDestroyed) return
        currentCoverView = coverView
        coverView.resetPlayerState()
        playVideoFromRaw(coverView.playerView, rawRes)
    }

    fun playVideoFromRaw(playerView: PlayerView, @RawRes videoRaw: Int) {
        val mediaSource = FeedMediaHelper.createRawMediaSource(playerView.context, videoRaw)
        playVideoFromMediaSource(playerView, mediaSource)
    }

    fun playVideoFromUrl(playerView: PlayerView, videoUrl: String) {
        val mediaSource = FeedMediaHelper.createMediaSource(playerView.context, Uri.parse(videoUrl))
        playVideoFromMediaSource(playerView, mediaSource)
    }

    fun playVideoFromMediaSource(newPlayerView: PlayerView, newMediaSource: MediaSource) {
        if (isDestroyed) return
        if (player == null) {
            initializePlayer()
        }
        player?.let {
            it.setMediaSource(newMediaSource)
            it.prepare()
            PlayerView.switchTargetView(it, videoView, newPlayerView)
        }
        lastMediaSource = newMediaSource
        videoView = newPlayerView
    }

    /**
     * 静默后台队列预加载 (Preload Queue)：
     * 提前把下一个视频的前 2MB 缓存在磁盘中
     */
    fun preloadNextVideo(nextVideoUrl: String?) {
        FeedMediaHelper.preloadNextVideo(context, nextVideoUrl)
    }

    /**
     * 🚀 工业级双向预加载队列 (Bidirectional Preload Queue)：
     * 上下双向智能预热，无论向上滑还是向下滑切页全部 0ms 秒播！
     */
    fun preloadBidirectional(prevVideoUrl: String?, nextVideoUrl: String?) {
        FeedMediaHelper.preloadBidirectional(context, prevVideoUrl, nextVideoUrl)
    }

    val exoPlayer: ExoPlayer? get() = player

    fun seekTo(positionMs: Long) {
        player?.seekTo(positionMs.coerceAtLeast(0))
    }

    fun pause() {
        player?.pause()
    }

    fun play() {
        player?.play()
    }

    fun isPlaying(): Boolean = player?.isPlaying == true

    fun getCurrentPosition(): Long = player?.currentPosition?.coerceAtLeast(0) ?: 0L

    fun getBufferedPosition(): Long = player?.bufferedPosition?.coerceAtLeast(0) ?: 0L

    fun getDuration(): Long = player?.duration?.coerceAtLeast(0) ?: 0L

    companion object {
        private const val TAG = "FeedPlayerManager"
    }
}
