package app.yuyue.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import uniffi.yuyue_core.SectionKind
import uniffi.yuyue_core.SectionSummary

class BookPageIndexTest {
    @Before
    fun requireNativeCore() {
        assumeTrue("Host core required", !System.getProperty("jna.library.path").isNullOrBlank())
    }

    private fun section(units: Int, sentences: Int = 1, linear: Boolean = true) = SectionSummary(
        null, if (units == 0) SectionKind.IMAGE else SectionKind.TEXT, linear, false, "zh",
        sentences.toUInt(), units.toUInt(), 0u,
    )

    @Test
    fun frontMatterAndSparseChapterStartsAreConsecutiveInBothDirections() {
        val sections = listOf(section(0, 0), section(34), section(147), section(177), section(1416, 47), section(1412, 76))
        val cast = SectionLayout(3, 411.0, List(47) { minOf(2, it / 14) }, listOf(0, 14, 28))
        val starts = listOf(0, 9, 28, 48, 65)
        val stages = SectionLayout(5, 411.0, List(76) { sentence -> starts.indexOfLast { it <= sentence } }, starts)
        val index = BookPageIndex(sections, mapOf(4 to cast, 5 to stages), 371.2)
        assertEquals(12, index.total)
        assertEquals(7, index.pageForSentence(4, 28))
        assertEquals(8, index.pageForSentence(5, 0))
        assertEquals(9, index.pageForSentence(5, 9))
        assertEquals(10, index.pageForSentence(5, 28))
        assertEquals(BookPageIndex.Location(5, 1, 9), index.locate(9))
        for (number in 1..index.total) {
            val location = checkNotNull(index.locate(number))
            assertEquals(number, index.page(location.section, location.localPage))
            assertEquals(number, index.pageForSentence(location.section, location.sentence))
        }
    }

    @Test
    fun skipsNonLinearContentAndAddressesEachScreenWithoutSentences() {
        val sections = listOf(section(5, linear = false), section(0, 0), section(90, linear = false), section(850, 10))
        val images = SectionLayout(2, 411.0, emptyList(), listOf(-1, -1))
        val index = BookPageIndex(sections, mapOf(1 to images), 400.0)
        assertEquals(5, index.total)
        assertEquals(1, index.page(0, 0))
        assertEquals(2, index.pageForSentence(2, 0))
        assertNull(index.page(-1, 0))
        assertNull(index.page(sections.size, 0))
        assertNull(index.locate(0))
        assertNull(index.locate(6))
        assertEquals(BookPageIndex.Location(1, 1, 0), index.locate(2))
        assertEquals(3, index.page(3, 0))
        assertEquals(5, index.pageForSentence(3, 9))
        assertEquals(0.25, index.progressFraction(1, 1))
        assertEquals(0.5, index.progressFraction(3, 0))
        assertEveryScreen(index)
    }

    private fun assertEveryScreen(index: BookPageIndex) {
        for (number in 1..index.total) {
            val location = checkNotNull(index.locate(number))
            assertEquals(number, index.pageForSentence(location.section, location.sentence, location.localPage))
            val progress = checkNotNull(index.progressFraction(location.section, location.localPage))
            assertEquals(number, index.pageAtFraction(progress))
            assertEquals(location, index.locate(index.pageAtFraction(progress)))
        }
    }

    @Test
    fun sparseSentenceEstimatesAndMeasuredContinuationsPreserveEveryLocalPage() {
        val layout = SectionLayout(4, 411.0, listOf(0, 3), listOf(0, 0, -1, 1))
        val sections = listOf(section(1400, 2), section(1400, 2), section(90, linear = false))
        val index = BookPageIndex(sections, mapOf(0 to layout), 400.0)
        assertEquals(8, index.total)
        assertEquals(8, index.page(2, 3))
        assertEquals(1, index.pageForSentence(0, 0))
        assertEquals(2, index.pageForSentence(0, 0, 1))
        assertEquals(3, index.pageForSentence(0, 0, 2))
        assertEquals(1.0 / 7, index.progressFraction(0, 1))
        assertEquals(4.0 / 7, index.progressFraction(1, 0))
        assertEveryScreen(index)
    }

    @Test
    fun imageOnlyProgressAdvancesAcrossSingleScreenSections() {
        val index = BookPageIndex(List(3) { section(0, 0) }, emptyMap(), 400.0)
        assertEquals(0.0, index.progressFraction(0, 0))
        assertEquals(0.5, index.progressFraction(1, 0))
        assertEquals(1.0, index.progressFraction(2, 0))
        assertEveryScreen(index)
    }

    @Test
    fun firstImageMeasurementAndRelayoutUseTheSameScaleAsColdOpen() {
        val sections = listOf(section(400, 10), section(1200, 30), section(0, 0))
        val images = SectionLayout(2, 411.0, emptyList(), listOf(-1, -1))
        val cold = BookPageIndex(sections, emptyMap(), 400.0)
        val measured = BookPageIndex(sections, mapOf(2 to images), 400.0)
        val resized = BookPageIndex(sections, emptyMap(), 300.0)
        assertEquals(0.25, cold.progressFraction(1, 0))
        assertEquals(0.2, measured.progressFraction(1, 0))
        assertEquals(2.0 / 6, resized.progressFraction(1, 0))
        for (index in listOf(cold, measured, resized)) {
            assertEveryScreen(index)
            assertEquals(1, index.pageAtFraction(-0.1))
            assertEquals(index.total, index.pageAtFraction(1.1))
        }
        assertEquals(BookPageIndex.Location(2, 1, 0), measured.locate(measured.pageAtFraction(1.0)))
    }

    @Test
    fun coldImageBookmarkUsesTheSavedScreenUntilLayoutCanValidateIt() {
        val sections = listOf(section(100, 3), section(0, 0), section(150, 4))
        val hint = Target.Bookmark(sentence = 0, localPage = 2, pageCount = 3)
        val saved = mapOf(1 to hint.pageCount)
        val cold = BookPageIndex(sections, emptyMap(), 400.0, saved)
        assertEquals(4, cold.page(1, hint.pageIn(null)))
        assertEquals(5, cold.total)
        assertEveryScreen(cold)
        val short = SectionLayout(2, 411.0, emptyList(), listOf(-1, -1))
        val measured = BookPageIndex(sections, mapOf(1 to short), 400.0, saved)
        assertEquals(2, measured.page(1, hint.pageIn(short)))
        assertEquals(4, measured.total)
        assertEveryScreen(measured)
    }

    @Test
    fun singleScreenHasOneReachablePageAtEveryFraction() {
        val index = BookPageIndex(listOf(section(120, 3)), emptyMap(), 400.0)
        assertEquals(0.0, index.progressFraction(0, 0))
        assertEquals(1, index.pageAtFraction(0.5))
        assertEquals(1, index.pageAtFraction(1.0))
        assertEveryScreen(index)
    }

    @Test
    fun bookmarkHintSeparatesIdenticalPositionsAndRejectsStaleLayouts() {
        val images = SectionLayout(2, 411.0, emptyList(), listOf(-1, -1))
        assertEquals(0, images.bookmarkPage(0, null, 0))
        assertEquals(1, images.bookmarkPage(0, 1, 2))
        assertEquals(0, images.bookmarkPage(0, 1, 3))
        val reflowed = SectionLayout(2, 411.0, listOf(0, 1), listOf(0, 1))
        assertEquals(0, reflowed.bookmarkPage(0, 1, 2))
    }

    @Test
    fun coldPredecessorCorrectionRenumbersButKeepsTheLocalTarget() {
        val sections = listOf(section(1100, 9), section(800, 4))
        val target = SectionLayout(2, 411.0, listOf(0, 0, 1, 1), listOf(0, 2))
        val cold = BookPageIndex(sections, mapOf(1 to target), 400.0)
        val location = checkNotNull(cold.locate(5))
        assertEquals(BookPageIndex.Location(1, 1, 2), location)
        val previous = SectionLayout(1, 411.0, List(9) { 0 }, listOf(0))
        val measured = BookPageIndex(sections, mapOf(0 to previous, 1 to target), 400.0)
        assertEquals(3, measured.page(location.section, location.localPage))
        assertEquals(location, measured.locate(3))
        assertEveryScreen(measured)
    }
}
