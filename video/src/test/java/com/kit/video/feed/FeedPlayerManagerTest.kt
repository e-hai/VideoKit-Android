package com.kit.video.feed

import android.content.ContextWrapper
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class FeedPlayerManagerTest {

    private class TestLifecycleOwner : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun destroy_removesLifecycleObserver_andIsIdempotent() {
        val owner = TestLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED
        val baselineObservers = owner.registry.observerCount

        val manager = FeedPlayerManager(owner, ContextWrapper(null))
        assertEquals(baselineObservers + 1, owner.registry.observerCount)

        manager.destroy()
        assertEquals(baselineObservers, owner.registry.observerCount)
        assertNull(manager.exoPlayer)

        // Calling destroy() a second time must be a safe no-op.
        manager.destroy()
        assertEquals(baselineObservers, owner.registry.observerCount)
        assertNull(manager.exoPlayer)
    }

    @Test
    fun onDestroyLifecycleEvent_removesObserverAndReleasesResources() {
        val owner = TestLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED

        val manager = FeedPlayerManager(owner, ContextWrapper(null))
        assertEquals(1, owner.registry.observerCount)

        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        assertEquals(0, owner.registry.observerCount)
        assertNull(manager.exoPlayer)

        // Subsequent destroy() call stays idempotent without throwing.
        manager.destroy()
        assertEquals(0, owner.registry.observerCount)
    }

    @Test
    fun loadControlAllocator_doesNotPreallocateAndUsesSafeSegmentSize() {
        val owner = TestLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED
        val manager = FeedPlayerManager(owner, ContextWrapper(null))

        manager.loadControl.onPrepared(PlayerId.UNSET)
        val allocator = manager.loadControl.getAllocator(PlayerId.UNSET)
        assertTrue(
            "Expected segment size >= 64KB, got ${allocator.individualAllocationLength}",
            allocator.individualAllocationLength >= C.DEFAULT_BUFFER_SEGMENT_SIZE
        )
        assertEquals(0, allocator.totalBytesAllocated)

        manager.loadControl.onReleased(PlayerId.UNSET)
        manager.destroy()
    }

    @Test
    fun defaultSpeed_isOne() {
        val owner = TestLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED
        val manager = FeedPlayerManager(owner, ContextWrapper(null))

        assertEquals(1.0f, manager.currentSpeed, 0f)
        assertNull(manager.exoPlayer)

        manager.destroy()
    }

    @Test
    fun setSpeed_updatesCurrentSpeedWithoutCreatingPlayer() {
        val owner = TestLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED
        val manager = FeedPlayerManager(owner, ContextWrapper(null))

        manager.setSpeed(2f)
        assertEquals(2.0f, manager.currentSpeed, 0f)
        assertNull(manager.exoPlayer)

        manager.destroy()
    }

    @Test
    fun setSpeed_clampsOutOfRangeValues() {
        val owner = TestLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED
        val manager = FeedPlayerManager(owner, ContextWrapper(null))

        manager.setSpeed(0.1f)
        assertEquals(0.5f, manager.currentSpeed, 0f)

        manager.setSpeed(4f)
        assertEquals(3.0f, manager.currentSpeed, 0f)

        manager.destroy()
    }

    @Test
    fun setSpeed_ignoresNonFiniteAndNonPositiveValues() {
        val owner = TestLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED
        val manager = FeedPlayerManager(owner, ContextWrapper(null))

        manager.setSpeed(1.5f)
        manager.setSpeed(Float.NaN)
        assertEquals(1.5f, manager.currentSpeed, 0f)

        manager.setSpeed(Float.POSITIVE_INFINITY)
        assertEquals(1.5f, manager.currentSpeed, 0f)

        manager.setSpeed(Float.NEGATIVE_INFINITY)
        assertEquals(1.5f, manager.currentSpeed, 0f)

        manager.setSpeed(0f)
        assertEquals(1.5f, manager.currentSpeed, 0f)

        manager.setSpeed(-1f)
        assertEquals(1.5f, manager.currentSpeed, 0f)

        manager.destroy()
    }

    @Test
    fun setSpeed_afterDestroy_doesNotThrowAndDoesNotMutate() {
        val owner = TestLifecycleOwner()
        owner.registry.currentState = Lifecycle.State.CREATED
        val manager = FeedPlayerManager(owner, ContextWrapper(null))

        manager.setSpeed(1.5f)
        manager.destroy()

        manager.setSpeed(2.5f)
        assertEquals(1.5f, manager.currentSpeed, 0f)
    }
}
