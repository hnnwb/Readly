package app.yuyue.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.View
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.ByteBuffer
import kotlin.coroutines.resume

internal fun copyPageCurlSnapshotRows(source: ByteBuffer, target: ByteBuffer, width: Int, height: Int, rowStride: Int): Boolean {
    val rowBytes = width * 4
    if (width <= 0 || height <= 0 || rowStride < rowBytes || target.capacity() < rowBytes * height) return false
    val start = source.position()
    if (source.remaining().toLong() < (height - 1L) * rowStride + rowBytes) return false
    target.clear()
    repeat(height) { row ->
        val offset = start + row * rowStride
        source.limit(offset + rowBytes)
        source.position(offset)
        target.put(source)
    }
    target.flip()
    return true
}

/** Records a single WebView viewport independently of the window and its frozen-page overlay. */
internal class PageCurlHardwareSnapshot(private val width: Int, private val height: Int) : AutoCloseable {
    private val frames = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    private val renderer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        RenderViewport(frames.surface, width, height)
    } else {
        null
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var packedRows: ByteBuffer? = null
    private var closed = false

    suspend fun capture(view: View, into: Bitmap, background: Int): Boolean {
        if (closed || !view.isHardwareAccelerated || view.width != width || view.height != height ||
            into.isRecycled || into.width != width || into.height != height
        ) return false
        return try {
            suspendCancellableCoroutine { frame ->
                frames.acquireLatestImage()?.close()
                fun readFrame(reader: ImageReader) {
                    if (!frame.isActive) return
                    val copied = try {
                        val image = reader.acquireLatestImage() ?: return
                        image.use { copyPixels(it, into) }
                    } catch (_: RuntimeException) {
                        false
                    }
                    frame.resume(copied)
                }
                frames.setOnImageAvailableListener(::readFrame, mainHandler)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && renderer != null) {
                    renderer.draw { drawViewport(it, view, background) }
                } else {
                    val surface = frames.surface
                    val canvas = surface.lockHardwareCanvas()
                    try {
                        drawViewport(canvas, view, background)
                    } finally {
                        surface.unlockCanvasAndPost(canvas)
                    }
                }
                readFrame(frames)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            false
        } finally {
            if (!closed) frames.setOnImageAvailableListener(null, null)
        }
    }

    private fun drawViewport(canvas: Canvas, view: View, background: Int) {
        canvas.drawColor(background)
        val save = canvas.save()
        try {
            canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
            view.draw(canvas)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun copyPixels(image: Image, into: Bitmap): Boolean {
        val plane = image.planes.singleOrNull() ?: return false
        val rowBytes = width * 4
        if (plane.pixelStride != 4 || plane.rowStride < rowBytes) return false
        val source = plane.buffer
        if (plane.rowStride == rowBytes) {
            into.copyPixelsFromBuffer(source)
        } else {
            val start = source.position()
            val tight = packedRows ?: ByteBuffer.allocateDirect(rowBytes * height).also { packedRows = it }
            if (!copyPageCurlSnapshotRows(source, tight, width, height, plane.rowStride)) return false
            into.copyPixelsFromBuffer(tight)
        }
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) renderer?.close()
        frames.close()
        packedRows = null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private class RenderViewport(surface: Surface, width: Int, height: Int) : AutoCloseable {
        private val node = RenderNode("yuyue-curl-snapshot").apply { setPosition(0, 0, width, height) }
        private val renderer = HardwareRenderer().apply {
            setOpaque(true)
            setSurface(surface)
            setContentRoot(node)
        }

        fun draw(paint: (Canvas) -> Unit) {
            val recording = node.beginRecording()
            try {
                paint(recording)
            } finally {
                node.endRecording()
            }
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
        }

        override fun close() {
            renderer.setSurface(null)
            renderer.destroy()
            node.discardDisplayList()
        }
    }
}
