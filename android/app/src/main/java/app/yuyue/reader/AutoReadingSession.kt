package app.yuyue.reader

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.yuyue.speech.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

internal val ReaderModel.autoPageBusy: Boolean
    get() = chromeShown || selection != null || markDragging || lookup != null || openNote != null ||
        openMark != null || shadowingRequest != null || adjustingSentence != null || failure != null ||
        speakerPick != null || openImage != null || searchShown || tocShown || settingsShown

@Composable
internal fun AutoReadingSession(model: ReaderModel, busy: Boolean) {
    val auto = model.autoPage
    val options = auto.session ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val playing = model.player?.state != Player.State.Stopped
    if (playing || model.isVertical || !model.supportsAutoPage) {
        SideEffect { auto.stop() }
        return
    }
    if (auto.mode != AutoPage.Mode.Running) return
    if (busy || model.autoPageBusy) {
        SideEffect { auto.pause() }
        return
    }
    DisposableEffect(model) {
        val previous = model.pager.keepScreenOn
        model.pager.keepScreenOn = true
        onDispose { model.pager.keepScreenOn = previous }
    }
    if (options.minutes > 0) {
        LaunchedEffect(model, options.minutes) {
            val start = SystemClock.elapsedRealtime()
            try {
                delay(auto.remainingMs)
                auto.stop()
            } finally {
                auto.remainingMs = (auto.remainingMs - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0L)
            }
        }
    }
    if (auto.touching) return
    val section = model.section
    val page = model.page
    val token = auto.generation
    LaunchedEffect(model, token, section, page, model.pageCount, model.activeColumns, model.settings,
        model.activePageWidth, model.activePageHeight) {
        auto.startedAt = 0L
        val pager = model.pager
        fun active() = auto.mode == AutoPage.Mode.Running && !auto.touching && token == auto.generation &&
            !model.autoPageBusy && model.player.state == Player.State.Stopped &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        // Wait for the new viewport and the current WebView, including a possible chapter reload.
        delay(if (options.scroll && auto.released) 1000 else 240)
        auto.released = false
        val current = withTimeoutOrNull(8000) {
            while (pager.current?.isReady != true || !pager.hasWindowFocus() || !pager.isShown ||
                (options.scroll && !pager.autoScrollReady)) delay(60)
            pager.current
        }
        if (current == null || !active() || pager.isSelecting) {
            if (token == auto.generation) auto.pause()
            return@LaunchedEffect
        }
        if (options.scroll) current.webView.flingScroll(0, 0)
        val sample = ScreenMeasure.read(current, model.activeColumns)
        if (sample == null || !active() || pager.current !== current) {
            if (token == auto.generation) auto.pause()
            return@LaunchedEffect
        }
        auto.screen = sample
        auto.startedAt = SystemClock.elapsedRealtime()
        if (options.scroll) {
            runScroll(model, current, options, sample, ::active)
        } else {
            auto.cycle(options.speed, inspect = {
                when {
                    !active() -> AutoStep.Blocked
                    options.minutes == CHAPTER_END && page + 1 >= model.pageCount &&
                        section >= model.chapterEndSection -> AutoStep.End
                    else -> pager.autoStep(section, page)
                }
            }, advance = pager::advanceSilently, duration = options.duration(sample))
        }
    }
}

/** 本章结束 in scroll mode only stops on the chapter's last spine section, not earlier sections. */
internal fun shouldStopScrollAtSectionEnd(minutes: Int, section: Int, chapterEndSection: Int): Boolean =
    minutes == CHAPTER_END && section >= chapterEndSection

/** Integrate a fractional pixel position against display timestamps. Never catch up after a stall. */
private suspend fun runScroll(
    model: ReaderModel, current: SectionPage, options: ReadingOptions, first: ReadingScreen, active: () -> Boolean,
) {
    val view = current.webView
    val pager = model.pager
    val stopAtChapterEnd = shouldStopScrollAtSectionEnd(options.minutes, current.section ?: model.section, model.chapterEndSection)
    var sample = first
    var sampledAt = view.scrollY
    var y = sampledAt.toDouble()
    var last = withFrameNanos { it }
    var waitingSince = 0L
    while (active() && pager.current === current) {
        val now = withFrameNanos { it }
        val ms = ((now - last) / 1_000_000.0).coerceIn(0.0, 64.0)
        last = now
        if (!active() || pager.current !== current) return
        if (!pager.hasWindowFocus() || pager.isSelecting) {
            model.autoPage.pause()
            return
        }
        if (!pager.autoScrollReady) {
            if (waitingSince == 0L) waitingSince = now
            if (now - waitingSince > 8_000_000_000L) return model.autoPage.pause()
            continue
        }
        val height = view.height.coerceAtLeast(1)
        if (abs(y - view.scrollY) > 2) y = view.scrollY.toDouble()
        if (abs(view.scrollY - sampledAt) >= height / 2 && (options.smart || stopAtChapterEnd)) {
            val measured = ScreenMeasure.read(current, 1)
            if (!active() || pager.current !== current) return
            if (measured != null) {
                sample = measured
                sampledAt = view.scrollY
            }
        }
        val chapterLimit = sampledAt + (sample.chapterBottom - 1.0) * height
        val limit = if (stopAtChapterEnd) minOf(view.maxScrollY, chapterLimit.roundToInt().coerceAtLeast(0)) else view.maxScrollY
        if (view.scrollY >= limit) {
            if (stopAtChapterEnd) return model.autoPage.stop()
            if (waitingSince == 0L) waitingSince = now
            // Give the built-in continuous chapter handoff first chance to swap WebViews.
            if (now - waitingSince < 350_000_000L) continue
            if (now - waitingSince > 8_000_000_000L) return model.autoPage.pause()
            when (pager.atScrollEnd()) {
                AutoStep.End -> return model.autoPage.stop()
                AutoStep.Blocked -> return model.autoPage.pause()
                else -> delay(120)
            }
        } else {
            waitingSince = 0L
            y = minOf(limit.toDouble(), y + height * ms / options.duration(sample))
            if (y.roundToInt() != view.scrollY) view.scrollTo(0, y.roundToInt())
        }
    }
}
