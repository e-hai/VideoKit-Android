package com.kit.video.feed

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.annotation.RawRes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.RawResourceDataSource
import androidx.media3.exoplayer.source.MediaSource
import com.kit.video.cache.VideoCacheManager

/**
 * Feed 模块专用数据源构建与预加载桥接类（统一委托底层 [VideoCacheManager]）
 */
@OptIn(UnstableApi::class)
object FeedMediaHelper {

    fun createRawMediaSource(context: Context, @RawRes rawRes: Int): MediaSource {
        val rawResourceDataSource = RawResourceDataSource(context)
        val videoUri = Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName)
            .path(rawRes.toString())
            .build()
        val dataSpec = DataSpec(videoUri)
        try {
            rawResourceDataSource.open(dataSpec)
        } catch (e: RawResourceDataSource.RawResourceDataSourceException) {
            throw RuntimeException("打开 raw 资源失败", e)
        }
        val uri = rawResourceDataSource.uri ?: throw RuntimeException("未找到 raw 资源 URI")
        return createProgressiveMediaSource(context, uri)
    }

    @JvmOverloads
    fun createMediaSource(
        context: Context,
        uri: Uri,
        cacheKey: String? = null
    ): MediaSource {
        return createProgressiveMediaSource(context, uri, cacheKey)
    }

    private fun createProgressiveMediaSource(
        context: Context,
        uri: Uri,
        cacheKey: String? = null
    ): MediaSource {
        return VideoCacheManager.createMediaSource(context, uri, cacheKey)
    }

    /**
     * 后台异步线程预加载队列 (Preload Queue)
     */
    @JvmOverloads
    fun preloadNextVideo(
        context: Context,
        videoUrl: String?,
        cacheKey: String? = null
    ) {
        VideoCacheManager.preload(context, videoUrl, cacheKey = cacheKey)
    }

    /**
     * 双向预加载队列 (Bidirectional Preload Queue)
     */
    fun preloadBidirectional(context: Context, prevVideoUrl: String?, nextVideoUrl: String?) {
        VideoCacheManager.preloadBidirectional(context, prevVideoUrl, nextVideoUrl)
    }

    fun getCacheFactory(context: Context): DataSource.Factory {
        return VideoCacheManager.getCacheDataSourceFactory(context)
    }
}
