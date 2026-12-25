package com.vibe.videocutter.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

val SegmentColor = Color(0xFFC8E68C)
val KeepColor = Color(0xFF43A047)
val DropColor = Color(0xFFE53935)

private val tickSteps = doubleArrayOf(
    0.1, 0.2, 0.5, 1.0, 2.0, 5.0, 10.0, 15.0, 30.0, 60.0, 120.0, 300.0, 600.0, 1800.0, 3600.0,
)

fun segmentLetter(index: Int): String {
    var n = index
    val sb = StringBuilder()
    do {
        sb.insert(0, ('A' + n % 26))
        n = n / 26 - 1
    } while (n >= 0)
    return sb.toString()
}

/**
 * Timeline có kim phát cố định ở giữa. Vuốt ngang để tua, chụm/mở hai ngón để thu phóng.
 * [pxPerSec] = số pixel cho một giây video.
 */
@Composable
fun Timeline(
    durationUs: Long,
    positionUs: Long,
    pxPerSec: Float,
    thumbnails: List<Thumb>,
    segments: List<Segment>,
    labelOf: (Segment) -> String,
    selectedId: Long?,
    keyframes: LongArray,
    onScrub: (Long) -> Unit,
    onScrubEnd: () -> Unit,
    onZoom: (Float) -> Unit,
    onTapSegment: (Long) -> Unit,
    onHandleDrag: (id: Long, isStart: Boolean, timeUs: Long) -> Unit,
    onHandleEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val selId by rememberUpdatedState(selectedId)
    val handleDrag by rememberUpdatedState(onHandleDrag)
    val handleEnd by rememberUpdatedState(onHandleEnd)
    val pos by rememberUpdatedState(positionUs)
    val pps by rememberUpdatedState(pxPerSec)
    val segs by rememberUpdatedState(segments)
    val scrub by rememberUpdatedState(onScrub)
    val scrubEnd by rememberUpdatedState(onScrubEnd)
    val zoom by rememberUpdatedState(onZoom)
    val tap by rememberUpdatedState(onTapSegment)
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(color = Color.White, fontSize = 12.sp)
    val letterStyle = TextStyle(color = Color.Black, fontSize = 13.sp)

    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                // Một ngón: vuốt để tua, hoặc kéo tay nắm đầu/cuối của đoạn đang chọn.
                // Hai ngón: thu phóng.
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val cx = size.width / 2f
                    val posAtDown = pos
                    val ppsAtDown = pps
                    val sel = segs.firstOrNull { it.id == selId }
                    val hit = 22.dp.toPx()
                    var mode = 0 // 0 = tua, 1 = kéo đầu, 2 = kéo cuối
                    if (sel != null) {
                        val xs = cx + (sel.startUs - posAtDown) / 1_000_000f * ppsAtDown
                        val xe = cx + (sel.endUs - posAtDown) / 1_000_000f * ppsAtDown
                        val ds = abs(down.position.x - xs)
                        val de = abs(down.position.x - xe)
                        if (ds <= hit && ds <= de) mode = 1 else if (de <= hit) mode = 2
                    }
                    val slop = viewConfiguration.touchSlop
                    var moved = false
                    var zoomed = false
                    var totalDx = 0f
                    while (true) {
                        val e = awaitPointerEvent()
                        val pressed = e.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            val z = e.calculateZoom()
                            if (z != 1f) zoom(z)
                            zoomed = true
                            e.changes.forEach { it.consume() }
                            continue
                        }
                        if (zoomed) continue
                        val c = pressed[0]
                        totalDx += c.position.x - c.previousPosition.x
                        if (!moved && abs(totalDx) > slop) moved = true
                        if (moved) {
                            if (mode == 0) {
                                scrub(posAtDown - (totalDx / ppsAtDown * 1_000_000f).toLong())
                            } else if (sel != null) {
                                val t = posAtDown + ((c.position.x - cx) / ppsAtDown * 1_000_000f).toLong()
                                handleDrag(sel.id, mode == 1, t)
                            }
                            c.consume()
                        }
                    }
                    if (moved && !zoomed) {
                        if (mode == 0) scrubEnd() else handleEnd()
                    } else if (moved && mode != 0) {
                        handleEnd()
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val cx = size.width / 2f
                    val t = pos + ((offset.x - cx) / pps * 1_000_000f).toLong()
                    segs.lastOrNull { t in it.startUs..it.endUs }?.let { tap(it.id) }
                }
            }
    ) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val rulerH = 26.dp.toPx()
        val stripTop = rulerH + 4.dp.toPx()
        val stripH = h - stripTop - 14.dp.toPx()
        val kfTop = stripTop + stripH + 3.dp.toPx()
        fun x(t: Long): Float = cx + (t - pos) / 1_000_000f * pps
        val tMin = pos - ((cx / pps) * 1_000_000f).toLong()
        val tMax = pos + ((cx / pps) * 1_000_000f).toLong()

        // Vùng ngoài video
        drawRect(Color(0xFF111111), Offset(0f, 0f), Size(w, h))

        // Thước thời gian
        val minLabelPx = 70.dp.toPx()
        val step = tickSteps.firstOrNull { it * pps >= minLabelPx } ?: tickSteps.last()
        val stepUs = (step * 1_000_000).toLong()
        var t = (tMin.coerceAtLeast(0) / stepUs) * stepUs
        while (t <= tMax && t <= durationUs) {
            val xx = x(t)
            drawLine(Color.Gray, Offset(xx, rulerH - 8.dp.toPx()), Offset(xx, rulerH), 1.dp.toPx())
            val label = formatTick(t, step)
            val layout = measurer.measure(label, labelStyle)
            drawText(layout, topLeft = Offset(xx - layout.size.width / 2f, 0f))
            t += stepUs
        }

        // Dải video
        val vx0 = x(0).coerceAtLeast(0f)
        val vx1 = x(durationUs).coerceAtMost(w)
        if (vx1 > vx0) drawRect(Color(0xFF2A2A2A), Offset(vx0, stripTop), Size(vx1 - vx0, stripH))

        // Ảnh thumbnail
        for (i in thumbnails.indices) {
            val th = thumbnails[i]
            val tEnd = if (i + 1 < thumbnails.size) thumbnails[i + 1].timeUs else durationUs
            if (tEnd < tMin || th.timeUs > tMax) continue
            val x0 = x(th.timeUs)
            val x1 = x(tEnd)
            val cellW = x1 - x0
            if (cellW < 1f) continue
            // Giữ tỉ lệ ảnh: lặp ảnh nếu ô rộng hơn ảnh
            val imgW = (stripH * th.image.width / th.image.height.coerceAtLeast(1)).coerceAtLeast(8f)
            var px = x0
            while (px < x1) {
                val dw = minOf(imgW, x1 - px)
                if (px + dw >= 0 && px <= w) {
                    drawImage(
                        th.image,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize((th.image.width * dw / imgW).roundToInt().coerceAtLeast(1), th.image.height),
                        dstOffset = IntOffset(px.roundToInt(), stripTop.roundToInt()),
                        dstSize = IntSize(dw.roundToInt().coerceAtLeast(1), stripH.roundToInt()),
                    )
                }
                px += imgW
            }
        }

        // Các đoạn
        segments.forEach { s ->
            if (s.endUs < tMin || s.startUs > tMax) return@forEach
            val x0 = x(s.startUs)
            val x1 = x(s.endUs)
            val sel = s.id == selectedId
            drawRect(SegmentColor.copy(alpha = if (sel) 0.35f else 0.18f), Offset(x0, stripTop), Size(x1 - x0, stripH))
            drawRect(
                SegmentColor.copy(alpha = if (sel) 1f else 0.6f), Offset(x0, stripTop), Size(x1 - x0, stripH),
                style = Stroke(width = if (sel) 3.dp.toPx() else 1.5.dp.toPx()),
            )
            if (sel) {
                val hw = 12.dp.toPx()
                for (hx in floatArrayOf(x0, x1)) {
                    drawRect(SegmentColor, Offset(hx - hw / 2, stripTop), Size(hw, stripH))
                    drawLine(Color.Black, Offset(hx, stripTop + stripH * 0.35f), Offset(hx, stripTop + stripH * 0.65f), 2.dp.toPx())
                }
            }
            val letter = measurer.measure(labelOf(s), letterStyle)
            val lx = ((x0 + x1) / 2f).coerceIn(x0 + 2f, maxOf(x0 + 2f, x1 - letter.size.width - 2f))
            drawRect(SegmentColor, Offset(lx - 4f, stripTop - letter.size.height - 2f),
                Size(letter.size.width + 8f, letter.size.height.toFloat()))
            drawText(letter, topLeft = Offset(lx, stripTop - letter.size.height - 2f))
        }

        // Vạch keyframe
        if (keyframes.isNotEmpty()) {
            var lastX = -10f
            for (k in keyframes) {
                if (k < tMin) continue
                if (k > tMax) break
                val kx = x(k)
                if (kx - lastX < 3f) continue
                lastX = kx
                drawLine(Color(0xFF90CAF9), Offset(kx, kfTop), Offset(kx, kfTop + 8.dp.toPx()), 1.5.dp.toPx())
            }
        }

        // Kim phát
        drawLine(Color.White, Offset(cx, 0f), Offset(cx, h), 2.dp.toPx())
    }
}

private fun formatTick(us: Long, step: Double): String {
    val totalSec = us / 1_000_000.0
    return if (step < 1.0) String.format(java.util.Locale.US, "%.1f", totalSec)
    else {
        val s = (us / 1_000_000L)
        if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
        else if (s >= 60) "%d:%02d".format(s / 60, s % 60)
        else s.toString()
    }
}
