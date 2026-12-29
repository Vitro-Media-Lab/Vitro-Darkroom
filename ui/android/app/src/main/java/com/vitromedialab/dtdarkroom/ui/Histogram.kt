package com.vitromedialab.dtdarkroom.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp
import com.vitromedialab.dtdarkroom.ui.theme.Dt

/** 256 bins per channel of the picture as displayed (8 bit, display colour space). */
class Histogram(val r: IntArray, val g: IntArray, val b: IntArray) {
    /**
     * Height reference. Not the tallest bin: one narrow spike (a black background, a blown sky)
     * would flatten everything else, so it is the 97th percentile of the occupied bins plus a
     * quarter, and taller bins are cut off at the top. The two ends of the scale are left out,
     * clipped shadows and highlights pile up there (the panel marks those separately).
     */
    val peak: Float = run {
        val v = ArrayList<Int>(762)
        for (c in arrayOf(r, g, b)) for (i in 1..254) if (c[i] > 0) v.add(c[i])
        if (v.isEmpty()) 1f else { v.sort(); (v[((v.size - 1) * 0.97f).toInt()] * 1.25f).coerceAtLeast(1f) }
    }

    companion object {
        /** [pixels]: ARGB ints. Fully transparent pixels are not counted. */
        fun of(pixels: IntArray, count: Int = pixels.size): Histogram {
            val r = IntArray(256); val g = IntArray(256); val b = IntArray(256)
            for (i in 0 until count) {
                val p = pixels[i]
                if (p ushr 24 == 0) continue
                r[(p shr 16) and 0xff]++; g[(p shr 8) and 0xff]++; b[p and 0xff]++
            }
            return Histogram(r, g, b)
        }

        /** null when the bitmap cannot be read (recycled, hardware backed). */
        fun of(bmp: Bitmap): Histogram? = runCatching {
            if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
            val src = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            val px = IntArray(src.width * src.height)
            src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
            of(px)
        }.getOrNull()
    }
}

/** The three channels drawn over each other; where they overlap the colours add up (to gray). */
@Composable
fun HistogramPanel(h: Histogram?, modifier: Modifier = Modifier) {
    Box(modifier.size(184.dp, 104.dp).clip(RoundedCornerShape(10.dp)).background(Dt.scrim).padding(6.dp)) {
        if (h == null) return@Box
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width; val ht = size.height
            // thirds of the scale
            for (i in 1..2) drawLine(Color(0x33FFFFFF), Offset(w * i / 3f, 0f), Offset(w * i / 3f, ht), 1f)
            val peak = h.peak
            fun channel(bins: IntArray, color: Color) {
                val p = Path()
                p.moveTo(0f, ht)
                for (i in 0..255) {
                    val v = (bins[i] / peak).coerceIn(0f, 1f)
                    p.lineTo(w * i / 255f, ht - v * ht)
                }
                p.lineTo(w, ht); p.close()
                drawPath(p, color, blendMode = BlendMode.Plus)
            }
            channel(h.r, Color(0xB0E04040)); channel(h.g, Color(0xB040C040)); channel(h.b, Color(0xB04060E8))
            // clipped ends: a bar at the edge, when more values sit there than the height reference
            fun edge(bin: Int, x: Float) {
                val n = maxOf(h.r[bin], h.g[bin], h.b[bin])
                if (n > peak) drawRect(Color(0xFFFFFFFF), Offset(x, 0f), Size(2f, ht))
            }
            edge(0, 0f); edge(255, w - 2f)
        }
    }
}

/** The little glyph on the button. */
@Composable
fun HistogramGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(16.dp, 12.dp)) {
        val bars = floatArrayOf(0.35f, 0.7f, 1f, 0.55f, 0.25f)
        val bw = size.width / bars.size
        bars.forEachIndexed { i, v ->
            drawRect(color, Offset(i * bw + bw * 0.15f, size.height * (1f - v)), Size(bw * 0.7f, size.height * v))
        }
    }
}
