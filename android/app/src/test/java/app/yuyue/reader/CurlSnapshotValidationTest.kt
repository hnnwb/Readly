package app.yuyue.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CurlSnapshotValidationTest {
    @Test
    fun findsUniformTileAmongPageTextAndPaperMargins() {
        val width = 80
        val height = 80
        val pixels = IntArray(width * height) { 0xFFFFFFFF.toInt() }
        for (y in 10 until 20) {
            for (x in 20 until 25) pixels[y * width + x] = 0xFF222222.toInt()
        }

        val flat = CurlSnapshotValidation.flatCells(width, height) { y, row ->
            pixels.copyInto(row, startIndex = y * width, endIndex = (y + 1) * width)
        }

        assertTrue(flat.contains(9))
        assertFalse(flat.contains(10))
        assertTrue(flat.all { it in 0 until 64 })
    }

    @Test
    fun generatesAProbeBoundToTheTargetPageAndViewport() {
        val probe = CurlSnapshotValidation.missingTextProbe(page = 3, scrollCssX = 822.0, flatCells = listOf(6, 7))

        assertTrue(probe.contains("yy.currentPage() !== 3"))
        assertTrue(probe.contains("Math.abs(scrollX - 822.0) > 2"))
        assertTrue(probe.contains("new Set([6, 7])"))
        assertTrue(probe.contains("querySelectorAll('.s[data-s]')"))
        assertTrue(probe.contains("querySelectorAll('img')"))
    }

    @Test
    fun retriesAnIncompleteCaptureAfterANewWebViewFrame() = runBlocking {
        var draws = 0
        val attempts = mutableListOf<Int>()

        val accepted = retryCurlSnapshot(
            awaitFreshFrame = { draws++; true },
            capture = { attempt ->
                attempts.add(attempt)
                attempt == 2
            },
        )

        assertTrue(accepted)
        assertEquals(listOf(1, 2), attempts)
        assertEquals(1, draws)
    }

    @Test
    fun stopsAfterThreeIncompleteCaptures() = runBlocking {
        var draws = 0
        var attempts = 0

        val accepted = retryCurlSnapshot(
            awaitFreshFrame = { draws++; true },
            capture = { attempts++; false },
        )

        assertFalse(accepted)
        assertEquals(3, attempts)
        assertEquals(2, draws)
    }

    @Test
    fun doesNotRetryWhenThePageCouldNotProduceAnotherFrame() = runBlocking {
        var attempts = 0

        val accepted = retryCurlSnapshot(
            awaitFreshFrame = { false },
            capture = { attempts++; false },
        )

        assertFalse(accepted)
        assertEquals(1, attempts)
    }
}
