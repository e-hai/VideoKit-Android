package com.kit.video.vod

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.util.AttributeSet
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import com.kit.video.AudioPolicy
import com.kit.video.AudioPolicyCoordinator
import com.kit.video.R
import com.kit.video.VideoPlaybackState
import com.kit.video.VideoPlayerError
import com.kit.video.VideoScaleMode
import com.kit.video.VideoSurfaceType
import com.kit.video.cache.VideoCacheManager
import kotlin.math.abs

/**
 * VideoKit 内部 VOD 渲染宿主视图：
 * 封装 Media3 [PlayerView]（支持 TextureView / SurfaceView）、亮度/音量手势、屏幕方向感知与生命周期防护。
 * 外部统一通过 Compose [VodPlayerView] 或控制器 [VodPlayer] 接入。
 */
@OptIn(UnstableApi::class)
internal class VodSurfaceHostView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    surfaceType: VideoSurfaceType = VideoSurfaceType.SURFACE_VIEW
) : FrameLayout(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "VodSurfaceHostView"
    }

    var playerView: PlayerView
        private set
    private val hudTextView: TextView

    var player: ExoPlayer? = null
        private set

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val audioCoordinator = AudioPolicyCoordinator(context)
    private var maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private var lifecycleOwner: LifecycleOwner? = null
    private var lastRenderersFactory: RenderersFactory? = null
    private var isReleased = false
    private var isFirstFrameReported = false

    @Volatile
    var playbackState: VideoPlaybackState = VideoPlaybackState.IDLE
        private set

    var isOverlayEnabled: Boolean = true
        set(value) {
            field = value
            applyTouchAndSensorMode()
        }

    var isLocked: Boolean = false
    var isMuted: Boolean = false
        set(value) {
            field = value
            player?.volume = if (value) 0f else 1f
            applyAudioPolicy()
        }

    var isLooping: Boolean = false
        set(value) {
            field = value
            player?.repeatMode = if (value) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }

    var scaleMode: VideoScaleMode = VideoScaleMode.FIT
        set(value) {
            field = value
            playerView.resizeMode = value.toMedia3ResizeMode()
        }

    var audioPolicy: AudioPolicy = AudioPolicy.EXCLUSIVE
        set(value) {
            field = value
            applyAudioPolicy()
        }

    var onSingleTapListener: (() -> Unit)? = null
    var onDoubleTapSeekListener: ((Long) -> Unit)? = null
    var onLongPressStartListener: (() -> Unit)? = null
    var onLongPressEndListener: (() -> Unit)? = null
    var onPlaybackStateChangedListener: ((Int) -> Unit)? = null
    var onPlayingChangedListener: ((Boolean) -> Unit)? = null
    var onPlayerErrorListener: ((PlaybackException) -> Unit)? = null
    var onDecoderChangedListener: ((decoderName: String, isHardware: Boolean) -> Unit)? = null
    var onFullscreenChangedListener: ((Boolean) -> Unit)? = null

    // 2.0 统一事件回调
    var onUnifiedStateChanged: ((VideoPlaybackState) -> Unit)? = null
    var onUnifiedFirstFrame: (() -> Unit)? = null
    var onUnifiedError: ((VideoPlayerError) -> Unit)? = null

    private var currentBrightness = -1f
    private var startVolumeIndex = 0
    private var gestureMode = GestureMode.NONE
    private var isLongPressing2x = false
    private var preLongPressSpeed = 1.0f

    private enum class GestureMode {
        NONE, VOLUME, BRIGHTNESS
    }

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                if (!isActivityInPipMode()) {
                    player?.pause()
                }
            }
            Lifecycle.Event.ON_DESTROY -> {
                release()
            }
            else -> {}
        }
    }

    private var isOrientationAutoFullscreenEnabled = false
    private var lastIsLandscape = false
    private val orientationListener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            if (!isOverlayEnabled || !isOrientationAutoFullscreenEnabled || isLocked || orientation == ORIENTATION_UNKNOWN) {
                return
            }
            val activity = findActivity() ?: return
            if (isSystemAutoRotateOff(activity)) return

            when (orientation) {
                in 75..105 -> if (!lastIsLandscape) {
                    lastIsLandscape = true
                    setFullscreen(true)
                }
                in 255..285 -> if (!lastIsLandscape) {
                    lastIsLandscape = true
                    setFullscreen(true)
                }
                in 345..360, in 0..15 -> if (lastIsLandscape) {
                    lastIsLandscape = false
                    setFullscreen(false)
                }
            }
        }
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            gestureMode = GestureMode.NONE
            maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            startVolumeIndex = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val window = findActivity()?.window
            currentBrightness = window?.attributes?.screenBrightness ?: -1f
            if (currentBrightness < 0) currentBrightness = 0.5f
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTapListener?.invoke()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (!isOverlayEnabled || isLocked || player == null) return
            isLongPressing2x = true
            preLongPressSpeed = player?.playbackParameters?.speed ?: 1.0f
            player?.playbackParameters = PlaybackParameters(2.0f)
            onLongPressStartListener?.invoke()
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!isOverlayEnabled || isLocked) return true
            val p = player ?: return true
            val delta = if (e.x < width / 2f) -10_000L else 10_000L
            val target = (p.currentPosition + delta).coerceIn(0L, p.duration.coerceAtLeast(0L))
            p.seekTo(target)
            showHud(if (delta > 0) "快进 10 秒" else "快退 10 秒")
            onDoubleTapSeekListener?.invoke(delta)
            return true
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            if (!isOverlayEnabled || isLocked || e1 == null) return false
            val deltaY = e1.y - e2.y
            val deltaX = abs(e1.x - e2.x)

            if (gestureMode == GestureMode.NONE) {
                if (abs(deltaY) > deltaX && abs(deltaY) > 15f) {
                    gestureMode = if (e1.x < width / 2f) GestureMode.BRIGHTNESS else GestureMode.VOLUME
                }
            }

            when (gestureMode) {
                GestureMode.BRIGHTNESS -> {
                    val percent = (deltaY / height.coerceAtLeast(1)) * 1.5f
                    val newBrightness = (currentBrightness + percent).coerceIn(0.01f, 1.0f)
                    findActivity()?.window?.let { win ->
                        val lp = win.attributes
                        lp.screenBrightness = newBrightness
                        win.attributes = lp
                    }
                    showHud("亮度 ${(newBrightness * 100).toInt()}%")
                    return true
                }
                GestureMode.VOLUME -> {
                    val percent = (deltaY / height.coerceAtLeast(1)) * 1.5f
                    val deltaVol = (percent * maxVolume).toInt()
                    val targetVol = (startVolumeIndex + deltaVol).coerceIn(0, maxVolume)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                    showHud("音量 ${(targetVol * 100 / maxVolume)}%")
                    return true
                }
                GestureMode.NONE -> return false
            }
        }
    })

    private val touchHandler = OnTouchListener { _, event ->
        if (!isOverlayEnabled) return@OnTouchListener false
        if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
            gestureMode = GestureMode.NONE
            if (isLongPressing2x) {
                isLongPressing2x = false
                player?.playbackParameters = PlaybackParameters(preLongPressSpeed)
                onLongPressEndListener?.invoke()
            }
            postDelayed({ hudTextView.visibility = View.GONE }, 700)
        }
        gestureDetector.onTouchEvent(event)
        true
    }

    init {
        setBackgroundColor(Color.BLACK)
        playerView = inflatePlayerView(context, surfaceType)
        addView(playerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        hudTextView = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(36, 18, 36, 18)
            setBackgroundColor(0xAA000000.toInt())
            visibility = View.GONE
        }
        val hudParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
        }
        addView(hudTextView, hudParams)

        applyTouchAndSensorMode()
    }

    private fun inflatePlayerView(context: Context, surfaceType: VideoSurfaceType): PlayerView {
        val layoutRes = when (surfaceType) {
            VideoSurfaceType.TEXTURE_VIEW -> R.layout.videokit_player_view_texture
            VideoSurfaceType.SURFACE_VIEW -> R.layout.videokit_player_view_surface
        }
        val inflated = runCatching {
            LayoutInflater.from(context).inflate(layoutRes, this, false) as? PlayerView
        }.getOrNull()
        return (inflated ?: PlayerView(context)).apply {
            useController = false
            resizeMode = scaleMode.toMedia3ResizeMode()
        }
    }

    private fun applyTouchAndSensorMode() {
        if (isOverlayEnabled) {
            isClickable = true
            isFocusable = true
            setOnTouchListener(touchHandler)
        } else {
            isClickable = false
            isFocusable = false
            setOnTouchListener(null)
            hudTextView.visibility = View.GONE
            orientationListener.disable()
        }
    }

    private fun isActivityInPipMode(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return findActivity()?.isInPictureInPictureMode == true
    }

    fun bindLifecycle(owner: LifecycleOwner) {
        if (lifecycleOwner === owner) return
        lifecycleOwner?.lifecycle?.removeObserver(lifecycleObserver)
        lifecycleOwner = owner
        owner.lifecycle.addObserver(lifecycleObserver)
    }

    fun enableAutoFullscreenOrientation(enable: Boolean) {
        isOrientationAutoFullscreenEnabled = enable
        if (enable && isOverlayEnabled && orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        } else {
            orientationListener.disable()
        }
    }

    fun setFullscreen(fullscreen: Boolean) {
        val activity = findActivity() ?: return
        lastIsLandscape = fullscreen
        activity.requestedOrientation = if (fullscreen) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        onFullscreenChangedListener?.invoke(fullscreen)
    }

    fun toggleFullscreen() {
        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        setFullscreen(!isLand)
    }

    private fun emitState(newState: VideoPlaybackState) {
        if (playbackState == newState) return
        playbackState = newState
        onUnifiedStateChanged?.invoke(newState)
    }

    private fun applyAudioPolicy() {
        val p = player ?: return
        val handleFocus = audioCoordinator.shouldExoHandleAudioFocus(audioPolicy, isMuted)
        p.setAudioAttributes(audioCoordinator.media3AudioAttributes, handleFocus)
        audioCoordinator.updatePlaybackFocus(audioPolicy, isMuted, p.playWhenReady)
    }

    fun playUrl(
        url: String,
        cacheKey: String? = null,
        initialPositionMs: Long = 0L,
        autoPlay: Boolean = true,
        renderersFactory: RenderersFactory? = null
    ) {
        if (isReleased || url.isBlank()) return
        if (renderersFactory !== lastRenderersFactory) {
            releaseInternalPlayer()
            lastRenderersFactory = renderersFactory
        }
        val exo = ensurePlayer(renderersFactory)
        isFirstFrameReported = false
        val mediaSource = VideoCacheManager.createMediaSource(context, url.toUri(), cacheKey)
        exo.setMediaSource(mediaSource)
        if (initialPositionMs > 0L) {
            exo.seekTo(initialPositionMs)
        }
        exo.repeatMode = if (isLooping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        exo.volume = if (isMuted) 0f else 1f
        exo.playbackParameters = PlaybackParameters(preLongPressSpeed)
        applyAudioPolicy()
        exo.playWhenReady = autoPlay
        emitState(VideoPlaybackState.BUFFERING)
        exo.prepare()
    }

    private fun ensurePlayer(renderersFactory: RenderersFactory?): ExoPlayer {
        player?.let { return it }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2500, 30_000, 500, 1500)
            .build()

        val builder = ExoPlayer.Builder(context.applicationContext)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(VideoCacheManager.createMediaSourceFactory(context))
        if (renderersFactory != null) {
            builder.setRenderersFactory(renderersFactory)
        }

        val exo = builder.build()
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                val isHardware = !decoderName.contains("ffmpeg", ignoreCase = true) &&
                    !decoderName.contains("c2.android.", ignoreCase = true) &&
                    !decoderName.contains("OMX.google.", ignoreCase = true)
                Log.i(TAG, "VOD 解码器初始化: $decoderName (isHardware=$isHardware)")
                onDecoderChangedListener?.invoke(decoderName, isHardware)
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_IDLE -> emitState(VideoPlaybackState.IDLE)
                    Player.STATE_BUFFERING -> emitState(VideoPlaybackState.BUFFERING)
                    Player.STATE_READY -> {
                        emitState(if (exo.playWhenReady) VideoPlaybackState.PLAYING else VideoPlaybackState.READY)
                    }
                    Player.STATE_ENDED -> {
                        audioCoordinator.abandonDuckFocus()
                        emitState(VideoPlaybackState.ENDED)
                    }
                }
                onPlaybackStateChangedListener?.invoke(state)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                audioCoordinator.updatePlaybackFocus(audioPolicy, isMuted, playWhenReady)
                if (playbackState == VideoPlaybackState.PLAYING || playbackState == VideoPlaybackState.PAUSED || playbackState == VideoPlaybackState.READY) {
                    emitState(if (playWhenReady) VideoPlaybackState.PLAYING else VideoPlaybackState.PAUSED)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                onPlayingChangedListener?.invoke(isPlaying)
            }

            override fun onRenderedFirstFrame() {
                if (!isFirstFrameReported) {
                    isFirstFrameReported = true
                    onUnifiedFirstFrame?.invoke()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "VOD 播放异常: ${error.errorCodeName}", error)
                audioCoordinator.abandonDuckFocus()
                emitState(VideoPlaybackState.ERROR)
                onUnifiedError?.invoke(VideoPlayerError.from(error))
                onPlayerErrorListener?.invoke(error)
            }
        })

        player = exo
        playerView.player = exo
        playerView.resizeMode = scaleMode.toMedia3ResizeMode()
        return exo
    }

    fun setSpeed(speed: Float) {
        val target = speed.coerceIn(0.25f, 4.0f)
        preLongPressSpeed = target
        player?.playbackParameters = PlaybackParameters(target)
    }

    fun play() {
        player?.let {
            it.playWhenReady = true
            it.play()
            audioCoordinator.updatePlaybackFocus(audioPolicy, isMuted, true)
        }
    }

    fun pause() {
        player?.let {
            it.pause()
            audioCoordinator.abandonDuckFocus()
            if (playbackState == VideoPlaybackState.PLAYING) {
                emitState(VideoPlaybackState.PAUSED)
            }
        }
    }

    fun stop() {
        player?.let {
            it.stop()
            audioCoordinator.abandonDuckFocus()
            emitState(VideoPlaybackState.IDLE)
        }
    }

    fun seekTo(positionMs: Long) {
        player?.seekTo(positionMs.coerceAtLeast(0L))
    }

    private fun releaseInternalPlayer() {
        audioCoordinator.abandonDuckFocus()
        playerView.player = null
        try {
            player?.release()
        } catch (e: Throwable) {
            Log.e(TAG, "VOD ExoPlayer 释放异常: ${e.message}", e)
        } finally {
            player = null
        }
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        orientationListener.disable()
        lifecycleOwner?.lifecycle?.removeObserver(lifecycleObserver)
        lifecycleOwner = null
        findActivity()?.window?.let { win ->
            val lp = win.attributes
            if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                win.attributes = lp
            }
        }
        releaseInternalPlayer()
        emitState(VideoPlaybackState.IDLE)
    }

    private fun showHud(msg: String) {
        if (!isOverlayEnabled) return
        hudTextView.text = msg
        hudTextView.visibility = View.VISIBLE
    }

    private fun isSystemAutoRotateOff(activity: Activity): Boolean {
        return try {
            Settings.System.getInt(activity.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 0
        } catch (_: Exception) {
            false
        }
    }

    private fun findActivity(): Activity? {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }
}
