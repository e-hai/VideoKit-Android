package com.kit.video.cache

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 缓存操作错误码
 */
enum class CacheErrorCode {
    INVALID_URL,
    UNSUPPORTED_FORMAT,
    NETWORK_ERROR,
    IO_ERROR,
    CANCELLED
}

/**
 * 缓存下载 / Pin 异常
 */
class VideoCacheException(
    val code: CacheErrorCode,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * 缓存下载进度快照
 */
data class CacheDownloadProgress(
    val url: String,
    val cacheKey: String,
    val bytesDownloaded: Long,
    val totalBytes: Long?,
    val fraction: Double?
)

/**
 * 可取消的缓存下载 / Pin 任务句柄
 */
interface CacheDownloadTask {
    val url: String
    val cacheKey: String
    val isCancelled: Boolean
    val isCompleted: Boolean
    fun cancel()
}

/**
 * 内部流读取抽象（使 Pin 网络拉取在无 Android Uri/SQLite 环境下也可做纯 JVM 单测）
 */
internal interface OpenedStream : AutoCloseable {
    val contentLength: Long?
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
}

internal interface StreamFetcher {
    fun open(url: String): OpenedStream
}

/**
 * 内部 LRU 缓存后端抽象（默认使用 Media3 SimpleCache，测试可注入纯内存后端）
 */
internal interface LruCacheBackend {
    fun isFullyCached(context: Context, effectiveKey: String): Boolean
    fun getCachedBytes(context: Context, effectiveKey: String): Long
    fun isPartiallyCached(context: Context, effectiveKey: String, minBytes: Long): Boolean
    fun downloadFull(
        context: Context,
        url: String,
        effectiveKey: String,
        isCancelled: () -> Boolean,
        onCancelHandleReady: (cancelAction: () -> Unit) -> Unit,
        onProgress: (bytesDownloaded: Long, totalBytes: Long?) -> Unit
    ): Long
    fun copyToFile(
        context: Context,
        url: String,
        effectiveKey: String,
        tempFile: File,
        isCancelled: () -> Boolean,
        onProgress: (bytesDownloaded: Long, totalBytes: Long?) -> Unit
    ): Boolean
    fun remove(context: Context, effectiveKey: String)
    fun clearAll(context: Context)
}

/**
 * VideoKit 工业级磁盘缓存管理中心 (VideoCacheManager)
 *
 * 1. 基于 Media3 SimpleCache 构建 1GB 空间限额 LRU 磁盘缓存池 (`cacheDir/videokit_media_cache`)
 * 2. 提供独立隔离的持久离线 Pin 存储 (`filesDir/videokit_pinned_cache`)，不受 LRU 淘汰与普通 clearCache 影响
 * 3. 支持自定义 cacheKey 与全局 cacheKeyResolver（兼容签名 URL 去重复用）
 * 4. 提供全量下载与 Pin（带实时进度、取消、并发去重、断点/全量校验与 `.m3u8`/`.mpd` 显式拒绝）
 */
@OptIn(UnstableApi::class)
object VideoCacheManager {

    private const val TAG = "VideoCacheManager"
    private const val MAX_CACHE_SIZE: Long = 1024L * 1024L * 1024L // 1 GB
    private const val DEFAULT_PRELOAD_BYTES: Long = 2L * 1024L * 1024L // 2 MB
    private const val CACHE_DIR_NAME = "videokit_media_cache"
    private const val PIN_DIR_NAME = "videokit_pinned_cache"
    private const val DOWNLOAD_BUFFER_SIZE = 64 * 1024

    /**
     * 全局缓存 Key 解析器：用于将带临时鉴权签名/token 的 URL 映射为稳定的逻辑缓存 Key
     */
    @Volatile
    var cacheKeyResolver: ((String) -> String)? = null

    @Volatile
    private var simpleCache: SimpleCache? = null

    @Volatile
    private var databaseProvider: StandaloneDatabaseProvider? = null

    private val lock = Any()
    private val preloadExecutor = Executors.newSingleThreadExecutor()
    private val downloadExecutor = Executors.newCachedThreadPool()
    private val inFlightDownloads = ConcurrentHashMap<String, ActiveTransfer<String>>()
    private val inFlightPins = ConcurrentHashMap<String, ActiveTransfer<File>>()

    /**
     * 测试/高级扩展用：可替换上游 DataSource.Factory / StreamFetcher / LruCacheBackend
     */
    @Volatile
    internal var upstreamHttpFactoryOverride: DataSource.Factory? = null

    @Volatile
    internal var streamFetcherOverride: StreamFetcher? = null

    @Volatile
    internal var lruBackendOverride: LruCacheBackend? = null

    private val media3StreamFetcher = object : StreamFetcher {
        override fun open(url: String): OpenedStream {
            val upstream = getUpstreamHttpFactory().createDataSource()
            val dataSpec = DataSpec.Builder()
                .setUri(Uri.parse(url))
                .setPosition(0L)
                .setLength(C.LENGTH_UNSET.toLong())
                .build()
            val openedLength = upstream.open(dataSpec)
            val totalBytes = if (openedLength != C.LENGTH_UNSET.toLong() && openedLength > 0L) openedLength else null
            return object : OpenedStream {
                override val contentLength: Long? = totalBytes
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val n = upstream.read(buffer, offset, length)
                    return if (n == C.RESULT_END_OF_INPUT) -1 else n
                }
                override fun close() {
                    runCatching { upstream.close() }
                }
            }
        }
    }

    private val media3LruBackend = object : LruCacheBackend {
        override fun isFullyCached(context: Context, effectiveKey: String): Boolean {
            return try {
                val cache = getSimpleCache(context)
                val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(effectiveKey))
                contentLength > 0L && cache.isCached(effectiveKey, 0L, contentLength)
            } catch (_: Exception) {
                false
            }
        }

        override fun getCachedBytes(context: Context, effectiveKey: String): Long {
            return try {
                getSimpleCache(context).getCachedBytes(effectiveKey, 0L, Long.MAX_VALUE)
            } catch (_: Exception) {
                0L
            }
        }

        override fun isPartiallyCached(context: Context, effectiveKey: String, minBytes: Long): Boolean {
            return try {
                getSimpleCache(context).isCached(effectiveKey, 0L, minBytes)
            } catch (_: Exception) {
                false
            }
        }

        override fun downloadFull(
            context: Context,
            url: String,
            effectiveKey: String,
            isCancelled: () -> Boolean,
            onCancelHandleReady: (() -> Unit) -> Unit,
            onProgress: (Long, Long?) -> Unit
        ): Long {
            val cache = getSimpleCache(context)
            val dataSpec = DataSpec.Builder()
                .setUri(Uri.parse(url))
                .setPosition(0L)
                .setLength(C.LENGTH_UNSET.toLong())
                .setKey(effectiveKey)
                .build()
            val dataSource = getCacheDataSourceFactory(context).createDataSource()
            var lastTotalBytes: Long? = null
            var lastBytesCached = 0L

            val writer = CacheWriter(
                dataSource,
                dataSpec,
                ByteArray(DOWNLOAD_BUFFER_SIZE)
            ) { requestLength, bytesCached, _ ->
                if (isCancelled()) return@CacheWriter
                val total = if (requestLength != C.LENGTH_UNSET.toLong() && requestLength > 0L) requestLength else null
                lastTotalBytes = total
                lastBytesCached = bytesCached
                onProgress(bytesCached, total)
            }
            onCancelHandleReady { writer.cancel() }
            writer.cache()

            val knownLength = ContentMetadata.getContentLength(cache.getContentMetadata(effectiveKey))
            val finalLength = when {
                knownLength > 0L -> knownLength
                lastTotalBytes != null && lastTotalBytes!! > 0L -> lastTotalBytes!!
                lastBytesCached > 0L -> lastBytesCached
                else -> cache.getCachedBytes(effectiveKey, 0L, Long.MAX_VALUE)
            }
            if (finalLength > 0L && knownLength <= 0L) {
                val mutations = ContentMetadataMutations()
                ContentMetadataMutations.setContentLength(mutations, finalLength)
                cache.applyContentMetadataMutations(effectiveKey, mutations)
            }
            return finalLength
        }

        override fun copyToFile(
            context: Context,
            url: String,
            effectiveKey: String,
            tempFile: File,
            isCancelled: () -> Boolean,
            onProgress: (Long, Long?) -> Unit
        ): Boolean {
            return try {
                val cache = getSimpleCache(context)
                val totalLength = ContentMetadata.getContentLength(cache.getContentMetadata(effectiveKey))
                if (totalLength <= 0L) return false
                val readOnlyDataSource = CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(null)
                    .setCacheWriteDataSinkFactory(null)
                    .setCacheKeyFactory(buildCacheKeyFactory())
                    .createDataSource()
                val dataSpec = DataSpec.Builder()
                    .setUri(Uri.parse(url))
                    .setPosition(0L)
                    .setLength(totalLength)
                    .setKey(effectiveKey)
                    .build()
                var copied = 0L
                readOnlyDataSource.open(dataSpec)
                try {
                    FileOutputStream(tempFile).use { fos ->
                        val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                        while (!isCancelled()) {
                            val read = readOnlyDataSource.read(buffer, 0, buffer.size)
                            if (read == C.RESULT_END_OF_INPUT) break
                            if (read > 0) {
                                fos.write(buffer, 0, read)
                                copied += read
                                onProgress(copied, totalLength)
                            }
                        }
                    }
                } finally {
                    runCatching { readOnlyDataSource.close() }
                }
                copied == totalLength
            } catch (e: Throwable) {
                Log.w(TAG, "LRU 转存 Pin 失败，回退网络拉取: ${e.message}")
                false
            }
        }

        override fun remove(context: Context, effectiveKey: String) {
            try {
                getSimpleCache(context).removeResource(effectiveKey)
            } catch (e: Exception) {
                Log.e(TAG, "移除指定缓存失败 ($effectiveKey): ${e.message}", e)
            }
        }

        override fun clearAll(context: Context) {
            val appContext = safeAppContext(context)
            synchronized(lock) {
                simpleCache?.release()
                simpleCache = null
                databaseProvider?.close()
                databaseProvider = null

                val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME)
                if (cacheDir.exists()) {
                    cacheDir.deleteRecursively()
                }
            }
        }
    }

    private fun safeAppContext(context: Context): Context = context.applicationContext ?: context
    private fun streamFetcher(): StreamFetcher = streamFetcherOverride ?: media3StreamFetcher
    private fun lruBackend(): LruCacheBackend = lruBackendOverride ?: media3LruBackend

    private class Subscriber<T>(
        val url: String,
        val cacheKey: String,
        val onProgress: ((CacheDownloadProgress) -> Unit)?,
        val onComplete: (Result<T>) -> Unit
    ) {
        val cancelled = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
    }

    private class ActiveTransfer<T>(
        val effectiveKey: String
    ) {
        val subscribers = CopyOnWriteArrayList<Subscriber<T>>()
        val transferCancelled = AtomicBoolean(false)
        @Volatile
        var cancelAction: (() -> Unit)? = null

        fun anyActiveSubscriber(): Boolean = subscribers.any { !it.cancelled.get() }

        fun abortUnderlying() {
            transferCancelled.set(true)
            cancelAction?.invoke()
        }
    }

    private class DownloadTaskHandle<T>(
        override val url: String,
        override val cacheKey: String,
        private val subscriber: Subscriber<T>,
        private val onCancel: () -> Unit
    ) : CacheDownloadTask {
        override val isCancelled: Boolean
            get() = subscriber.cancelled.get()
        override val isCompleted: Boolean
            get() = subscriber.completed.get()

        override fun cancel() {
            if (subscriber.cancelled.compareAndSet(false, true)) {
                onCancel()
                if (subscriber.completed.compareAndSet(false, true)) {
                    dispatchCallback {
                        subscriber.onComplete(
                            Result.failure(
                                VideoCacheException(CacheErrorCode.CANCELLED, "缓存下载已取消: $url")
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * 解析最终生效的缓存 Key：显式 cacheKey > 全局 cacheKeyResolver > 原始 URL
     */
    fun resolveCacheKey(url: String, cacheKey: String? = null): String {
        if (!cacheKey.isNullOrBlank()) return cacheKey.trim()
        val resolved = cacheKeyResolver?.invoke(url)
        if (!resolved.isNullOrBlank()) return resolved.trim()
        return url
    }

    /**
     * 获取全局单例 SimpleCache (线程安全)
     */
    fun getSimpleCache(context: Context): SimpleCache {
        return simpleCache ?: synchronized(lock) {
            simpleCache ?: run {
                val appContext = safeAppContext(context)
                val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME).apply {
                    if (!exists()) mkdirs()
                }
                val db = StandaloneDatabaseProvider(appContext).also { databaseProvider = it }
                val evictor = LeastRecentlyUsedCacheEvictor(MAX_CACHE_SIZE)
                SimpleCache(cacheDir, evictor, db).also { simpleCache = it }
            }
        }
    }

    private fun buildCacheKeyFactory(): CacheKeyFactory {
        return CacheKeyFactory { dataSpec ->
            val explicitKey = dataSpec.key
            if (!explicitKey.isNullOrBlank()) {
                explicitKey
            } else {
                resolveCacheKey(dataSpec.uri.toString(), null)
            }
        }
    }

    private fun getUpstreamHttpFactory(): DataSource.Factory {
        return upstreamHttpFactoryOverride ?: DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
    }

    /**
     * 获取带磁盘读写缓存能力的 CacheDataSource.Factory
     */
    fun getCacheDataSourceFactory(context: Context): CacheDataSource.Factory {
        val appContext = safeAppContext(context)
        val upstreamFactory = DefaultDataSource.Factory(appContext, getUpstreamHttpFactory())
        return CacheDataSource.Factory()
            .setCache(getSimpleCache(appContext))
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory(buildCacheKeyFactory())
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /**
     * 为 ExoPlayer 构建支持全局缓存的默认 MediaSource.Factory
     */
    fun createMediaSourceFactory(context: Context): MediaSource.Factory {
        return DefaultMediaSourceFactory(getCacheDataSourceFactory(context))
    }

    /**
     * 为指定 URI 生成带边播边存能力的 MediaSource。
     * 命中策略优先级：持久 Pin 离线文件 -> 1GB LRU 磁盘缓存 -> 在线流。
     */
    @JvmOverloads
    fun createMediaSource(
        context: Context,
        uri: Uri,
        cacheKey: String? = null
    ): MediaSource {
        val appContext = safeAppContext(context)
        val urlString = uri.toString()
        val pinnedFile = getPinnedFile(appContext, urlString, cacheKey)
        if (pinnedFile != null && pinnedFile.exists() && pinnedFile.length() > 0L) {
            val localItem = MediaItem.fromUri(Uri.fromFile(pinnedFile))
            return ProgressiveMediaSource.Factory(DefaultDataSource.Factory(appContext))
                .createMediaSource(localItem)
        }
        val effectiveKey = resolveCacheKey(urlString, cacheKey)
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .setCustomCacheKey(effectiveKey)
            .build()
        return ProgressiveMediaSource.Factory(getCacheDataSourceFactory(appContext))
            .createMediaSource(mediaItem)
    }

    /**
     * 后台静默预加载指定 URL 的前 N 字节（默认 2MB），支持自定义 cacheKey
     */
    @JvmOverloads
    fun preload(
        context: Context,
        url: String?,
        bytes: Long = DEFAULT_PRELOAD_BYTES,
        cacheKey: String? = null
    ) {
        if (url.isNullOrBlank()) return
        val appContext = safeAppContext(context)
        if (isPinned(appContext, url, cacheKey)) return

        preloadExecutor.execute {
            try {
                val uri = Uri.parse(url)
                val effectiveKey = resolveCacheKey(url, cacheKey)
                val cache = getSimpleCache(appContext)
                if (cache.isCached(effectiveKey, 0L, bytes)) {
                    return@execute
                }
                val dataSpec = DataSpec.Builder()
                    .setUri(uri)
                    .setPosition(0L)
                    .setLength(bytes)
                    .setKey(effectiveKey)
                    .build()

                val dataSource = getCacheDataSourceFactory(appContext).createDataSource()
                val cacheWriter = CacheWriter(dataSource, dataSpec, ByteArray(DOWNLOAD_BUFFER_SIZE), null)
                cacheWriter.cache()
                Log.d(TAG, "⚡ 预加载成功 (${bytes / 1024}KB): key=$effectiveKey url=$url")
            } catch (e: Exception) {
                Log.w(TAG, "预加载跳过 ($url): ${e.message}")
            }
        }
    }

    /**
     * 双向预加载策略：同时预拉取上一个与下一个视频的头部数据
     */
    @JvmOverloads
    fun preloadBidirectional(
        context: Context,
        prevUrl: String?,
        nextUrl: String?,
        bytes: Long = DEFAULT_PRELOAD_BYTES
    ) {
        preload(context, nextUrl, bytes)
        preload(context, prevUrl, bytes)
    }

    /**
     * 全量下载视频到 LRU 磁盘缓存（支持实时进度、取消、并发去重；拒绝 .m3u8 / .mpd）
     */
    @JvmOverloads
    fun download(
        context: Context,
        url: String,
        cacheKey: String? = null,
        onProgress: ((CacheDownloadProgress) -> Unit)? = null,
        onComplete: (Result<String>) -> Unit
    ): CacheDownloadTask {
        val appContext = safeAppContext(context)
        val effectiveKey = resolveCacheKey(url, cacheKey)
        val subscriber = Subscriber(url, effectiveKey, onProgress, onComplete)

        validateDownloadableUrl(url)?.let { err ->
            subscriber.completed.set(true)
            dispatchCallback { onComplete(Result.failure(err)) }
            return DownloadTaskHandle(url, effectiveKey, subscriber) {}
        }

        if (isFullyCached(appContext, url, cacheKey)) {
            val total = getCachedBytes(appContext, url, cacheKey).takeIf { it > 0L }
            subscriber.completed.set(true)
            dispatchCallback {
                onProgress?.invoke(
                    CacheDownloadProgress(
                        url = url,
                        cacheKey = effectiveKey,
                        bytesDownloaded = total ?: 0L,
                        totalBytes = total,
                        fraction = if (total != null) 1.0 else null
                    )
                )
                onComplete(Result.success(effectiveKey))
            }
            return DownloadTaskHandle(url, effectiveKey, subscriber) {}
        }

        var isOwner = false
        val transfer = inFlightDownloads.computeIfAbsent(effectiveKey) {
            isOwner = true
            ActiveTransfer(effectiveKey)
        }
        transfer.subscribers.add(subscriber)

        val handle = DownloadTaskHandle(url, effectiveKey, subscriber) {
            if (!transfer.anyActiveSubscriber()) {
                transfer.abortUnderlying()
            }
        }

        if (isOwner) {
            downloadExecutor.execute {
                executeLruDownload(appContext, url, effectiveKey, transfer)
            }
        }

        return handle
    }

    private fun executeLruDownload(
        appContext: Context,
        url: String,
        effectiveKey: String,
        transfer: ActiveTransfer<String>
    ) {
        try {
            val finalLength = lruBackend().downloadFull(
                context = appContext,
                url = url,
                effectiveKey = effectiveKey,
                isCancelled = { transfer.transferCancelled.get() },
                onCancelHandleReady = { cancelFn -> transfer.cancelAction = cancelFn },
                onProgress = { bytesCached, total ->
                    val fraction = total?.takeIf { it > 0L }?.let {
                        (bytesCached.toDouble() / it.toDouble()).coerceIn(0.0, 1.0)
                    }
                    notifyProgress(transfer, url, effectiveKey, bytesCached, total, fraction)
                }
            )

            if (transfer.transferCancelled.get()) {
                notifyFailure(
                    transfer,
                    VideoCacheException(CacheErrorCode.CANCELLED, "缓存下载已取消: $url")
                )
                return
            }

            notifyProgress(transfer, url, effectiveKey, finalLength, finalLength.takeIf { it > 0L }, 1.0)
            notifySuccess(transfer, effectiveKey)
        } catch (e: Throwable) {
            val code = if (transfer.transferCancelled.get() || e is InterruptedException) {
                CacheErrorCode.CANCELLED
            } else {
                CacheErrorCode.NETWORK_ERROR
            }
            notifyFailure(
                transfer,
                VideoCacheException(code, e.message ?: "全量下载失败", e)
            )
        } finally {
            inFlightDownloads.remove(effectiveKey, transfer)
        }
    }

    /**
     * 将视频持久 Pin 到独立离线目录（filesDir/videokit_pinned_cache），不受 LRU 与 clearCache(false) 清理影响。
     * 若 LRU 已完整缓存，优先零流量拷贝提升为 Pin，否则直接下载落盘。
     */
    @JvmOverloads
    fun pin(
        context: Context,
        url: String,
        cacheKey: String? = null,
        onProgress: ((CacheDownloadProgress) -> Unit)? = null,
        onComplete: (Result<File>) -> Unit
    ): CacheDownloadTask {
        val appContext = safeAppContext(context)
        val effectiveKey = resolveCacheKey(url, cacheKey)
        val subscriber = Subscriber(url, effectiveKey, onProgress, onComplete)

        validateDownloadableUrl(url)?.let { err ->
            subscriber.completed.set(true)
            dispatchCallback { onComplete(Result.failure(err)) }
            return DownloadTaskHandle(url, effectiveKey, subscriber) {}
        }

        val existingPin = getPinnedFile(appContext, url, cacheKey)
        if (existingPin != null && existingPin.exists() && existingPin.length() > 0L) {
            val size = existingPin.length()
            subscriber.completed.set(true)
            dispatchCallback {
                onProgress?.invoke(CacheDownloadProgress(url, effectiveKey, size, size, 1.0))
                onComplete(Result.success(existingPin))
            }
            return DownloadTaskHandle(url, effectiveKey, subscriber) {}
        }

        var isOwner = false
        val transfer = inFlightPins.computeIfAbsent(effectiveKey) {
            isOwner = true
            ActiveTransfer(effectiveKey)
        }
        transfer.subscribers.add(subscriber)

        val handle = DownloadTaskHandle(url, effectiveKey, subscriber) {
            if (!transfer.anyActiveSubscriber()) {
                transfer.abortUnderlying()
            }
        }

        if (isOwner) {
            downloadExecutor.execute {
                executePinTransfer(appContext, url, effectiveKey, transfer)
            }
        }

        return handle
    }

    private fun executePinTransfer(
        appContext: Context,
        url: String,
        effectiveKey: String,
        transfer: ActiveTransfer<File>
    ) {
        val pinDir = getPinnedDirectory(appContext)
        val targetFile = pinnedFileForKey(pinDir, effectiveKey)
        val tempFile = File(pinDir, "${targetFile.name}.tmp")
        try {
            val backend = lruBackend()
            if (backend.isFullyCached(appContext, effectiveKey)) {
                val promoted = backend.copyToFile(
                    context = appContext,
                    url = url,
                    effectiveKey = effectiveKey,
                    tempFile = tempFile,
                    isCancelled = { transfer.transferCancelled.get() },
                    onProgress = { copied, total ->
                        val fraction = total?.takeIf { it > 0L }?.let {
                            (copied.toDouble() / it.toDouble()).coerceIn(0.0, 1.0)
                        }
                        notifyProgress(transfer, url, effectiveKey, copied, total, fraction)
                    }
                )
                if (transfer.transferCancelled.get()) {
                    tempFile.delete()
                    notifyFailure(transfer, VideoCacheException(CacheErrorCode.CANCELLED, "Pin 已取消: $url"))
                    return
                }
                if (promoted && finalizePinnedFile(tempFile, targetFile)) {
                    val size = targetFile.length()
                    notifyProgress(transfer, url, effectiveKey, size, size, 1.0)
                    notifySuccess(transfer, targetFile)
                    return
                }
                tempFile.delete()
            }

            // 直接从上游网络流下载到持久 Pin 临时文件并原子重命名
            var downloaded = 0L
            streamFetcher().open(url).use { stream ->
                val totalBytes = stream.contentLength
                FileOutputStream(tempFile).use { fos ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                    while (!transfer.transferCancelled.get()) {
                        val read = stream.read(buffer, 0, buffer.size)
                        if (read < 0) break
                        if (read > 0) {
                            fos.write(buffer, 0, read)
                            downloaded += read
                            val fraction = totalBytes?.let { (downloaded.toDouble() / it.toDouble()).coerceIn(0.0, 1.0) }
                            notifyProgress(transfer, url, effectiveKey, downloaded, totalBytes, fraction)
                        }
                    }
                    fos.fd.sync()
                }
            }

            if (transfer.transferCancelled.get()) {
                tempFile.delete()
                notifyFailure(transfer, VideoCacheException(CacheErrorCode.CANCELLED, "Pin 已取消: $url"))
                return
            }

            if (!finalizePinnedFile(tempFile, targetFile)) {
                tempFile.delete()
                notifyFailure(transfer, VideoCacheException(CacheErrorCode.IO_ERROR, "写入持久 Pin 文件失败: ${targetFile.absolutePath}"))
                return
            }

            val finalSize = targetFile.length()
            notifyProgress(transfer, url, effectiveKey, finalSize, finalSize.takeIf { it > 0L }, 1.0)
            notifySuccess(transfer, targetFile)
        } catch (e: Throwable) {
            tempFile.delete()
            val code = if (transfer.transferCancelled.get()) CacheErrorCode.CANCELLED else CacheErrorCode.NETWORK_ERROR
            notifyFailure(transfer, VideoCacheException(code, e.message ?: "Pin 失败", e))
        } finally {
            inFlightPins.remove(effectiveKey, transfer)
        }
    }

    private fun finalizePinnedFile(tempFile: File, targetFile: File): Boolean {
        if (!tempFile.exists() || tempFile.length() <= 0L) return false
        if (targetFile.exists()) targetFile.delete()
        if (tempFile.renameTo(targetFile)) return true
        return try {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
            targetFile.exists() && targetFile.length() > 0L
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 取消 Pin 并删除持久离线文件
     */
    @JvmOverloads
    fun unpin(context: Context, url: String, cacheKey: String? = null): Boolean {
        val appContext = safeAppContext(context)
        val effectiveKey = resolveCacheKey(url, cacheKey)
        inFlightPins[effectiveKey]?.let { transfer ->
            transfer.abortUnderlying()
            transfer.subscribers.forEach { it.cancelled.set(true) }
        }
        val pinDir = getPinnedDirectory(appContext)
        val targetFile = pinnedFileForKey(pinDir, effectiveKey)
        val tempFile = File(pinDir, "${targetFile.name}.tmp")
        tempFile.delete()
        return if (targetFile.exists()) targetFile.delete() else false
    }

    /**
     * 判断指定视频是否已被持久 Pin
     */
    @JvmOverloads
    fun isPinned(context: Context, url: String, cacheKey: String? = null): Boolean {
        val file = getPinnedFile(context, url, cacheKey)
        return file != null && file.exists() && file.length() > 0L
    }

    /**
     * 获取已 Pin 的本地持久文件，不存在则返回 null
     */
    @JvmOverloads
    fun getPinnedFile(context: Context, url: String, cacheKey: String? = null): File? {
        if (url.isBlank()) return null
        val appContext = safeAppContext(context)
        val effectiveKey = resolveCacheKey(url, cacheKey)
        val target = pinnedFileForKey(getPinnedDirectory(appContext), effectiveKey)
        return if (target.exists() && target.length() > 0L) target else null
    }

    /**
     * 查询某条视频当前已缓存的字节大小 (单位 Byte)
     */
    @JvmOverloads
    fun getCachedBytes(context: Context, url: String, cacheKey: String? = null): Long {
        if (url.isBlank()) return 0L
        val appContext = safeAppContext(context)
        getPinnedFile(appContext, url, cacheKey)?.let { return it.length() }
        val effectiveKey = resolveCacheKey(url, cacheKey)
        return lruBackend().getCachedBytes(appContext, effectiveKey)
    }

    /**
     * 判断指定视频是否至少有头部数据被缓存 (默认检查前 512KB 或 Pin 文件)
     */
    @JvmOverloads
    fun isCached(context: Context, url: String, cacheKey: String? = null): Boolean {
        if (url.isBlank()) return false
        val appContext = safeAppContext(context)
        if (isPinned(appContext, url, cacheKey)) return true
        val effectiveKey = resolveCacheKey(url, cacheKey)
        return lruBackend().isPartiallyCached(appContext, effectiveKey, 512L * 1024L)
    }

    /**
     * 双端对齐：仅当视频完整可用（持久 Pin 或 LRU 完整分片覆盖全部 ContentLength）时返回 true；
     * 仅存在 2MB 局部预加载分片时返回 false。
     */
    @JvmOverloads
    fun isFullyCached(context: Context, url: String, cacheKey: String? = null): Boolean {
        if (url.isBlank()) return false
        val appContext = safeAppContext(context)
        if (isPinned(appContext, url, cacheKey)) return true
        val effectiveKey = resolveCacheKey(url, cacheKey)
        return lruBackend().isFullyCached(appContext, effectiveKey)
    }

    /**
     * 移除指定视频的普通 LRU 缓存；不删除持久 Pin 文件（如需移除 Pin 请调用 [unpin]）。
     */
    @JvmOverloads
    fun removeCache(context: Context, url: String, cacheKey: String? = null) {
        if (url.isBlank()) return
        val appContext = safeAppContext(context)
        val effectiveKey = resolveCacheKey(url, cacheKey)
        inFlightDownloads[effectiveKey]?.abortUnderlying()
        lruBackend().remove(appContext, effectiveKey)
    }

    /**
     * 清空磁盘缓存。默认保留持久 Pin 文件 (`includePinned = false`)；
     * 仅当 `includePinned = true` 时同时清除 Pin 离线目录。
     */
    @JvmOverloads
    fun clearCache(context: Context, includePinned: Boolean = false) {
        val appContext = safeAppContext(context)
        try {
            inFlightDownloads.values.forEach { it.abortUnderlying() }
            inFlightDownloads.clear()

            lruBackend().clearAll(appContext)

            if (includePinned) {
                inFlightPins.values.forEach { it.abortUnderlying() }
                inFlightPins.clear()
                val pinDir = getPinnedDirectory(appContext)
                if (pinDir.exists()) {
                    pinDir.deleteRecursively()
                }
            }
            Log.d(TAG, "✅ 磁盘缓存已彻底清空 (includePinned=$includePinned)")
        } catch (e: Exception) {
            Log.e(TAG, "清空缓存失败: ${e.message}", e)
        }
    }

    internal fun getPinnedDirectory(context: Context): File {
        return File(safeAppContext(context).filesDir, PIN_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
    }

    internal fun pinnedFileForKey(pinDir: File, effectiveKey: String): File {
        return File(pinDir, "${sha256Hex(effectiveKey)}.mp4")
    }

    internal fun validateDownloadableUrl(url: String): VideoCacheException? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            return VideoCacheException(CacheErrorCode.INVALID_URL, "URL 不能为空")
        }
        val lower = trimmed.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return VideoCacheException(CacheErrorCode.INVALID_URL, "仅支持 http/https 在线视频全量下载: $url")
        }
        val cleanPath = lower.substringBefore('#').substringBefore('?')
        if (cleanPath.endsWith(".m3u8") || cleanPath.endsWith(".mpd")) {
            return VideoCacheException(
                CacheErrorCode.UNSUPPORTED_FORMAT,
                "暂不支持流媒体清单格式 (.m3u8/.mpd) 的全量下载与 Pin: $url"
            )
        }
        return null
    }

    internal fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun <T> notifyProgress(
        transfer: ActiveTransfer<T>,
        url: String,
        effectiveKey: String,
        bytesDownloaded: Long,
        totalBytes: Long?,
        fraction: Double?
    ) {
        val snapshot = CacheDownloadProgress(
            url = url,
            cacheKey = effectiveKey,
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            fraction = fraction
        )
        transfer.subscribers.forEach { sub ->
            if (!sub.cancelled.get() && !sub.completed.get()) {
                sub.onProgress?.let { cb -> dispatchCallback { cb(snapshot) } }
            }
        }
    }

    private fun <T> notifySuccess(transfer: ActiveTransfer<T>, value: T) {
        transfer.subscribers.forEach { sub ->
            if (!sub.cancelled.get() && sub.completed.compareAndSet(false, true)) {
                dispatchCallback { sub.onComplete(Result.success(value)) }
            }
        }
    }

    private fun <T> notifyFailure(transfer: ActiveTransfer<T>, error: VideoCacheException) {
        transfer.subscribers.forEach { sub ->
            if (sub.completed.compareAndSet(false, true)) {
                val finalErr = if (sub.cancelled.get()) {
                    VideoCacheException(CacheErrorCode.CANCELLED, "缓存任务已取消: ${sub.url}")
                } else {
                    error
                }
                dispatchCallback { sub.onComplete(Result.failure(finalErr)) }
            }
        }
    }

    private fun dispatchCallback(block: () -> Unit) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post(block)
        } else {
            block()
        }
    }
}
