package app.yuyue.reader

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CurlLandingTest {
    @Test
    fun committedTurnsHoldTheDestinationPageInBothDirections() {
        val origin = Any()
        val destination = Any()
        assertSame(destination, curlLandingPage(origin, destination, forward = true, commit = true))
        assertSame(destination, curlLandingPage(destination, origin, forward = false, commit = true))
    }

    @Test
    fun cancelledDragsHoldTheOriginalPageInBothDirections() {
        val origin = Any()
        val destination = Any()
        assertSame(origin, curlLandingPage(origin, destination, forward = true, commit = false))
        assertSame(origin, curlLandingPage(destination, origin, forward = false, commit = false))
    }

    @Test
    fun crossSectionLandingWaitsForAPaintAtTheNewLayoutRevision() = runBlocking {
        data class Viewport(val section: Int, val layout: Int)
        val initial = Viewport(section = 8, layout = 1)
        val reflowed = Viewport(section = 8, layout = 2)
        var viewport = initial
        val drawn = mutableListOf<Viewport>()

        val ready = awaitStableCurlLandingFrame(5_000, { viewport }) {
            drawn.add(it)
            viewport = reflowed
            true
        }

        assertTrue(ready)
        assertEquals(listOf(initial, reflowed), drawn)
    }

    @Test
    fun detachedTargetCannotReleaseTheHoldAsAReadyFrame() = runBlocking {
        var viewport: Int? = 8
        val ready = awaitStableCurlLandingFrame(5_000, { viewport }) {
            viewport = null
            true
        }
        assertFalse(ready)
    }

    @Test
    fun missingFrameTimesOutAndCancelsTheWait() = runBlocking {
        var cancelled = false
        val ready = awaitStableCurlLandingFrame(150, { 8 }) {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        assertFalse(ready)
        assertTrue(cancelled)
    }
}
