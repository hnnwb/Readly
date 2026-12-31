package app.yuyue.reader

import kotlinx.coroutines.withTimeoutOrNull

/** The full page visible at the end of a completed turn or a drag that snapped back. */
internal fun <Frame : Any> curlLandingPage(front: Frame, under: Frame, forward: Boolean, commit: Boolean): Frame =
    if (forward == commit) under else front

/** A frame for a viewport that changed during a reflow cannot release the held page. */
internal suspend fun <Viewport : Any> awaitStableCurlLandingFrame(
    timeoutMs: Long,
    currentViewport: () -> Viewport?,
    awaitFrame: suspend (Viewport) -> Boolean,
): Boolean = withTimeoutOrNull(timeoutMs) {
    var viewport = currentViewport() ?: return@withTimeoutOrNull false
    while (awaitFrame(viewport)) {
        val latest = currentViewport() ?: return@withTimeoutOrNull false
        if (latest == viewport) return@withTimeoutOrNull true
        viewport = latest
    }
    false
} == true
