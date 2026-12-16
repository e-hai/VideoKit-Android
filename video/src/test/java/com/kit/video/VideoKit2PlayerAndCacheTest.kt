package com.kit.video

import android.content.Context
import android.content.ContextWrapper
import com.kit.video.cache.CacheErrorCode
import com.kit.video.cache.LruCacheBackend
import com.kit.video.cache.OpenedStream
import com.kit.video.cache.StreamFetcher
import com.kit.video.cache.VideoCacheException
import com.kit.video.cache.VideoCacheManager
import com.kit.video.feed.FeedPlayerManager
import com.kit.video.vod.VodPlayer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VideoKit2PlayerAndCacheTest {

    private lateinit var tempRoot: File
    private lateinit var testContext: Context

    private class TestAppContext(private val root: File) : ContextWrapper(null) {
        private val cacheRoot = File(root, "cache").apply { mkdirs() }
        private val filesRoot = File(root, "files").apply { mkdirs() }

        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = cacheRoot
        override fun getFilesDir(): File = filesRoot
        override fun getPackageName(): String = "com.kit.video.test"
        override fun getSystemService(name: String): Any? = null
    }

    private class InMemoryStreamFetcher(
        private val payload: ByteArray,
        private val delayPerReadMs: Long = 0L
    ) : StreamFetcher {
        val openCount = AtomicInteger(0)

        override fun open(url: String): OpenedStream {
            openCount.incrementAndGet()
            var readPos = 0
            return object : OpenedStream {
                override val contentLength: Long = payload.size.toLong()
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (readPos >= payload.size) return -1
                    if (delayPerReadMs > 0) Thread.sleep(delayPerReadMs)
                    val toCopy = minOf(length, payload.size - readPos)
                    System.arraycopy(payload, readPos, buffer, offset, toCopy)
                    readPos += toCopy
                    return toCopy
                }
                override fun close() {}
            }
        }
    }

    private class InMemoryLruCacheBackend(
        private val payloadByUrl: (String) -> ByteArray
    ) : LruCacheBackend {
        private val fullEntries = ConcurrentHashMap<String, ByteArray>()

        override fun isFullyCached(context: Context, effectiveKey: String): Boolean {
            return fullEntries.containsKey(effectiveKey)
        }

        override fun getCachedBytes(context: Context, effectiveKey: String): Long {
            return fullEntries[effectiveKey]?.size?.toLong() ?: 0L
        }

        override fun isPartiallyCached(context: Context, effectiveKey: String, minBytes: Long): Boolean {
            return fullEntries.containsKey(effectiveKey)
        }

        override fun downloadFull(
            context: Context,
            url: String,
            effectiveKey: String,
            isCancelled: () -> Boolean,
            onCancelHandleReady: (() -> Unit) -> Unit,
            onProgress: (Long, Long?) -> Unit
        ): Long {
            onCancelHandleReady {}
            val data = payloadByUrl(url)
            val total = data.size.toLong()
            val half = (data.size / 2).toLong()
            if (isCancelled()) return 0L
            onProgress(half, total)
            if (isCancelled()) return half
            fullEntries[effectiveKey] = data
            onProgress(total, total)
            return total
        }

        override fun copyToFile(
            context: Context,
            url: String,
            effectiveKey: String,
            tempFile: File,
            isCancelled: () -> Boolean,
            onProgress: (Long, Long?) -> Unit
        ): Boolean {
            val data = fullEntries[effectiveKey] ?: return false
            if (isCancelled()) return false
            FileOutputStream(tempFile).use { it.write(data) }
            onProgress(data.size.toLong(), data.size.toLong())
            return true
        }

        override fun remove(context: Context, effectiveKey: String) {
            fullEntries.remove(effectiveKey)
        }

        override fun clearAll(context: Context) {
            fullEntries.clear()
        }
    }

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("videokit_test_").toFile()
        testContext = TestAppContext(tempRoot)
        VideoCacheManager.cacheKeyResolver = null
        VideoCacheManager.streamFetcherOverride = null
        VideoCacheManager.lruBackendOverride = null
    }

    @After
    fun tearDown() {
        VideoCacheManager.clearCache(testContext, includePinned = true)
        VideoCacheManager.cacheKeyResolver = null
        VideoCacheManager.streamFetcherOverride = null
        VideoCacheManager.lruBackendOverride = null
        tempRoot.deleteRecursively()
    }

    @Test
    fun `resolveCacheKey respects explicit key then resolver then raw url`() {
        val rawUrl = "https://cdn.example.com/a.mp4?token=123"
        assertEquals(rawUrl, VideoCacheManager.resolveCacheKey(rawUrl))

        VideoCacheManager.cacheKeyResolver = { url -> url.substringBefore('?') }
        assertEquals("https://cdn.example.com/a.mp4", VideoCacheManager.resolveCacheKey(rawUrl))
        assertEquals("explicit-key", VideoCacheManager.resolveCacheKey(rawUrl, "explicit-key"))
    }

    @Test
    fun `validateDownloadableUrl rejects invalid scheme and manifest streams`() {
        val blankErr = VideoCacheManager.validateDownloadableUrl("   ")
        assertNotNull(blankErr)
        assertEquals(CacheErrorCode.INVALID_URL, blankErr?.code)

        val hlsErr = VideoCacheManager.validateDownloadableUrl("https://example.com/live/stream.m3u8?auth=1")
        assertNotNull(hlsErr)
        assertEquals(CacheErrorCode.UNSUPPORTED_FORMAT, hlsErr?.code)

        val dashErr = VideoCacheManager.validateDownloadableUrl("https://example.com/vod/manifest.MPD")
        assertNotNull(dashErr)
        assertEquals(CacheErrorCode.UNSUPPORTED_FORMAT, dashErr?.code)

        assertNull(VideoCacheManager.validateDownloadableUrl("https://example.com/clip.mp4?token=abc"))
    }

    @Test
    fun `pin creates isolated offline file unaffected by clearCache false and removed on unpin or includePinned true`() {
        val payload = ByteArray(16 * 1024) { (it % 127).toByte() }
        VideoCacheManager.lruBackendOverride = InMemoryLruCacheBackend { payload }
        VideoCacheManager.streamFetcherOverride = InMemoryStreamFetcher(payload)

        val url = "https://cdn.example.com/offline.mp4?sig=xyz"
        val key = "lesson-offline-1"
        val latch = CountDownLatch(1)
        var result: Result<File>? = null
        var lastFraction = 0.0

        VideoCacheManager.pin(
            context = testContext,
            url = url,
            cacheKey = key,
            onProgress = { progress -> lastFraction = progress.fraction ?: lastFraction },
            onComplete = {
                result = it
                latch.countDown()
            }
        )

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        val pinResult = result!!
        assertTrue(pinResult.isSuccess)
        assertEquals(1.0, lastFraction, 0.001)
        assertTrue(VideoCacheManager.isPinned(testContext, url, key))
        assertTrue(VideoCacheManager.isFullyCached(testContext, url, key))

        // clearCache(includePinned = false) 不应删除持久 Pin 文件
        VideoCacheManager.clearCache(testContext, includePinned = false)
        assertTrue(VideoCacheManager.isPinned(testContext, url, key))

        // unpin 删除持久 Pin 文件
        assertTrue(VideoCacheManager.unpin(testContext, url, key))
        assertFalse(VideoCacheManager.isPinned(testContext, url, key))

        // 再次 Pin 并验证 clearCache(includePinned = true) 彻底清理
        val latch2 = CountDownLatch(1)
        VideoCacheManager.pin(testContext, url, key) { latch2.countDown() }
        assertTrue(latch2.await(5, TimeUnit.SECONDS))
        assertTrue(VideoCacheManager.isPinned(testContext, url, key))

        VideoCacheManager.clearCache(testContext, includePinned = true)
        assertFalse(VideoCacheManager.isPinned(testContext, url, key))
    }

    @Test
    fun `pin supports cancel and concurrent deduplication`() {
        val payload = ByteArray(128 * 1024) { 1 }
        val fetcher = InMemoryStreamFetcher(payload, delayPerReadMs = 30L)
        VideoCacheManager.lruBackendOverride = InMemoryLruCacheBackend { payload }
        VideoCacheManager.streamFetcherOverride = fetcher

        val url = "https://cdn.example.com/big.mp4"
        val latch1 = CountDownLatch(1)
        val latch2 = CountDownLatch(1)
        var r1: Result<File>? = null
        var r2: Result<File>? = null

        val task1 = VideoCacheManager.pin(testContext, url, "dedup-key") {
            r1 = it
            latch1.countDown()
        }
        val task2 = VideoCacheManager.pin(testContext, url, "dedup-key") {
            r2 = it
            latch2.countDown()
        }

        // 只取消 task1，task2 仍应继续完成且只触发一次上游 open
        task1.cancel()
        assertTrue(latch1.await(5, TimeUnit.SECONDS))
        assertTrue(task1.isCancelled)
        val firstResult = r1!!
        assertTrue(firstResult.isFailure)
        assertEquals(CacheErrorCode.CANCELLED, (firstResult.exceptionOrNull() as VideoCacheException).code)

        assertTrue(latch2.await(5, TimeUnit.SECONDS))
        assertFalse(task2.isCancelled)
        assertTrue(r2!!.isSuccess)
        assertEquals(1, fetcher.openCount.get())
    }

    @Test
    fun `download full cache, LRU-to-Pin zero-network promotion, and removeCache work cleanly`() {
        val payload = ByteArray(8192) { 42 }
        val fetcher = InMemoryStreamFetcher(payload)
        VideoCacheManager.lruBackendOverride = InMemoryLruCacheBackend { payload }
        VideoCacheManager.streamFetcherOverride = fetcher

        val url = "https://cdn.example.com/lru_full.mp4?token=1"
        VideoCacheManager.cacheKeyResolver = { it.substringBefore('?') }

        val latch = CountDownLatch(1)
        var result: Result<String>? = null
        VideoCacheManager.download(testContext, url) {
            result = it
            latch.countDown()
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertTrue(result!!.isSuccess)
        assertTrue(VideoCacheManager.isFullyCached(testContext, url))
        assertTrue(VideoCacheManager.isFullyCached(testContext, "https://cdn.example.com/lru_full.mp4?token=2"))

        // 零流量从 LRU 转存为 Pin：不应触发 streamFetcher.open
        val pinLatch = CountDownLatch(1)
        var pinResult: Result<File>? = null
        VideoCacheManager.pin(testContext, url) {
            pinResult = it
            pinLatch.countDown()
        }
        assertTrue(pinLatch.await(5, TimeUnit.SECONDS))
        assertTrue(pinResult!!.isSuccess)
        assertEquals(0, fetcher.openCount.get())
        assertTrue(VideoCacheManager.isPinned(testContext, url))

        // removeCache 仅删除普通 LRU，不影响持久 Pin 文件
        VideoCacheManager.removeCache(testContext, url)
        assertTrue(VideoCacheManager.isPinned(testContext, url))
        assertTrue(VideoCacheManager.isFullyCached(testContext, url))

        // unpin 后才彻底不可用
        assertTrue(VideoCacheManager.unpin(testContext, url))
        assertFalse(VideoCacheManager.isFullyCached(testContext, url))
    }

    @Test
    fun `FeedPlayerManager optional lifecycleOwner defaults to AMBIENT_MIX and idempotent release`() {
        val manager = FeedPlayerManager(context = testContext)
        assertEquals(AudioPolicy.AMBIENT_MIX, manager.audioPolicy)
        assertEquals(VideoScaleMode.FILL, manager.scaleMode)
        assertEquals(VideoPlaybackState.IDLE, manager.playbackState)
        assertFalse(manager.isMuted)
        assertTrue(manager.isLooping)

        manager.isMuted = true
        manager.scaleMode = VideoScaleMode.STRETCH
        assertTrue(manager.isMuted)
        assertEquals(VideoScaleMode.STRETCH, manager.scaleMode)

        manager.release()
        manager.release()
    }

    @Test
    fun `VodPlayer controller defaults to EXCLUSIVE audio policy and releases idempotently`() {
        val vod = VodPlayer()
        assertEquals(AudioPolicy.EXCLUSIVE, vod.audioPolicy)
        assertEquals(VideoScaleMode.FIT, vod.scaleMode)
        assertFalse(vod.isMuted)
        assertFalse(vod.isLooping)
        assertEquals(VideoPlaybackState.IDLE, vod.playbackState)

        vod.isMuted = true
        vod.isLooping = true
        assertTrue(vod.isMuted)
        assertTrue(vod.isLooping)

        vod.release()
        vod.release()
    }
}
