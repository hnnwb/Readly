package app.yuyue.reader

import android.content.Context
import app.yuyue.design.Prefs
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.math.roundToLong

internal enum class PageHint { Line, Seconds, None, LastThree }
internal enum class Guide { None, Pink, Purple, Blue, Green, Orange }
internal const val CHAPTER_END = -1
private const val KEY = "reader.autoPage."

internal data class ReadingOptions(
    val smart: Boolean = true,
    val rate: Int = 600,
    val speed: Int = 10,
    val scroll: Boolean = false,
    val guide: Guide = Guide.None,
    val hint: PageHint = PageHint.Line,
    val minutes: Int = 0,
) {
    fun duration(screen: ReadingScreen): Long = if (!smart) AutoPage.interval(speed) else
        (screen.units * 60_000.0 / rate.coerceIn(100, 1500) + screen.images * 3000.0)
            .roundToLong().coerceIn(3000L, 180000L)

    fun save() {
        Prefs.shared.edit().putBoolean(KEY + "smart", smart).putInt(KEY + "rate", rate)
            .putInt(KEY + "tenths", speed).putBoolean(KEY + "scroll", scroll)
            .putString(KEY + "guide", guide.name).putString(KEY + "hint", hint.name)
            .putInt(KEY + "minutes", minutes).apply()
    }

    companion object {
        fun load(context: Context, scroll: Boolean): ReadingOptions {
            if (!Prefs.contains(KEY + "smart")) {
                // Trial 1 never wrote the default 1× unless the slider was moved.
                val upgraded = context.packageName == "app.yuyue.autopage" && runCatching {
                    val info = context.packageManager.getPackageInfo(context.packageName, 0)
                    info.firstInstallTime < info.lastUpdateTime
                }.getOrDefault(false)
                Prefs.set(KEY + "smart", !upgraded && !Prefs.contains(KEY + "tenths"))
            }
            return ReadingOptions(
                Prefs.bool(KEY + "smart", true), Prefs.int(KEY + "rate", 600).coerceIn(100, 1500),
                Prefs.int(KEY + "tenths", 10).coerceIn(5, 30), Prefs.bool(KEY + "scroll", scroll),
                Guide.entries.find { it.name == Prefs.string(KEY + "guide") } ?: Guide.None,
                PageHint.entries.find { it.name == Prefs.string(KEY + "hint") } ?: PageHint.Line,
                Prefs.int(KEY + "minutes", 0).coerceIn(CHAPTER_END, 1440),
            )
        }
    }
}

internal data class ReadingLine(val left: Float, val right: Float, val bottom: Float)
internal data class ReadingScreen(
    val units: Int, val images: Int = 0, val lines: List<ReadingLine> = emptyList(),
    val chapterBottom: Float = Float.MAX_VALUE,
) {
    /** Advances proportionally to each line's visual width so short headings move faster than full lines. */
    fun lineIndex(fraction: Float): Int {
        if (lines.isEmpty()) return 0
        val clamped = fraction.coerceIn(0f, 1f)
        val total = lines.sumOf { maxOf(0.18, (it.right - it.left).toDouble()) }
        if (total <= 0.0) return (clamped * lines.size).toInt().coerceAtMost(lines.lastIndex)
        val target = clamped * total
        var acc = 0.0
        for (i in lines.indices) {
            acc += maxOf(0.18, (lines[i].right - lines[i].left).toDouble())
            if (target < acc) return i
        }
        return lines.lastIndex
    }
}

/** The last spine section of the chapter holding [section]. A chapter may span several sections
 *  (and the TOC may place several entries inside one), so 本章结束 must not stop at the end of the
 *  first one. */
internal fun chapterEndSection(
    toc: List<uniffi.yuyue_core.TocItem>, sections: Int, section: Int,
): Int {
    if (sections <= 0) return section
    val here = section.coerceIn(0, sections - 1)
    val next = toc.map { it.section.toInt() }.filter { it > here }.minOrNull()
    return ((next ?: sections) - 1).coerceIn(here, sections - 1)
}

/** Asks the page for counts and viewport-relative geometry only; no book text leaves the WebView.
 *  The measuring code lives in `reader/src/autopage.ts` so every platform reads a screen the same. */
internal object ScreenMeasure {
    suspend fun read(page: SectionPage, columns: Int): ReadingScreen? {
        val json = withTimeoutOrNull(1500) { page.ask("yy.autoScreen($columns)") } as? JSONObject ?: return null
        val rows = json.optJSONArray("lines") ?: return null
        val lines = buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONArray(index) ?: continue
                add(ReadingLine(row.optDouble(0).toFloat(), row.optDouble(1).toFloat(), row.optDouble(2).toFloat()))
            }
        }
        return ReadingScreen(json.optInt("units"), json.optInt("images"), lines, json.optDouble("bottom").toFloat())
    }
}
