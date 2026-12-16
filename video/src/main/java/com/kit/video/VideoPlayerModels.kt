package com.kit.video

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout

/**
 * 视频画面缩放/裁剪模式（双端对齐）
 */
enum class VideoScaleMode {
    /** 等比完整适应容器（可能有黑边） */
    FIT,
    /** 等比铺满容器并裁剪多余边缘 */
    FILL,
    /** 拉伸铺满整个容器宽高 */
    STRETCH;

    @OptIn(UnstableApi::class)
    internal fun toMedia3ResizeMode(): Int = when (this) {
        FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
}

/**
 * 音频焦点与混音策略（双端对齐）
 */
enum class AudioPolicy {
    /** 不抢占系统音频焦点，与其他音乐/多实例自然混音（Feed / 静默背景默认） */
    AMBIENT_MIX,
    /** 独占音频焦点，暂停外部音频播放（VOD 默认） */
    EXCLUSIVE,
    /** 临时压低其他音频音量（如提示类短片） */
    DUCK_OTHERS,
    /** 完全不参与系统音频焦点/AudioSession 调度 */
    NONE
}

/**
 * 播放器统一生命周期状态（双端对齐）
 */
enum class VideoPlaybackState {
    IDLE,
    BUFFERING,
    READY,
    PLAYING,
    PAUSED,
    ENDED,
    ERROR
}

/**
 * Android 底层渲染视图类型（仅在非 headless/普通场景中决定 SurfaceView 或 TextureView）
 */
enum class VideoSurfaceType {
    /** TextureView：支持 Compose 圆角裁剪、透明度动画与多实例叠加 */
    TEXTURE_VIEW,
    /** SurfaceView：硬件独立合成层，功耗更低、适合全屏点播 */
    SURFACE_VIEW
}

/**
 * 播放器统一错误模型
 */
data class VideoPlayerError(
    val code: Int,
    val message: String,
    val cause: Throwable? = null
) {
    companion object {
        internal fun from(error: PlaybackException): VideoPlayerError = VideoPlayerError(
            code = error.errorCode,
            message = error.localizedMessage ?: error.errorCodeName,
            cause = error
        )
    }
}

/**
 * 内部音频策略与 DUCK 焦点辅助器
 */
internal class AudioPolicyCoordinator(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = runCatching {
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }.getOrNull()

    private var duckFocusRequest: AudioFocusRequest? = null
    private val legacyDuckListener = AudioManager.OnAudioFocusChangeListener { }

    val media3AudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    fun shouldExoHandleAudioFocus(policy: AudioPolicy, muted: Boolean): Boolean {
        return !muted && policy == AudioPolicy.EXCLUSIVE
    }

    fun updatePlaybackFocus(policy: AudioPolicy, muted: Boolean, isPlayingIntent: Boolean) {
        if (policy != AudioPolicy.DUCK_OTHERS || muted || !isPlayingIntent) {
            abandonDuckFocus()
            return
        }
        requestDuckFocus()
    }

    private fun requestDuckFocus() {
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (duckFocusRequest == null) {
                    val attrs = AndroidAudioAttributes.Builder()
                        .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                        .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                    duckFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(legacyDuckListener)
                        .build()
                }
                duckFocusRequest?.let { manager.requestAudioFocus(it) }
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    legacyDuckListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        }
    }

    fun abandonDuckFocus() {
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                duckFocusRequest?.let { manager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(legacyDuckListener)
            }
        }
    }
}
