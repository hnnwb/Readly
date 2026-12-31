package app.yuyue.reader

import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.yuyue_core.LayoutMode

class PageTurnDurationsTest {
    @Test
    fun eachAnimationUsesItsOwnStoredDurationAndLumiRange() {
        val modes = PageTurnDurations.Mode.entries
        assertEquals(4, modes.map { it.key }.toSet().size)
        assertEquals(listOf(260, 260, 800, 260), modes.map { PageTurnDurations.defaultMs(it) })
        for (mode in modes) {
            val curl = mode == PageTurnDurations.Mode.CURL
            assertEquals(if (curl) 300..1200 else 100..1000, PageTurnDurations.range(mode))
            assertEquals(if (curl) 25 else 10, PageTurnDurations.step(mode))
            assertEquals(mode.minMs, PageTurnDurations.sanitize(mode, Int.MIN_VALUE))
            assertEquals(mode.maxMs, PageTurnDurations.sanitize(mode, Int.MAX_VALUE))
            for (value in mode.minMs..mode.maxMs) {
                val sanitized = PageTurnDurations.sanitize(mode, value)
                assertEquals(0, (sanitized - mode.minMs) % mode.stepMs)
                assertEquals(sanitized, PageTurnDurations.sanitize(mode, sanitized))
            }
        }
    }

    @Test
    fun stepRoundingMatchesLumiAndClampsBothEnds() {
        val slide = PageTurnDurations.Mode.SLIDE
        val curl = PageTurnDurations.Mode.CURL
        assertEquals(260, PageTurnDurations.sanitize(slide, 264))
        assertEquals(270, PageTurnDurations.sanitize(slide, 265))
        assertEquals(800, PageTurnDurations.sanitize(curl, 812))
        assertEquals(825, PageTurnDurations.sanitize(curl, 813))
        assertEquals(1200, PageTurnDurations.sanitize(curl, 9999))
    }

    @Test
    fun changingAnimationAndLayoutSelectsTheCorrectPreference() {
        for ((pageTurn, expected) in listOf(
            PageTurn.SLIDE to PageTurnDurations.Mode.SLIDE,
            PageTurn.COVER to PageTurnDurations.Mode.COVER,
            PageTurn.CURL to PageTurnDurations.Mode.CURL,
            PageTurn.NONE to PageTurnDurations.Mode.SLIDE,
        )) {
            assertEquals(expected, PageTurnDurations.mode(pageTurn, LayoutMode.PAGINATED))
            assertEquals(PageTurnDurations.Mode.SCROLL, PageTurnDurations.mode(pageTurn, LayoutMode.SCROLLED))
        }
    }
}
