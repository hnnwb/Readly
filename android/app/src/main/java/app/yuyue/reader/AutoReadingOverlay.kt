package app.yuyue.reader

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.yuyue.design.YY
import app.yuyue.design.YYMotion
import app.yuyue.design.YYPaper
import kotlinx.coroutines.delay
import kotlin.math.ceil

@Composable
internal fun AutoReadingOverlay(model: ReaderModel) {
    val auto = model.autoPage
    val options = auto.session ?: return
    if (auto.mode != AutoPage.Mode.Running || auto.touching || auto.startedAt == 0L) return
    val sample = auto.screen ?: return
    if (options.scroll) {
        if (options.guide != Guide.None) Canvas(Modifier.fillMaxSize()) {
            val margin = model.activeSideMargin.dp.toPx()
            val y = size.height * 0.42f
            drawLine(options.guide.ink, Offset(margin, y), Offset(size.width - margin, y), 1.5.dp.toPx())
        }
        return
    }
    if (options.hint == PageHint.None && options.guide == Guide.None) return
    PageOverlay(options, sample, auto.startedAt, model.paperTokens)
}

@Composable
private fun PageOverlay(options: ReadingOptions, screen: ReadingScreen, start: Long, paper: YYPaper) {
    val duration = options.duration(screen)
    val reduce = YYMotion.isReduceMotion() || EInk.on
    var elapsed by remember(start) { mutableLongStateOf(0L) }
    LaunchedEffect(start, duration) {
        while (elapsed < duration) {
            elapsed = (SystemClock.elapsedRealtime() - start).coerceIn(0L, duration)
            delay(if (reduce) 250 else 50)
        }
    }
    val fraction = elapsed.toFloat() / duration
    val remaining = duration - elapsed
    Box(Modifier.fillMaxSize().navigationBarsPadding()) {
        val accent = YY.tint.accent
        if (options.hint == PageHint.Line) Canvas(Modifier.fillMaxWidth().height(2.dp).align(Alignment.BottomStart)) {
            drawLine(accent, Offset(0f, size.height / 2), Offset(size.width * fraction, size.height / 2), size.height)
        }
        if (remaining > 0 && (options.hint == PageHint.Seconds || options.hint == PageHint.LastThree && remaining <= 3000)) {
            val fade = if (reduce || options.hint == PageHint.Seconds) 1f else ((3000 - remaining) / 140f).coerceIn(0f, 1f)
            Text(ceil(remaining / 1000.0).toInt().toString(), color = paper.ink, style = YY.tnum, fontSize = 14.sp,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = 34.dp)
                    .graphicsLayer { alpha = fade }.background(paper.bg.copy(alpha = 0.92f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 9.dp, vertical = 3.dp))
        }
    }
    if (options.guide != Guide.None && screen.lines.isNotEmpty()) Canvas(Modifier.fillMaxSize()) {
        val line = screen.lines[screen.lineIndex(fraction)]
        val y = line.bottom * size.height + 1.dp.toPx()
        drawLine(options.guide.ink, Offset(line.left * size.width, y), Offset(line.right * size.width, y), 1.5.dp.toPx())
    }
}

/** Preview at the actual reading velocity without moving the reader's position. */
@Composable
internal fun ScrollPreview(options: ReadingOptions, screen: ReadingScreen) {
    val ink = YY.c.t2.copy(alpha = 0.48f)
    val reduce = YYMotion.isReduceMotion() || EInk.on
    val duration = options.duration(screen)
    var offset by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(duration, reduce) {
        if (reduce) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            offset = (offset + (now - last) / 1_000_000f / duration) % 1f
            last = now
        }
    }
    Canvas(Modifier.fillMaxWidth().height(32.dp).clipToBounds()) {
        val spacing = size.height / 4
        for (i in 0..4) {
            val y = (i - offset * 4 % 1) * spacing
            drawLine(ink, Offset(0f, y), Offset(size.width * 0.9f, y), 1.5.dp.toPx())
        }
        val guide = size.height * 0.42f
        drawLine(options.guide.ink, Offset(0f, guide), Offset(size.width, guide), 1.dp.toPx())
    }
}
