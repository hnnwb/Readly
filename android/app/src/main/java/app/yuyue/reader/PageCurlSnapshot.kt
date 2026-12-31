package app.yuyue.reader

import android.os.Build
import android.view.View
import android.webkit.WebView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Wait for the displayed WebView and its hold overlay before capturing or moving a page. */
internal object PageCurlSnapshot {
    /** Observe the next submitted frame before a snapshot or viewport change. */
    suspend fun awaitFrame(view: View): Boolean = suspendCancellableCoroutine { cont ->
        if (!view.isAttachedToWindow || !view.isHardwareAccelerated) {
            cont.resume(false)
            return@suspendCancellableCoroutine
        }
        val submitted = Runnable { if (cont.isActive) cont.resume(view.isAttachedToWindow) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val observer = view.viewTreeObserver
            observer.registerFrameCommitCallback(submitted)
            cont.invokeOnCancellation { if (observer.isAlive) observer.unregisterFrameCommitCallback(submitted) }
            view.invalidate()
        } else {
            // The first frame draws the change. The second callback runs on the next vsync.
            val first = Runnable {
                if (cont.isActive) {
                    view.invalidate()
                    view.postOnAnimation(submitted)
                }
            }
            cont.invokeOnCancellation {
                view.removeCallbacks(first)
                view.removeCallbacks(submitted)
            }
            view.postOnAnimation(first)
        }
    }

    suspend fun awaitWebViewFrame(view: ReaderWebView): Boolean {
        if (!view.isShown || !view.isAttachedToWindow || !view.isHardwareAccelerated) return false
        val ready = suspendCancellableCoroutine { cont ->
            try {
                view.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (cont.isActive) cont.resume(true)
                    }
                })
                view.invalidate()
            } catch (_: IllegalStateException) {
                if (cont.isActive) cont.resume(false)
            }
        }
        if (!ready) return false
        // A window frame can commit without repainting this WebView. Require a WebView
        // draw after Chromium's visual-state callback and after the viewport was positioned.
        val lastDraw = view.hardwareDrawCount
        while (awaitFrame(view)) {
            if (view.hardwareDrawCount != lastDraw) return true
        }
        return false
    }
}


