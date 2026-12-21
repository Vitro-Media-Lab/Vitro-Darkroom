package com.vitromedialab.dtdarkroom.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import com.vitromedialab.dtdarkroom.engine.NormRect
import com.vitromedialab.dtdarkroom.engine.ParamValues
import com.vitromedialab.dtdarkroom.engine.float
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlin.math.abs
import kotlin.math.min

/**
 * crop params (cx, cy = left, top; cw, ch = right, bottom; normalized, in the image before crop)
 * plus the aspect lock (w/h in pixels; 0 = free) and where a finished drag goes.
 */
class CropBinding(params: ParamValues?, val ratio: Float, val onCommit: (NormRect) -> Unit) {
    val rect = NormRect(params?.float("cx", 0f) ?: 0f, params?.float("cy", 0f) ?: 0f,
        params?.float("cw", 1f) ?: 1f, params?.float("ch", 1f) ?: 1f)
}

/** Largest rect of pixel aspect [ratio] around [c] inside the image ([imageAspect] = W/H), normalized. */
fun fitRatio(c: Offset, ratio: Float, imageAspect: Float): NormRect {
    if (ratio <= 0f) return NormRect(0f, 0f, 1f, 1f)
    // normalized width / height for that pixel ratio
    val nr = ratio / imageAspect
    var w = 1f; var h = w / nr
    if (h > 1f) { h = 1f; w = nr }
    val l = (c.x - w / 2f).coerceIn(0f, 1f - w); val t = (c.y - h / 2f).coerceIn(0f, 1f - h)
    return NormRect(l, t, l + w, t + h)
}

/**
 * The crop frame over the fitted (uncropped) image [fit]: outside darkened, rule of thirds, corner
 * handles. Drag a corner or an edge to resize (corners keep the aspect when locked; edges only
 * when free), drag inside to move. The result is committed when the finger lifts.
 */
@Composable
fun CropOverlay(binding: CropBinding, fit: Rect, imageAspect: Float) {
    var rect by remember(binding.rect) { mutableStateOf(binding.rect) }
    val b by rememberUpdatedState(binding)
    val touch = with(LocalDensity.current) { 28f * density }
    val minN = 0.05f

    fun toScreen(r: NormRect) = Rect(fit.left + r.left * fit.width, fit.top + r.top * fit.height,
        fit.left + r.right * fit.width, fit.top + r.bottom * fit.height)

    Canvas(Modifier.fillMaxSize().pointerInput(fit, imageAspect) {
        var mode = 0  // bit 1 left, 2 top, 4 right, 8 bottom; 16 move
        detectDragGestures(
            onDragStart = { p ->
                val s = toScreen(rect)
                val nl = abs(p.x - s.left) < touch; val nr = abs(p.x - s.right) < touch
                val nt = abs(p.y - s.top) < touch; val nb = abs(p.y - s.bottom) < touch
                val inX = p.x > s.left - touch && p.x < s.right + touch
                val inY = p.y > s.top - touch && p.y < s.bottom + touch
                mode = (if (nl && inY) 1 else 0) or (if (nt && inX) 2 else 0) or
                    (if (nr && inY && !nl) 4 else 0) or (if (nb && inX && !nt) 8 else 0)
                val corner = (mode and 5 != 0) && (mode and 10 != 0)
                if (b.ratio > 0f && mode != 0 && !corner) mode = 0     // locked aspect: corners only
                if (mode == 0 && s.contains(p)) mode = 16
            },
            onDragEnd = { if (mode != 0) b.onCommit(rect); mode = 0 },
            onDragCancel = { rect = b.rect; mode = 0 },
        ) { change, d ->
            if (mode == 0) return@detectDragGestures
            change.consume()
            val dx = d.x / fit.width; val dy = d.y / fit.height
            var (l, t, r, btm) = listOf(rect.left, rect.top, rect.right, rect.bottom)
            if (mode == 16) {
                val w = r - l; val h = btm - t
                l = (l + dx).coerceIn(0f, 1f - w); t = (t + dy).coerceIn(0f, 1f - h); r = l + w; btm = t + h
            } else {
                if (mode and 1 != 0) l = (l + dx).coerceIn(0f, r - minN)
                if (mode and 4 != 0) r = (r + dx).coerceIn(l + minN, 1f)
                if (mode and 2 != 0) t = (t + dy).coerceIn(0f, btm - minN)
                if (mode and 8 != 0) btm = (btm + dy).coerceIn(t + minN, 1f)
                if (b.ratio > 0f) {
                    // keep the pixel aspect: height follows width, anchored at the opposite corner
                    val nr = b.ratio / imageAspect
                    var w = r - l; var h = w / nr
                    val maxH = if (mode and 2 != 0) btm else 1f - t
                    if (h > maxH) { h = maxH; w = h * nr }
                    val maxW = if (mode and 1 != 0) r else 1f - l
                    if (w > maxW) { w = maxW; h = w / nr }
                    if (mode and 1 != 0) l = r - w else r = l + w
                    if (mode and 2 != 0) t = btm - h else btm = t + h
                }
            }
            rect = NormRect(l, t, r, btm)
        }
    }) {
        val s = toScreen(rect)
        val shade = Color.Black.copy(alpha = 0.55f)
        drawRect(shade, Offset(fit.left, fit.top), Size(fit.width, s.top - fit.top))
        drawRect(shade, Offset(fit.left, s.bottom), Size(fit.width, fit.bottom - s.bottom))
        drawRect(shade, Offset(fit.left, s.top), Size(s.left - fit.left, s.height))
        drawRect(shade, Offset(s.right, s.top), Size(fit.right - s.right, s.height))
        val line = Dt.text.copy(alpha = 0.9f)
        drawRect(line, s.topLeft, s.size, style = Stroke(1.5f * density))
        for (i in 1..2) {
            val x = s.left + s.width * i / 3f; val y = s.top + s.height * i / 3f
            drawLine(line.copy(alpha = 0.35f), Offset(x, s.top), Offset(x, s.bottom), 1f)
            drawLine(line.copy(alpha = 0.35f), Offset(s.left, y), Offset(s.right, y), 1f)
        }
        val k = min(18f * density, min(s.width, s.height) / 3f)
        val w = 3f * density
        for ((cx, cy, sx, sy) in listOf(
            listOf(s.left, s.top, 1f, 1f), listOf(s.right, s.top, -1f, 1f),
            listOf(s.left, s.bottom, 1f, -1f), listOf(s.right, s.bottom, -1f, -1f))) {
            drawLine(line, Offset(cx, cy), Offset(cx + sx * k, cy), w)
            drawLine(line, Offset(cx, cy), Offset(cx, cy + sy * k), w)
        }
    }
}
