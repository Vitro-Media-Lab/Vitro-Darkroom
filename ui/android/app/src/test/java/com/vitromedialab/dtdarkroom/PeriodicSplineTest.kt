package com.vitromedialab.dtdarkroom

import androidx.compose.ui.geometry.Offset
import com.vitromedialab.dtdarkroom.ui.periodicSlopes
import com.vitromedialab.dtdarkroom.ui.samplePeriodic
import org.junit.Assert.assertEquals
import org.junit.Test

/** The color zones graph against darktable's own periodic splines (interpolate_val_V2_periodic). */
class PeriodicSplineTest {
    private class R(val set: Int, val type: Int, val y: FloatArray)
    private val sets = listOf(
        listOf(Offset(0.25f, 0.7f), Offset(0.75f, 0.3f)),
        listOf(Offset(0.1f, 0.5f), Offset(0.3f, 0.8f), Offset(0.55f, 0.2f), Offset(0.9f, 0.6f)),
        listOf(Offset(0.0f, 0.5f), Offset(0.2f, 0.9f), Offset(0.5f, 0.5f), Offset(0.8f, 0.1f)),
    )
    private val xs = floatArrayOf(0.0f, 0.05f, 0.2f, 0.4f, 0.6f, 0.85f, 0.97f)
    private val ref = listOf(
        R(0, 0, floatArrayOf(0.50000f, 0.55920f, 0.68880f, 0.61360f, 0.38640f, 0.34160f, 0.46417f)),
        R(0, 1, floatArrayOf(0.50000f, 0.55920f, 0.68880f, 0.61360f, 0.38640f, 0.34160f, 0.46417f)),
        R(1, 0, floatArrayOf(0.53393f, 0.49493f, 0.67633f, 0.61113f, 0.17222f, 0.56452f, 0.56350f)),
        R(1, 1, floatArrayOf(0.55114f, 0.50668f, 0.67917f, 0.57280f, 0.20657f, 0.55576f, 0.57999f)),
        R(2, 0, floatArrayOf(0.50000f, 0.63125f, 0.90000f, 0.72222f, 0.27778f, 0.15625f, 0.42045f)),
        R(2, 1, floatArrayOf(0.50000f, 0.61875f, 0.90000f, 0.66296f, 0.33704f, 0.14375f, 0.43235f)),
    )

    @Test
    fun cubicAndCatmullRomMatchDarktable() {
        for (r in ref) {
            val pts = sets[r.set]
            val m = periodicSlopes(pts, r.type)
            for ((i, x) in xs.withIndex())
                assertEquals("set ${r.set} type ${r.type} x $x", r.y[i], samplePeriodic(pts, m, x), 2e-4f)
        }
    }

    @Test
    fun everyTypeIsAClosedLoopThroughItsNodes() {
        for (pts in sets) for (type in 0..2) {
            val m = periodicSlopes(pts, type)
            for (p in pts) assertEquals(p.y, samplePeriodic(pts, m, p.x), 1e-4f)
            assertEquals(samplePeriodic(pts, m, 0f), samplePeriodic(pts, m, 0.99999f), 2e-3f)
            // monotone: never outside the range of the nodes
            if (type == 2) for (k in 0..200) {
                val y = samplePeriodic(pts, m, k / 200f)
                assert(y >= pts.minOf { it.y } - 1e-4f && y <= pts.maxOf { it.y } + 1e-4f) { "overshoot $y" }
            }
        }
    }
}
