package app.yuyue.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.yuyue.design.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import kotlinx.coroutines.delay
import app.yuyue.t
import uniffi.yuyue_core.BookFormat
import uniffi.yuyue_core.LayoutMode
import kotlin.math.roundToInt

internal val ReaderModel.supportsAutoPage: Boolean
    get() = when (detail?.summary?.format) {
        BookFormat.EPUB, BookFormat.TXT, BookFormat.MARKDOWN, BookFormat.MOBI -> true
        else -> false
    }

@Composable
internal fun AutoPageEntry(auto: AutoPage, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(YY.c.card)
            .testTag("yy.reader.autoPage").clickable(onClick = open).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(t("自动翻页"), Modifier.weight(1f), color = YY.c.t1, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        if (auto.mode == AutoPage.Mode.Paused) Text(t("已暂停"), color = YY.c.t2, fontSize = 13.sp)
        Text("  ›", color = YY.c.t2, fontSize = 18.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AutoPageControls(model: ReaderModel, busy: Boolean) {
    val auto = model.autoPage
    AutoReadingSession(model, busy)
    if (!auto.panel) return
    var options by remember(model) {
        mutableStateOf(ReadingOptions.load(model.context, model.settings.mode == LayoutMode.SCROLLED))
    }
    var screen by remember(model) { mutableStateOf<ReadingScreen?>(null) }
    LaunchedEffect(model, model.section, model.page, model.activePageWidth, model.activePageHeight, model.activeColumns) {
        screen = null
        repeat(20) {
            val page = model.pager.current
            if (page != null && page.isReady) {
                screen = ScreenMeasure.read(page, model.activeColumns)
                if (screen != null) return@LaunchedEffect
            }
            delay(100)
        }
    }
    val dismiss = { auto.panel = false }
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = YY.c.bg, dragHandle = { YYSheetDragHandle(bottom = 2.dp) }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.67f).padding(horizontal = 16.dp).padding(bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            YYSheetHeader(t("自动翻页"), if (auto.mode == AutoPage.Mode.Paused) t("已暂停") else null, dismiss)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ReadingSettings(options, screen) { options = it; it.save() }
            }
            val hint = when {
                model.isVertical -> t("请先切换至横排。")
                model.isPlaying -> t("请先暂停朗读。")
                model.player?.spot != null -> t("开始自动翻页将结束朗读。")
                else -> t("轻点屏幕中间暂停自动翻页。")
            }
            Text(hint, color = YY.c.t2, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (auto.mode != AutoPage.Mode.Off) {
                    YYButton(t("关闭"), size = ButtonSize.Large,
                        modifier = Modifier.weight(1f).testTag("yy.reader.autoPage.stop"), onClick = auto::stop)
                }
                YYButton(if (auto.mode == AutoPage.Mode.Paused) t("继续") else t("开始"),
                    kind = ButtonKind.Main, size = ButtonSize.Large, wide = true,
                    enabled = !model.isPlaying && !model.isVertical && !busy && !model.autoPageBusy,
                    modifier = Modifier.weight(1f).testTag("yy.reader.autoPage.start")) {
                    options.save()
                    model.beginAutoReading(options)
                }
            }
        }
    }
}

@Composable
private fun ReadingSettings(o: ReadingOptions, screen: ReadingScreen?, change: (ReadingOptions) -> Unit) {
    YYSegments(listOf(true to t("智能调速"), false to t("固定时间")), o.smart,
        { change(o.copy(smart = it)) }, modifier = Modifier.fillMaxWidth().testTag("yy.reader.autoPage.mode"))
    SpeedScale(o, screen, change)
    YYSegments(listOf(false to t("左右翻页"), true to t("上下滚动")), o.scroll,
        { change(o.copy(scroll = it)) }, modifier = Modifier.fillMaxWidth().testTag("yy.reader.autoPage.layout"))
    GuideChoices(o.guide) { change(o.copy(guide = it)) }
    if (!o.scroll) {
        Text(t("翻页提示"), color = YY.c.t2, fontSize = 13.sp)
        YYSegments(listOf(PageHint.Line to t("进度线"), PageHint.Seconds to t("秒数"),
            PageHint.LastThree to t("最后 3 秒"), PageHint.None to t("关闭")), o.hint,
            { change(o.copy(hint = it)) }, small = true, modifier = Modifier.fillMaxWidth().testTag("yy.reader.autoPage.hint"))
    }
    TimerOptions(o.minutes) { change(o.copy(minutes = it)) }
}

@Composable
private fun TimerOptions(minutes: Int, change: (Int) -> Unit) {
    val presets = listOf(15, 30, 45, 60)
    var custom by rememberPref("reader.autoPage.custom", minutes > 0 && minutes !in presets)
    val label = when (minutes) {
        CHAPTER_END -> t("本章结束")
        0 -> t("不限时")
        else -> t("%lld 分钟", minutes.toLong())
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(t("定时停止"), Modifier.weight(1f), color = YY.c.t2, fontSize = 13.sp)
        Text(label, color = YY.tint.accent, fontSize = 13.sp)
    }
    val choices = listOf(0 to t("不限时"), CHAPTER_END to t("本章结束"), -2 to t("自定义"))
    val rows = listOf(choices, presets.map { it to t("%lld 分钟", it.toLong()) })
    for (row in rows) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            for ((choice, title) in row) {
                val on = if (custom) choice == -2 else choice == minutes
                Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                    .background(if (on) YY.tint.accentSoft else YY.c.card)
                    .testTag("yy.reader.autoPage.timer.$choice").semantics { selected = on }
                    .clickable {
                        custom = choice == -2
                        change(if (custom) minutes.takeIf { it > 0 } ?: 10 else choice)
                    }.heightIn(min = 34.dp), contentAlignment = Alignment.Center) {
                    Text(title, color = if (on) YY.tint.accent else YY.c.t1, fontSize = 12.sp)
                }
            }
        }
    }
    if (custom) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            YYButton("−", enabled = minutes > 1) { change(minutes - 1) }
            YYSlider(minutes.toFloat(), { change(it.roundToInt()) }, 1f..1440f, modifier = Modifier.weight(1f),
                description = t("定时停止"), state = label)
            YYButton("+", enabled = minutes < 1440) { change(minutes + 1) }
        }
    }
    Spacer(Modifier.height(4.dp))
}

internal val Guide.ink: Color get() = when (this) {
    Guide.None -> Color.Transparent
    Guide.Pink -> Color(0xFFE06C88)
    Guide.Purple -> Color(0xFF9478CC)
    Guide.Blue -> Color(0xFF4A8FE0)
    Guide.Green -> Color(0xFF36A879)
    Guide.Orange -> Color(0xFFE29244)
}

@Composable
private fun GuideChoices(selected: Guide, pick: (Guide) -> Unit) {
    val names = listOf(t("无"), t("粉色"), t("紫色"), t("蓝色"), t("绿色"), t("橙色"))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(t("划线导读"), Modifier.weight(1.8f), color = YY.c.t2, fontSize = 13.sp)
        Guide.entries.forEachIndexed { i, guide ->
            Box(Modifier.weight(1f).height(40.dp).testTag("yy.reader.guide." + guide.name)
                .semantics { contentDescription = names[i] }.clickable { pick(guide) }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(32.dp).border(1.dp, if (guide == selected) YY.tint.accent else Color.Transparent, CircleShape)
                    .padding(3.dp).background(if (i == 0) YY.c.card else guide.ink, CircleShape),
                    contentAlignment = Alignment.Center) {
                    if (i == 0) Text("∅", color = YY.c.t2, fontSize = 15.sp)
                    else if (guide == selected) Text("✓", color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun SpeedScale(o: ReadingOptions, screen: ReadingScreen?, change: (ReadingOptions) -> Unit) {
    val rate = if (o.smart) t("%lld 字/分钟", o.rate.toLong()) else rateLabel(o.speed / 10f)
    val info = if (screen == null) "…" else t("本屏约 %lld 字 · %lld 秒", screen.units.toLong(),
        (o.duration(screen) / 1000.0).roundToInt().toLong())
    val value = if (o.smart) o.rate / 50 else o.speed
    val min = if (o.smart) 2 else 5
    fun set(v: Int) = change(if (o.smart) o.copy(rate = v * 50) else o.copy(speed = v))
    Column(Modifier.fillMaxWidth().background(YY.c.card, RoundedCornerShape(18.dp)).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(rate, Modifier.weight(1f), color = YY.tint.accent, style = YY.tnum, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(info, color = YY.c.t2, fontSize = 12.sp)
        }
        YYSlider(value.toFloat(), { set(it.roundToInt().coerceIn(min, 30)) }, min.toFloat()..30f,
            modifier = Modifier.testTag("yy.reader.autoPage.speed"), description = t("翻页速度"), state = "$rate · $info")
        val ink = YY.c.t2
        val accent = YY.tint.accent
        Canvas(Modifier.fillMaxWidth().padding(horizontal = 11.dp).height(9.dp)) {
            for (i in min..30) {
                val x = size.width * (i - min) / (30 - min).toFloat()
                val major = i == min || i % (if (o.smart) 6 else 5) == 0
                drawLine(if (i == value) accent else ink.copy(alpha = if (major) 0.75f else 0.32f),
                    Offset(x, 0f), Offset(x, size.height * if (major) 1f else 0.5f), 1.dp.toPx())
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val ticks = if (o.smart) listOf(2, 6, 12, 18, 24, 30) else listOf(5, 10, 15, 20, 25, 30)
            for (v in ticks) {
                val label = when (v) {
                    min -> t("慢")
                    30 -> t("快")
                    else -> if (o.smart) (v * 50).toString() else "%.1f".format(v / 10f)
                }
                Text(label, Modifier.clickable { set(v) }.padding(vertical = 6.dp),
                    color = if (v == value) accent else ink, style = YY.tnum, fontSize = 13.sp)
            }
        }
        if (o.scroll && screen != null) ScrollPreview(o, screen)
    }
}
