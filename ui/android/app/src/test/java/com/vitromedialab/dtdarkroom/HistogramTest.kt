package com.vitromedialab.dtdarkroom

import com.vitromedialab.dtdarkroom.ui.Histogram
import org.junit.Assert.assertEquals
import org.junit.Test

class HistogramTest {
    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    @Test fun countsEachChannel() {
        val h = Histogram.of(intArrayOf(argb(255, 10, 20, 30), argb(255, 10, 21, 30), argb(255, 0, 255, 128)))
        assertEquals(2, h.r[10]); assertEquals(1, h.r[0])
        assertEquals(1, h.g[20]); assertEquals(1, h.g[21]); assertEquals(1, h.g[255])
        assertEquals(2, h.b[30]); assertEquals(1, h.b[128])
        assertEquals(3, h.r.sum()); assertEquals(3, h.g.sum()); assertEquals(3, h.b.sum())
    }

    @Test fun transparentPixelsAreSkipped() {
        val h = Histogram.of(intArrayOf(argb(0, 9, 9, 9), argb(255, 9, 9, 9)))
        assertEquals(1, h.r[9])
    }

    @Test fun peakIgnoresClippedEnds() {
        val px = IntArray(1000) { argb(255, 255, 0, 0) } + IntArray(7) { argb(255, 100, 100, 100) }
        val h = Histogram.of(px)
        assertEquals(8.75f, h.peak, 0.001f)
        assertEquals(1000, h.r[255])
    }

    @Test fun oneSpikeDoesNotSetTheScale() {
        // 200 occupied bins at 100, one spike of 100000 at bin 3
        val px = ArrayList<Int>()
        for (v in 20 until 220) repeat(100) { px.add(argb(255, v, v, v)) }
        repeat(100000) { px.add(argb(255, 3, 3, 3)) }
        val h = Histogram.of(px.toIntArray())
        assertEquals(125f, h.peak, 0.001f)
    }

    @Test fun emptyHasPeakOne() { assertEquals(1f, Histogram.of(IntArray(0)).peak, 0f) }
}
