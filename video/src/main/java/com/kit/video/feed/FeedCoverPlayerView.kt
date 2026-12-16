package com.kit.video.feed

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.kit.video.R
import com.kit.video.VideoScaleMode
import com.kit.video.VideoSurfaceType

/**
 * VideoKit 内部 Feed 渲染宿主视图：
 * 封装 Media3 [PlayerView]（支持 TextureView / SurfaceView），以及封面图、防抖居中 Loading 与底部呼吸灯。
 * 外部统一通过 Compose [FeedPlayerView] 接入，不直接暴露此内部 View。
 */
@OptIn(UnstableApi::class)
internal class FeedCoverPlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    surfaceType: VideoSurfaceType = VideoSurfaceType.TEXTURE_VIEW
) : FrameLayout(context, attrs, defStyleAttr) {

    val playerView: PlayerView
    val coverImageView: ImageView
    private val centerLoadingView: ProgressBar
    private val bottomBreathingView: View

    private val mainHandler = Handler(Looper.getMainLooper())
    private var showLoadingRunnable: Runnable? = null
    private var breathingAnimator: ObjectAnimator? = null
    private var currentSurfaceType: VideoSurfaceType = surfaceType
    private var isHeadless: Boolean = false

    var boundUrl: String? = null
        private set

    init {
        setBackgroundColor(Color.BLACK)

        playerView = inflatePlayerView(context, surfaceType)
        addView(playerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        coverImageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.BLACK)
        }
        addView(coverImageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        centerLoadingView = ProgressBar(context).apply {
            isIndeterminate = true
            visibility = View.GONE
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        }
        val loadingSize = (42 * resources.displayMetrics.density).toInt()
        val loadingParams = LayoutParams(loadingSize, loadingSize).apply {
            gravity = Gravity.CENTER
        }
        addView(centerLoadingView, loadingParams)

        bottomBreathingView = View(context).apply {
            visibility = View.GONE
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    0x00FFFFFF,
                    0xAAFFFFFF.toInt(),
                    0xFFFFFFFF.toInt(),
                    0xAAFFFFFF.toInt(),
                    0x00FFFFFF
                )
            )
            alpha = 0.3f
        }
        val lineHeight = (2.5f * resources.displayMetrics.density).toInt().coerceAtLeast(3)
        val lineParams = LayoutParams(LayoutParams.MATCH_PARENT, lineHeight).apply {
            gravity = Gravity.BOTTOM
        }
        addView(bottomBreathingView, lineParams)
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
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
    }

    fun getSurfaceType(): VideoSurfaceType = currentSurfaceType

    fun setScaleMode(scaleMode: VideoScaleMode) {
        playerView.resizeMode = scaleMode.toMedia3ResizeMode()
    }

    /**
     * headless 模式下隐藏封面、Loading、底部呼吸条并让触摸完全透传给宿主容器
     */
    fun setHeadlessMode(headless: Boolean) {
        isHeadless = headless
        if (headless) {
            cancelPendingLoading()
            stopBreathingAnimation()
            coverImageView.visibility = View.GONE
            centerLoadingView.visibility = View.GONE
            bottomBreathingView.visibility = View.GONE
            playerView.setKeepContentOnPlayerReset(false)
            isClickable = false
            isFocusable = false
            playerView.isClickable = false
            playerView.isFocusable = false
        }
    }

    fun bindToManager(manager: FeedPlayerManager, url: String) {
        boundUrl = url
        manager.attachCoverView(this)
    }

    fun onVideoBufferingStart(isFirstFrameRendered: Boolean) {
        if (isHeadless) return
        if (!isFirstFrameRendered) {
            showCover()
            scheduleCenterLoading()
        } else {
            centerLoadingView.visibility = View.GONE
            startBreathingAnimation()
        }
    }

    fun onFirstFrameRendered() {
        cancelPendingLoading()
        centerLoadingView.visibility = View.GONE
        coverImageView.visibility = View.GONE
        stopBreathingAnimation()
    }

    fun onVideoBufferingEnd() {
        cancelPendingLoading()
        centerLoadingView.visibility = View.GONE
        stopBreathingAnimation()
    }

    fun showCover() {
        if (isHeadless) return
        coverImageView.visibility = View.VISIBLE
    }

    fun showBuffering() {
        if (isHeadless) return
        onVideoBufferingStart(isFirstFrameRendered = false)
    }

    fun showContent() {
        onFirstFrameRendered()
    }

    private fun scheduleCenterLoading() {
        if (isHeadless) return
        cancelPendingLoading()
        val runnable = Runnable {
            if (!isHeadless && coverImageView.visibility == View.VISIBLE) {
                centerLoadingView.visibility = View.VISIBLE
            }
        }
        showLoadingRunnable = runnable
        mainHandler.postDelayed(runnable, 200L)
    }

    private fun cancelPendingLoading() {
        showLoadingRunnable?.let { mainHandler.removeCallbacks(it) }
        showLoadingRunnable = null
    }

    private fun startBreathingAnimation() {
        if (isHeadless) return
        if (bottomBreathingView.visibility == View.VISIBLE && breathingAnimator?.isRunning == true) {
            return
        }
        bottomBreathingView.visibility = View.VISIBLE
        breathingAnimator?.cancel()
        breathingAnimator = ObjectAnimator.ofFloat(bottomBreathingView, "alpha", 0.25f, 1.0f).apply {
            duration = 650L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopBreathingAnimation() {
        breathingAnimator?.cancel()
        breathingAnimator = null
        bottomBreathingView.visibility = View.GONE
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelPendingLoading()
        stopBreathingAnimation()
    }
}
