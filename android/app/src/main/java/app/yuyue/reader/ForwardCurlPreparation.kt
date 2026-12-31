package app.yuyue.reader

import kotlinx.coroutines.withTimeoutOrNull

/** Freeze the origin before scrolling to replace its WebView tiles. */
internal suspend fun prepareCurlOriginPage(
    awaitOriginFrame: suspend () -> Boolean,
    captureWebView: suspend () -> Boolean,
    holdOrigin: () -> Unit,
): Boolean {
    if (!awaitOriginFrame() || !captureWebView()) return false
    holdOrigin()
    return true
}

/** Prepare the under-page. A null result prevents starting a curl with an unprotected underside. */
internal suspend fun <Frame : Any> prepareForwardCurlUnderPage(
    timeoutMs: Long,
    awaitHoldFrame: suspend () -> Boolean,
    stageDestination: () -> Unit,
    awaitDestinationFrame: suspend () -> Boolean,
    captureDestination: suspend () -> Frame?,
): Frame? = withTimeoutOrNull(timeoutMs) {
    if (!awaitHoldFrame()) return@withTimeoutOrNull null
    stageDestination()
    if (!awaitDestinationFrame()) return@withTimeoutOrNull null
    captureDestination()
}
