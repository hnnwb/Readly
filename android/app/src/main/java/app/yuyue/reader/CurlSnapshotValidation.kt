package app.yuyue.reader

import kotlin.math.abs

/** WebView can submit a frame while some of the destination's Chromium tiles are still empty. */
internal object CurlSnapshotValidation {
    private const val GRID_SIZE = 8
    private const val COLOR_DELTA = 12
    private const val SAMPLE_COUNT = 256

    /** Find uniform areas cheaply. DOM geometry decides which areas should contain text. */
    fun flatCells(width: Int, height: Int, readRow: (y: Int, row: IntArray) -> Unit): List<Int> {
        if (width <= 0 || height <= 0) return emptyList()
        val cellCount = GRID_SIZE * GRID_SIZE
        val reference = IntArray(cellCount)
        val sampled = BooleanArray(cellCount)
        val varied = BooleanArray(cellCount)
        val row = IntArray(width)
        val stepX = maxOf(1, width / SAMPLE_COUNT)
        val stepY = maxOf(1, height / SAMPLE_COUNT)
        for (y in stepY / 2 until height step stepY) {
            readRow(y, row)
            val rowIndex = y * GRID_SIZE / height * GRID_SIZE
            for (x in stepX / 2 until width step stepX) {
                val cell = rowIndex + x * GRID_SIZE / width
                if (varied[cell]) continue
                val pixel = row[x]
                if (!sampled[cell]) {
                    reference[cell] = pixel
                    sampled[cell] = true
                } else if (differentColor(pixel, reference[cell])) {
                    varied[cell] = true
                }
            }
        }
        return varied.indices.filter { sampled[it] && !varied[it] }
    }

    private fun differentColor(a: Int, b: Int): Boolean {
        if (a == b) return false
        return abs((a and 255) - (b and 255)) >= COLOR_DELTA ||
            abs((a ushr 8 and 255) - (b ushr 8 and 255)) >= COLOR_DELTA ||
            abs((a ushr 16 and 255) - (b ushr 16 and 255)) >= COLOR_DELTA
    }

    /** Read the positioned document without changing its styling, scroll, or rendered pixels. */
    fun missingTextProbe(page: Int, scrollCssX: Double, flatCells: List<Int>): String = """
        (() => {
            const content = document.getElementById('yy-content');
            const width = innerWidth, height = innerHeight;
            if (!content || width <= 1 || height <= 1 || yy.currentPage() !== $page ||
                Math.abs(scrollX - $scrollCssX) > 2) return null;
            const size = $GRID_SIZE;
            const cellWidth = width / size, cellHeight = height / size;
            const flat = new Set(${flatCells.joinToString(prefix = "[", postfix = "]")});
            const missing = new Set();
            const visible = new Map();
            function drawsText(el) {
                if (!el || el === content.parentElement) return true;
                if (visible.has(el)) return visible.get(el);
                const style = getComputedStyle(el);
                const draws = style.display !== 'none' && style.visibility === 'visible' &&
                    Number(style.opacity) > 0.05 && style.contentVisibility !== 'hidden' &&
                    drawsText(el.parentElement);
                visible.set(el, draws);
                return draws;
            }
            function checkContentRect(box) {
                if (box.width < 4 || box.height < 4 || box.bottom <= 0 || box.top >= height ||
                    box.right <= 0 || box.left >= width) return;
                const y = (box.top + box.bottom) / 2;
                const row = Math.floor(y / cellHeight) * size;
                const first = Math.max(0, Math.floor(box.left / cellWidth));
                const last = Math.min(size - 1, Math.floor(box.right / cellWidth));
                for (let column = first; column <= last; column++) {
                    const cell = row + column;
                    if (!flat.has(cell) || missing.has(cell)) continue;
                    const overlap = Math.min(box.right, (column + 1) * cellWidth) -
                        Math.max(box.left, column * cellWidth);
                    if (overlap >= Math.min(12, box.width * 0.75)) missing.add(cell);
                }
            }
            for (const text of content.querySelectorAll('.s[data-s]')) {
                if (!text.textContent.trim() || !drawsText(text)) continue;
                for (const box of text.getClientRects()) checkContentRect(box);
            }
            for (const image of content.querySelectorAll('img')) {
                if (!image.complete || !image.naturalWidth || !drawsText(image)) continue;
                for (const box of image.getClientRects()) checkContentRect(box);
            }
            return Array.from(missing);
        })()
    """.trimIndent()
}

/** The caller's preparation deadline covers all attempts, including the fresh frame fences. */
internal suspend fun retryCurlSnapshot(
    awaitFreshFrame: suspend () -> Boolean,
    capture: suspend (attempt: Int) -> Boolean,
): Boolean {
    for (attempt in 1..3) {
        if (attempt > 1 && !awaitFreshFrame()) return false
        if (capture(attempt)) return true
    }
    return false
}
