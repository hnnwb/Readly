package app.yuyue.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AutoReadingTest {
    @Test fun visibleUnitsAndImagesSetDuration() {
        val smart = ReadingOptions()
        assertEquals(600, smart.rate)
        assertEquals(listOf(3000L, 5000L, 20000L, 40000L, 60000L, 180000L),
            listOf(0, 50, 200, 400, 600, 3000).map { smart.duration(ReadingScreen(it)) })
        assertEquals(26000L, smart.duration(ReadingScreen(200, images = 2)))
        assertEquals(8000L, smart.copy(rate = 1500).duration(ReadingScreen(200)))
        assertEquals(120000L, smart.copy(rate = 100).duration(ReadingScreen(200)))
    }

    @Test fun chapterEndSpansEverySectionOfTheChapter() {
        fun entry(section: Int) = uniffi.yuyue_core.TocItem("t$section", 0u, section.toUInt(), null, null)
        // 1 回 spans sections 2...4 (the TOC may also repeat a section); the next starts at 5.
        val toc = listOf(entry(2), entry(2), entry(5))
        assertEquals(4, chapterEndSection(toc, 9, 2))
        assertEquals(4, chapterEndSection(toc, 9, 4))
        assertEquals(8, chapterEndSection(toc, 9, 5))
        // A last chapter with no following entry ends at the last section.
        assertEquals(5, chapterEndSection(toc, 6, 5))
        // A stale section beyond the book still yields the book's last section.
        assertEquals(5, chapterEndSection(toc, 6, 9))
        // Unknown book shape: stay where we are rather than claiming the book ended.
        assertEquals(7, chapterEndSection(emptyList(), 0, 7))
        // Scroll mode only stops at chapter end on the chapter's last spine section.
        assertFalse(shouldStopScrollAtSectionEnd(CHAPTER_END, 2, 4))
        assertTrue(shouldStopScrollAtSectionEnd(CHAPTER_END, 4, 4))
        assertFalse(shouldStopScrollAtSectionEnd(0, 4, 4))
        assertFalse(shouldStopScrollAtSectionEnd(15, 4, 4))
    }

    @Test fun guidePacingWeightsByLineWidth() {
        val screen = ReadingScreen(120, lines = listOf(
            ReadingLine(0.1f, 0.3f, 0.2f), // short heading (width 0.2)
            ReadingLine(0.1f, 0.9f, 0.5f), // full body line (width 0.8)
        ))
        assertEquals(0, screen.lineIndex(0.1f))
        assertEquals(1, screen.lineIndex(0.25f))
        assertEquals(1, screen.lineIndex(0.95f))
    }

    @Test fun ratesAreIndependent() {
        val options = ReadingOptions(smart = false, speed = 20, rate = 900)
        assertEquals(15000L, options.duration(ReadingScreen(100, 3)))
        assertEquals(10000L, options.copy(smart = true).duration(ReadingScreen(150)))
        assertEquals(PageHint.Line, options.hint)
        assertEquals(Guide.None, options.guide)
    }

    @Test fun resizeResetsOnlyARunningSession() {
        var restored = 0
        val auto = AutoPage { restored++ }
        val options = ReadingOptions(scroll = true, minutes = 15)
        auto.begin(options)
        auto.startedAt = 123L
        auto.reset()
        assertEquals(AutoPage.Mode.Running, auto.mode)
        assertEquals(0L, auto.startedAt)
        assertEquals(900000L, auto.remainingMs)
        auto.pause()
        auto.remainingMs = 17000L
        auto.reset()
        assertEquals(AutoPage.Mode.Paused, auto.mode)
        auto.begin(options)
        assertEquals(17000L, auto.remainingMs)
        auto.stop()
        auto.stop()
        assertEquals(1, restored)
        assertNull(auto.session)
    }

    @Test fun smartDeadlineCancelsWhenResizedOrTouched() = runBlocking {
        val auto = AutoPage()
        auto.begin(ReadingOptions())
        auto.cycle(10, { AutoStep.Ready }, { fail() }, 16000L) { ms ->
            assertEquals(16000L, ms)
            auto.reset()
        }
        auto.touch(true)
        auto.cycle(10, { AutoStep.Ready }, { fail() }) { fail() }
        auto.touch(false)
        assertTrue(auto.released)
    }
}
