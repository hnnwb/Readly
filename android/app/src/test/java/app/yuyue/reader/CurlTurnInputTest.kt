package app.yuyue.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CurlTurnInputTest {
    @Test
    fun queuedTurnsWaitForTheCurrentTurnAndRunInOrder() {
        val queue = CurlTurnQueue()
        val inputs = listOf(CurlInput.Turn(true), CurlInput.Turn(true), CurlInput.Turn(false))
        inputs.forEach { queue.enqueue(it) }
        val started = mutableListOf<CurlInput>()

        assertFalse(queue.startNext(busy = true, started::add))
        assertEquals(3, queue.size)
        repeat(3) { assertTrue(queue.startNext(busy = false, started::add)) }
        assertEquals(inputs, started)
        assertFalse(queue.startNext(busy = false, started::add))
    }

    @Test
    fun aReleasedSwipeKeepsItsPlaceAndVelocityWhileItsSectionLoads() {
        val queue = CurlTurnQueue()
        val swipe = CurlInput.Turn(false, ReleasedCurlSwipe(PageCurlCorner.TOP_RIGHT, 1.8f))
        val key = CurlInput.Turn(true)
        queue.enqueue(swipe)
        queue.enqueue(key)

        assertFalse(queue.startNext(busy = false) { input ->
            assertEquals(swipe, input)
            false
        })
        assertEquals(2, queue.size)
        assertTrue(queue.startNext(busy = false) { input -> input == swipe })
        assertTrue(queue.startNext(busy = false) { input -> input == key })
        assertEquals(0, queue.size)
    }

    @Test
    fun aReplayedTapResolvesOnTheLandedPageBeforeLaterInputs() {
        val queue = CurlTurnQueue()
        val touch = CurlInput.Tap(42f, 160f)
        val nextKey = CurlInput.Turn(true)
        val turnFromTap = CurlInput.Turn(false)
        queue.enqueue(touch)
        queue.enqueue(nextKey)
        val started = mutableListOf<CurlInput>()

        assertFalse(queue.startNext(busy = true, started::add))
        assertTrue(queue.startNext(busy = false, started::add))
        assertFalse(queue.startNext(busy = true, started::add))
        queue.enqueue(turnFromTap, resolvedTap = true)
        repeat(2) { assertTrue(queue.startNext(busy = false, started::add)) }
        assertEquals(listOf(touch, turnFromTap, nextKey), started)
    }

    @Test
    fun aReverseDragAtTheCurlTailWaitsBehindEarlierQueuedTaps() {
        val queue = CurlTurnQueue()
        val firstTap = CurlInput.Turn(true)
        val secondTap = CurlInput.Turn(true)
        val reverseDrag = CurlInput.Turn(false, ReleasedCurlSwipe(PageCurlCorner.BOTTOM_RIGHT, -1.4f))
        queue.enqueue(firstTap)
        queue.enqueue(secondTap)

        assertFalse(queue.canResumeWaitingDrag())
        queue.enqueue(reverseDrag)
        assertFalse(queue.canResumeWaitingDrag())

        val started = mutableListOf<CurlInput>()
        repeat(3) { assertTrue(queue.startNext(busy = false, started::add)) }
        assertEquals(listOf(firstTap, secondTap, reverseDrag), started)
        assertTrue(queue.canResumeWaitingDrag())
    }

    @Test
    fun aReverseDragWaitsBehindATapRetainedForAColdChapter() {
        val queue = CurlTurnQueue()
        val coldChapterTap = CurlInput.Turn(true)
        val reverseDrag = CurlInput.Turn(false, ReleasedCurlSwipe(PageCurlCorner.TOP_RIGHT, 1.6f))
        queue.enqueue(coldChapterTap)

        assertFalse(queue.startNext(busy = false) { input ->
            assertEquals(coldChapterTap, input)
            false
        })
        assertFalse(queue.canResumeWaitingDrag())
        queue.enqueue(reverseDrag)
        assertFalse(queue.canResumeWaitingDrag())

        val started = mutableListOf<CurlInput>()
        assertTrue(queue.startNext(busy = false, started::add))
        assertEquals(listOf(coldChapterTap), started)
        assertTrue(queue.startNext(busy = false, started::add))
        assertEquals(listOf(coldChapterTap, reverseDrag), started)
        assertTrue(queue.canResumeWaitingDrag())
    }

    @Test
    fun shortenedSettleStartsOnTheLastDrawnPoseAndKeepsItsInitialSpeed() {
        val drawnFraction = 0.62f
        val originalDuration = 800L
        val tail = checkNotNull(CurlSettleTail.shorten(drawnFraction, originalDuration, limitMs = 120))
        assertEquals(120L, tail.durationMs)
        assertEquals(drawnFraction, tail.fractionAt(0f), 0f)
        assertEquals(1f, tail.fractionAt(1f), 0f)

        val firstMs = 0.1f
        val initialSpeed = (tail.fractionAt(firstMs / tail.durationMs) - drawnFraction) / firstMs
        assertEquals(1f / originalDuration, initialSpeed, 0.00001f)
        var previous = drawnFraction
        for (frame in 1..12) {
            val fraction = tail.fractionAt(frame / 12f)
            assertTrue(fraction > previous && fraction <= 1f)
            previous = fraction
        }
    }

    @Test
    fun anAlreadyShortSettleFinishesOnItsOriginalSchedule() {
        assertNull(CurlSettleTail.shorten(0.9f, originalDurationMs = 800, limitMs = 120))
        assertNull(CurlSettleTail.shorten(1f, originalDurationMs = 800, limitMs = 120))
    }
}
