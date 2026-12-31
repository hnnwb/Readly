package app.yuyue.reader

import uniffi.yuyue_core.SectionPageSample
import uniffi.yuyue_core.SectionSummary
import uniffi.yuyue_core.bookPageOffsets

/** A snapshot of one layout. Offsets and section-local pages are zero based, book pages start at 1. */
internal class BookPageIndex(
    private val sections: List<SectionSummary>,
    private val layouts: Map<Int, SectionLayout>,
    unitsPerPage: Double,
    savedCounts: Map<Int, Int> = emptyMap(),
) {
    // After a cold jump, measuring a preceding section replaces its estimate. All later book
    // numbers shift by that difference. The (section, localPage) anchor stays on the same screen.
    private val offsets = bookPageOffsets(
        sections.mapIndexed { index, section ->
            // A saved image bookmark can be beyond the one-screen estimate of a cold section.
            val count = layouts[index]?.pageCount ?: savedCounts[index] ?: 0
            if (section.linear) SectionPageSample(section.units, count.coerceAtLeast(0).toUInt()) else null
        },
        unitsPerPage,
    ).map { it.coerceAtMost(Int.MAX_VALUE.toUInt()).toInt() }

    val total: Int get() = offsets.last()

    // Use the same numbered screens from the first estimate onward, including sparse chapters.
    fun progressFraction(section: Int, localPage: Int): Double? =
        page(section, localPage)?.let { ReaderProgressNav.fractionForPage(it, total) }

    fun pageAtFraction(fraction: Double): Int = ReaderProgressNav.estimatedPage(fraction, total)

    fun page(section: Int, localPage: Int): Int? {
        if (section !in sections.indices || total == 0) return null
        val count = offsets[section + 1] - offsets[section]
        // A linear=no insert shares the previous numbered page (or the first at the front).
        if (count == 0) return offsets[section].coerceAtLeast(1)
        return offsets[section] + localPage.coerceIn(0, count - 1) + 1
    }

    /** Image screens and continuations can share a sentence. Keep the local page when known. */
    fun pageForSentence(section: Int, sentence: Int, localPage: Int? = null): Int? {
        if (localPage != null) return page(section, localPage)
        val summary = sections.getOrNull(section) ?: return null
        val count = offsets[section + 1] - offsets[section]
        val local = layouts[section]?.sentencePages?.getOrNull(sentence)?.takeIf { it >= 0 }
            ?: (sentence.coerceAtLeast(0).toLong() * count / summary.sentences.coerceAtLeast(1u).toLong())
                .coerceAtMost(count.toLong()).toInt()
        return page(section, local)
    }

    data class Location(val section: Int, val localPage: Int, val sentence: Int)

    fun locate(bookPage: Int): Location? {
        if (bookPage !in 1..total) return null
        // First cumulative end at or beyond the requested page. Repeated ends skip non-linear sections.
        var lo = 0
        var hi = sections.lastIndex
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (offsets[mid + 1] < bookPage) lo = mid + 1 else hi = mid
        }
        val local = bookPage - offsets[lo] - 1
        val count = offsets[lo + 1] - offsets[lo]
        // Approximate a text anchor for consumers that cannot address individual screens.
        val sentences = sections[lo].sentences.toLong()
        val sentence = layouts[lo]?.firstSentence(local)
            ?: ((local.toLong() * sentences + count - 1) / count)
                .coerceAtMost((sentences - 1).coerceIn(0, Int.MAX_VALUE.toLong())).toInt()
        return Location(lo, local, sentence)
    }
}
