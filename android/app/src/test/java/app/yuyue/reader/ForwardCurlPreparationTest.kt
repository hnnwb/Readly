package app.yuyue.reader

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardCurlPreparationTest {
    @Test
    fun holdsTheOriginOnlyAfterCapturingItsReadyWebView() = runBlocking {
        val events = mutableListOf<String>()

        val held = prepareCurlOriginPage(
            awaitOriginFrame = { events.add("origin drawn") },
            captureWebView = { events.add("WebView captured") },
            holdOrigin = { events.add("origin held") },
        )

        assertTrue(held)
        assertEquals(listOf("origin drawn", "WebView captured", "origin held"), events)
    }

    @Test
    fun unsuccessfulOriginCaptureLeavesTheLivePageVisible() = runBlocking {
        var held = false
        val prepared = prepareCurlOriginPage(
            awaitOriginFrame = { true },
            captureWebView = { false },
            holdOrigin = { held = true },
        )

        assertFalse(prepared)
        assertFalse(held)
    }

    @Test
    fun usesFrozenDestinationAfterHoldingOriginAndWaitingForDestinationFrame() = runBlocking {
        val frames = mutableListOf<String>()
        val destination = Any()

        val under = prepareForwardCurlUnderPage(
            timeoutMs = 5_000,
            awaitHoldFrame = { frames.add("origin drawn") },
            stageDestination = { frames.add("destination staged") },
            awaitDestinationFrame = { frames.add("destination drawn") },
            captureDestination = {
                frames.add("destination captured")
                destination
            },
        )

        assertSame(destination, under)
        assertEquals(listOf("origin drawn", "destination staged", "destination drawn", "destination captured"), frames)
    }

    @Test
    fun timedOutDestinationCapturePreventsCurlAndCancelsCapture() = runBlocking {
        val frames = mutableListOf<String>()
        val under = prepareForwardCurlUnderPage<Any>(
            timeoutMs = 150,
            awaitHoldFrame = { true },
            stageDestination = { frames.add("destination staged") },
            awaitDestinationFrame = { true },
            captureDestination = {
                try {
                    awaitCancellation()
                } finally {
                    frames.add("destination capture cancelled")
                }
            },
        )

        assertNull(under)
        assertEquals(listOf("destination staged", "destination capture cancelled"), frames)
    }

    @Test
    fun unsuccessfulDestinationDrawPreventsCurlWithoutCapturingIt() = runBlocking {
        var staged = false
        var captured = false
        val under = prepareForwardCurlUnderPage(
            timeoutMs = 5_000,
            awaitHoldFrame = { true },
            stageDestination = { staged = true },
            awaitDestinationFrame = { false },
            captureDestination = {
                captured = true
                Any()
            },
        )

        assertTrue(staged)
        assertFalse(captured)
        assertNull(under)
    }
}
