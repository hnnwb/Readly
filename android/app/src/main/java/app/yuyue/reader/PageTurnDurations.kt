package app.yuyue.reader

import app.yuyue.design.Prefs
import uniffi.yuyue_core.LayoutMode

/** Each reading animation retains its own duration when the user switches page-turn styles. */
object PageTurnDurations {
    enum class Mode(val key: String, val defaultMs: Int, val minMs: Int, val maxMs: Int, val stepMs: Int) {
        SLIDE("reader.pageTurnSlideMs", 260, 100, 1000, 10),
        COVER("reader.pageTurnCoverMs", 260, 100, 1000, 10),
        CURL("reader.pageTurnCurlMs", 800, 300, 1200, 25),
        SCROLL("reader.pageTurnScrollMs", 260, 100, 1000, 10),
    }

    fun mode(pageTurn: PageTurn, layoutMode: LayoutMode): Mode = when {
        layoutMode == LayoutMode.SCROLLED -> Mode.SCROLL
        pageTurn == PageTurn.COVER -> Mode.COVER
        pageTurn == PageTurn.CURL -> Mode.CURL
        else -> Mode.SLIDE
    }

    fun defaultMs(mode: Mode): Int = mode.defaultMs
    fun range(mode: Mode): IntRange = mode.minMs..mode.maxMs
    fun step(mode: Mode): Int = mode.stepMs

    fun sanitize(mode: Mode, ms: Int): Int {
        val bounded = ms.coerceIn(range(mode))
        val aligned = mode.minMs + ((bounded - mode.minMs + mode.stepMs / 2) / mode.stepMs) * mode.stepMs
        return aligned.coerceIn(range(mode))
    }

    fun current(mode: Mode): Int {
        if (!Prefs.isReady) return defaultMs(mode)
        val stored = runCatching { Prefs.int(mode.key, defaultMs(mode)) }.getOrDefault(defaultMs(mode))
        return sanitize(mode, stored)
    }

    fun set(mode: Mode, ms: Int) {
        if (Prefs.isReady) Prefs.set(mode.key, sanitize(mode, ms))
    }
}
