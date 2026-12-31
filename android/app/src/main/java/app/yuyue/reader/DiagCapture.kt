package app.yuyue.reader

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.FileProvider
import app.yuyue.design.findActivity
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max

/** One turn can span multiple bounded segments. Only a full quiet tail ends the recording. */
internal class DiagWindow {
    enum class Action { Record, NextSegment, Finish }

    private var idleSince: Long? = null

    fun onActivity() {
        idleSince = null
    }

    fun afterFrame(nowNanos: Long, segmentStartNanos: Long, frames: Int, busy: Boolean): Action {
        if (busy) {
            idleSince = null
        } else {
            val since = idleSince ?: nowNanos.also { idleSince = it }
            if (nowNanos - since >= 400_000_000L) return Action.Finish
        }
        return if (frames >= 300 || nowNanos - segmentStartNanos >= 6_000_000_000L) {
            Action.NextSegment
        } else Action.Record
    }
}

/** Only complete sessions from this build can be counted, retained or shared. */
internal fun currentDiagSessions(root: File, versionCode: Int, readVersion: (File) -> Int?): List<File> =
    root.listFiles().orEmpty().filter { dir ->
        val manifest = File(dir, "manifest.json")
        dir.isDirectory && manifest.isFile && runCatching { readVersion(manifest) }.getOrNull() == versionCode
    }.sortedBy { it.lastModified() }

/**
 * epub-test build only: records what the screen shows and what each section's document reports on
 * every frame around a page turn, so a size change that flashes by can be inspected afterwards.
 * Frames come from PixelCopy of the reader window (composited output, 1/SCALE_DIV size, async so
 * the turn animation keeps its real timing); each section also answers a per-frame typography
 * sample plus a style/class mutation log (`window.__yyDiagStart` / `__yyDiagStop`,
 * reader/src/diag.ts). The reader's 「诊断包」 chip zips the last few sessions and opens the system
 * share sheet.
 */
object DiagCapture {
    val enabled: Boolean by lazy { app.yuyue.BuildConfig.APPLICATION_ID.endsWith("epubtest") }
    /** Saved sessions so far, shown on the reader chip. */
    val turnCount = mutableStateOf(0)

    private const val MAX_SESSIONS = 8
    private const val JPEG_QUALITY = 45
    private const val SCALE_DIV = 3

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private class Session(
        val pager: ReaderPager,
        val name: String,
        val slots: List<SectionPage>,
        val startNanos: Long,
        val timing: DiagWindow,
    ) {
        val frames = ArrayList<ByteArray>()
        val native = JSONArray()
        /** 1/SCALE_DIV ARGB_8888 bitmap: PixelCopy destination, or downscale target for a full copy. */
        var small: Bitmap? = null
        /** Full-size copy/draw buffer, allocated only when the scaled PixelCopy or a window is unavailable. */
        var full: Bitmap? = null
        var useFullCopy = false
        var mode = "pixelcopy"
        var windowWidth = 0
        var windowHeight = 0
        var window: Window? = null
        var finished = false
        var shareOnSave: Context? = null
    }

    private var active: Session? = null
    private var collectingDom: Session? = null

    private val rootDir: File get() = File(app.yuyue.YuyueApp.instance.cacheDir, "export/diag")

    init {
        if (enabled) io.execute { refreshCount() }
    }

    /** Called when the pager is about to move: a touch, a tap turn or a settle. */
    fun onActivity(pager: ReaderPager) {
        if (!enabled || !pager.originalEpubLayout) return
        if (pager.width <= 0 || pager.height <= 0) return
        val current = active
        if (current != null && !current.finished && current.pager === pager) {
            current.timing.onActivity()
            return
        }
        if (current != null) finish(current)
        start(pager, DiagWindow())
    }

    private fun start(pager: ReaderPager, timing: DiagWindow, pendingShare: Context? = null) {
        val slots = pager.diagSlots()
        val name = "turn-" + SimpleDateFormat("HHmmss-SSS", Locale.US).format(Date())
        val session = Session(pager, name, slots, System.nanoTime(), timing)
        session.shareOnSave = pendingShare
        active = session
        for (slot in slots) slot.webView.evaluateJavascript("window.__yyDiagStart && window.__yyDiagStart()", null)
        val window = runCatching { pager.context.findActivity()?.window }.getOrNull()
        session.window = window
        if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            session.windowWidth = window.decorView.width
            session.windowHeight = window.decorView.height
            pumpPixelCopy(session, window)
        } else {
            startSoftware(session)
        }
    }

    private fun continueRecording(session: Session): Boolean {
        val pager = session.pager
        if (!pager.isShown || !pager.hasWindowFocus() || !pager.originalEpubLayout) {
            finish(session)
            return false
        }
        val action = session.timing.afterFrame(
            System.nanoTime(), session.startNanos, session.native.length(), pager.diagTurnBusy,
        )
        if (action == DiagWindow.Action.Record) return true
        if (action == DiagWindow.Action.NextSegment) {
            // A share tapped near the boundary still needs the landing frames in the next part.
            val pendingShare = session.shareOnSave
            session.shareOnSave = null
            finish(session, action.name)
            start(pager, session.timing, pendingShare)
        } else {
            finish(session, action.name)
        }
        return false
    }

    /** Async window capture: the copy runs off the UI thread and scales into a small bitmap. */
    private fun pumpPixelCopy(session: Session, window: Window) {
        if (active !== session || session.finished) return
        val now = System.nanoTime()
        val decor = window.decorView
        val dw = decor.width
        val dh = decor.height
        if (dw <= 0 || dh <= 0) {
            finish(session)
            return
        }
        val dest: Bitmap
        if (session.useFullCopy) {
            dest = session.full?.takeIf { it.width == dw && it.height == dh && !it.isRecycled }
                ?: runCatching { Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888) }.getOrNull()?.also {
                    session.full?.recycle()
                    session.full = it
                } ?: run {
                finish(session)
                return
            }
        } else {
            val sw = max(1, dw / SCALE_DIV)
            val sh = max(1, dh / SCALE_DIV)
            dest = session.small?.takeIf { it.width == sw && it.height == sh && !it.isRecycled }
                ?: runCatching { Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888) }.getOrNull()?.also {
                    session.small?.recycle()
                    session.small = it
                } ?: run {
                finish(session)
                return
            }
        }
        val elapsedMs = (now - session.startNanos) / 1_000_000
        val requested = runCatching {
            PixelCopy.request(window, Rect(0, 0, dw, dh), dest, { result ->
                if (active !== session || session.finished) return@request
                if (result != PixelCopy.SUCCESS) {
                    if (!session.useFullCopy) {
                        session.useFullCopy = true
                        pumpPixelCopy(session, window)
                    } else {
                        finish(session)
                    }
                    return@request
                }
                val bytes = encode(session, dest)
                if (bytes != null) session.frames.add(bytes)
                recordNative(session, elapsedMs, bytes?.size ?: -1)
                if (continueRecording(session)) pumpPixelCopy(session, window)
            }, main)
        }.isSuccess
        if (!requested) {
            if (!session.useFullCopy) {
                session.useFullCopy = true
                pumpPixelCopy(session, window)
            } else {
                finish(session)
            }
        }
    }

    /** Fallback when no window/PixelCopy is available: synchronous draw on the UI thread. */
    private fun startSoftware(session: Session) {
        session.mode = "software"
        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (active !== session || session.finished) return
                val now = System.nanoTime()
                val elapsedMs = (now - session.startNanos) / 1_000_000
                captureSoftware(session, elapsedMs)
                if (continueRecording(session)) Choreographer.getInstance().postFrameCallback(this)
            }
        }
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun captureSoftware(session: Session, elapsedMs: Long) {
        val pager = session.pager
        val w = pager.width
        val h = pager.height
        if (w <= 0 || h <= 0) return
        val full = session.full?.takeIf { it.width == w && it.height == h && !it.isRecycled }
            ?: runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565) }.getOrNull()?.also {
                session.full?.recycle()
                session.full = it
            } ?: return
        val bytes = runCatching {
            val canvas = Canvas(full)
            canvas.drawColor(pager.background)
            pager.draw(canvas)
        }.getOrNull()?.let { encode(session, full) }
        if (bytes != null) session.frames.add(bytes)
        recordNative(session, elapsedMs, bytes?.size ?: -1)
    }

    /** JPEG of `source`, downscaled into the session's small bitmap when `source` is not already it. */
    private fun encode(session: Session, source: Bitmap): ByteArray? = runCatching {
        val target: Bitmap = if (source === session.small) {
            source
        } else {
            val sw = max(1, source.width / SCALE_DIV)
            val sh = max(1, source.height / SCALE_DIV)
            val dst = session.small?.takeIf { it.width == sw && it.height == sh && !it.isRecycled }
                ?: runCatching { Bitmap.createBitmap(sw, sh, Bitmap.Config.RGB_565) }.getOrNull()?.also {
                    session.small?.recycle()
                    session.small = it
                } ?: return null
            Canvas(dst).drawBitmap(source, null, Rect(0, 0, sw, sh), Paint(Paint.FILTER_BITMAP_FLAG))
            dst
        }
        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        out.toByteArray()
    }.getOrNull()

    private fun recordNative(session: Session, elapsedMs: Long, bytes: Int) {
        val slots = JSONArray()
        for (slot in session.pager.diagSlots()) {
            val wv = slot.webView
            slots.put(
                JSONObject()
                    .put("section", slot.section ?: JSONObject.NULL)
                    .put("page", slot.page)
                    .put("ready", slot.isReady)
                    .put("visible", wv.visibility == View.VISIBLE)
                    .put("tx", wv.translationX.toDouble())
                    .put("ty", wv.translationY.toDouble())
                    .put("tz", wv.translationZ.toDouble())
                    .put("sx", wv.scaleX.toDouble())
                    .put("sy", wv.scaleY.toDouble())
                    .put("alpha", wv.alpha.toDouble())
                    .put("scrollX", wv.scrollX)
                    .put("scrollY", wv.scrollY)
                    .put("w", wv.width)
                    .put("h", wv.height)
                    .put("left", wv.left)
                    .put("top", wv.top)
                    .put("measuredWidth", wv.measuredWidth)
                    .put("measuredHeight", wv.measuredHeight)
                    .put("matrix", matrixJson(wv))
                    .put("pageCount", slot.layout?.pageCount ?: JSONObject.NULL)
                    .put("pageWidth", slot.layout?.pageWidth ?: JSONObject.NULL)
                    .put("pageHeight", slot.layout?.pageHeight ?: JSONObject.NULL)
                    .put("layoutGeneration", slot.layoutGeneration)
                    .put("textZoom", wv.settings.textZoom),
            )
        }
        session.native.put(
            JSONObject()
                .put("t", elapsedMs)
                .put("capturedUptimeMs", android.os.SystemClock.uptimeMillis())
                .put("frame", session.frames.size - 1)
                .put("bytes", bytes)
                .put("pager", session.pager.diagInfo().put("view", viewJson(session.pager)))
                .put("curlView", viewJson(session.pager.diagCurlView()))
                .put("windowDecor", session.window?.decorView?.let { viewJson(it) } ?: JSONObject.NULL)
                .put("draw", session.pager.diagCurlView().diagDrawInfo() ?: JSONObject.NULL)
                .put("curlCapture", session.pager.diagCurlCaptureInfo() ?: JSONObject.NULL)
                .put("slots", slots),
        )
    }

    private fun matrixJson(view: View): JSONArray {
        val values = FloatArray(9)
        view.matrix.getValues(values)
        return JSONArray().also { json -> values.forEach(json::put) }
    }

    private fun viewJson(view: View): JSONObject {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return JSONObject()
            .put("visibility", view.visibility)
            .put("width", view.width)
            .put("height", view.height)
            .put("measuredWidth", view.measuredWidth)
            .put("measuredHeight", view.measuredHeight)
            .put("left", view.left)
            .put("top", view.top)
            .put("screenX", location[0])
            .put("screenY", location[1])
            .put("scaleX", view.scaleX.toDouble())
            .put("scaleY", view.scaleY.toDouble())
            .put("translationX", view.translationX.toDouble())
            .put("translationY", view.translationY.toDouble())
            .put("matrix", matrixJson(view))
    }

    private fun finish(session: Session, reason: String = "Interrupted") {
        if (session.finished) return
        session.finished = true
        if (active === session) active = null
        collectingDom = session
        val dir = File(rootDir, session.name)
        val frames = session.frames.toList()
        val sections = session.slots.map { it.section ?: -1 }
        val full = session.full
        val small = session.small
        session.full = null
        session.small = null
        val slots = session.slots
        val samples = arrayOfNulls<String>(slots.size)
        var pending = slots.size
        var wrote = false
        val write = {
            if (!wrote) {
                wrote = true
                if (collectingDom === session) collectingDom = null
                val dom = samples.copyOf()
                io.execute {
                    runCatching {
                        dir.mkdirs()
                        for (i in frames.indices) {
                            File(dir, "frame-" + String.format(Locale.US, "%03d", i) + ".jpg").writeBytes(frames[i])
                        }
                        File(dir, "native.json").writeText(session.native.toString())
                        for (i in slots.indices) {
                            val text = dom[i]?.let(::decodeJsString) ?: ""
                            val sec = sections[i]
                            File(dir, "dom-$i-section-$sec.json").writeText(text.ifEmpty { "{}" })
                        }
                        File(dir, "manifest.json").writeText(manifest(session, reason))
                    }
                    full?.recycle()
                    small?.recycle()
                    refreshCount()
                }
                session.shareOnSave?.let(::exportSessions)
            }
        }
        if (pending == 0) {
            write()
            return
        }
        for (i in slots.indices) {
            val idx = i
            val done = {
                pending -= 1
                if (pending <= 0) write()
            }
            val started = runCatching {
                slots[i].webView.evaluateJavascript("window.__yyDiagStop ? window.__yyDiagStop() : ''") { raw ->
                    samples[idx] = raw
                    done()
                }
            }.isSuccess
            if (!started) done()
        }
        main.postDelayed({ if (pending > 0) { pending = 0; write() } }, 800)
    }

    private fun decodeJsString(raw: String): String {
        val value = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        return (value as? String) ?: ""
    }

    private fun manifest(session: Session, reason: String): String {
        val ctx = app.yuyue.YuyueApp.instance
        val dm = ctx.resources.displayMetrics
        return JSONObject()
            .put("name", session.name)
            .put("time", System.currentTimeMillis())
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("app", app.yuyue.BuildConfig.VERSION_NAME)
            .put("versionCode", app.yuyue.BuildConfig.VERSION_CODE)
            .put("package", ctx.packageName)
            .put("width", dm.widthPixels)
            .put("height", dm.heightPixels)
            .put("density", dm.density.toDouble())
            .put("densityDpi", dm.densityDpi)
            .put("frames", session.frames.size)
            .put("stopReason", reason)
            .put("slots", session.slots.size)
            .put("mode", session.mode)
            .put("scaleDiv", SCALE_DIV)
            .put("windowWidth", session.windowWidth)
            .put("windowHeight", session.windowHeight)
            .toString(2)
    }

    private fun sessions(): List<File> =
        currentDiagSessions(rootDir, app.yuyue.BuildConfig.VERSION_CODE) { file ->
            JSONObject(file.readText()).getInt("versionCode")
        }

    private fun refreshCount() {
        val all = sessions()
        if (all.size > MAX_SESSIONS) all.take(all.size - MAX_SESSIONS).forEach { it.deleteRecursively() }
        main.post { turnCount.value = minOf(all.size, MAX_SESSIONS) }
    }

    /** Zips the retained sessions into cache/export and opens the system share sheet. */
    fun shareLatest(context: Context) {
        // A tap just after landing must include the tail and the pending WebView callbacks.
        val pending = active ?: collectingDom
        if (pending != null) pending.shareOnSave = context else exportSessions(context)
    }

    private fun exportSessions(context: Context) {
        val zip = File(
            File(context.cacheDir, "export"),
            "yuyue-diag-" + SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date()) + ".zip",
        )
        io.execute {
            val dirs = sessions().takeLast(MAX_SESSIONS)
            if (dirs.isEmpty()) {
                main.post { Toast.makeText(context, "还没有诊断数据，先翻几页", Toast.LENGTH_SHORT).show() }
                return@execute
            }
            val result = runCatching {
                zip.parentFile?.mkdirs()
                ZipOutputStream(FileOutputStream(zip)).use { zos ->
                    for (d in dirs) {
                        d.walkTopDown().filter { it.isFile }.forEach { f ->
                            zos.putNextEntry(ZipEntry(d.name + "/" + f.relativeTo(d).path))
                            f.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                    }
                }
            }
            main.post {
                runCatching {
                    result.getOrThrow()
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", zip)
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("application/zip")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    Toast.makeText(context, "诊断包导出失败：" + (it.message ?: ""), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
