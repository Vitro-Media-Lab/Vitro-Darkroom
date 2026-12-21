package com.vitromedialab.dtdarkroom.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class IlluminantsTest {
    @Test fun d50HasNoChroma() {
        val hc = Illuminants.xyToHueChroma(0.34567f, 0.35850f)
        assertTrue("chroma ${hc.chroma}", hc.chroma < 0.01f)
    }

    @Test fun hueChromaRoundTrip() {
        for ((x, y) in listOf(0.3127f to 0.3290f, 0.44757f to 0.40745f, 0.3330f to 0.3953f, 0.28f to 0.29f)) {
            val hc = Illuminants.xyToHueChroma(x, y)
            val (rx, ry) = Illuminants.hueChromaToXy(hc.hueDeg, hc.chroma)
            assertEquals(x, rx, 1e-5f); assertEquals(y, ry, 1e-5f)
            assertTrue(hc.hueDeg in 0f..360f)
        }
    }

    @Test fun cctOfStandardIlluminants() {
        assertTrue(abs(Illuminants.xyToCct(0.3127f, 0.3290f) - 6504f) < 60f)    // D65
        assertTrue(abs(Illuminants.xyToCct(0.44757f, 0.40745f) - 2856f) < 60f)  // A (reverse lookup path)
        val (dx, dy) = Illuminants.daylightXy(5000f)
        assertTrue(abs(Illuminants.xyToCct(dx, dy) - 5000f) < 60f)
    }

    @Test fun switchingTypeCommitsXyAndTemperature() {
        val cur: ParamValues = mapOf("illuminant" to ParamValue.E(Illuminants.CUSTOM),
            "x" to ParamValue.F(0.333f), "y" to ParamValue.F(0.3953f), "temperature" to ParamValue.F(5000f))
        // to daylight at the current temperature: x, y follow the daylight locus
        val d = Illuminants.syncEdit(cur, mapOf("illuminant" to ParamValue.E(Illuminants.D)))
        val (dx, dy) = Illuminants.daylightXy(5000f)
        assertEquals(dx, (d["x"] as ParamValue.F).v, 1e-6f); assertEquals(dy, (d["y"] as ParamValue.F).v, 1e-6f)
        // to A: x, y of A, temperature committed from them
        val a = Illuminants.syncEdit(cur, mapOf("illuminant" to ParamValue.E(Illuminants.A)))
        assertEquals(0.44757f, (a["x"] as ParamValue.F).v, 1e-6f)
        assertTrue(abs((a["temperature"] as ParamValue.F).v - 2856f) < 60f)
        // to custom: x, y kept, temperature from them
        val c = Illuminants.syncEdit(cur, mapOf("illuminant" to ParamValue.E(Illuminants.CUSTOM)))
        assertTrue("x" !in c && "y" !in c && "temperature" in c)
        // unrelated edits pass through untouched
        assertEquals(mapOf("gamut" to ParamValue.F(1f)), Illuminants.syncEdit(cur, mapOf("gamut" to ParamValue.F(1f))))
    }
}

class IlluminantsCameraTest {
    @Test fun leavingCameraStartsFromCameraIlluminant() {
        val cur: ParamValues = mapOf("illuminant" to ParamValue.E(Illuminants.FROM_WB),
            "x" to ParamValue.F(0.333f), "y" to ParamValue.F(0.3953f), "temperature" to ParamValue.F(5000f))
        val cam = 0.42505f to 0.42401f
        val c = Illuminants.syncEdit(cur, mapOf("illuminant" to ParamValue.E(Illuminants.CUSTOM)), cam)
        assertEquals(cam.first, (c["x"] as ParamValue.F).v, 1e-6f)
        assertTrue(kotlin.math.abs((c["temperature"] as ParamValue.F).v - 3318f) < 80f)
        val d = Illuminants.syncEdit(cur, mapOf("illuminant" to ParamValue.E(Illuminants.D)), cam)
        assertTrue(kotlin.math.abs((d["temperature"] as ParamValue.F).v - 3318f) < 80f)
    }
}
