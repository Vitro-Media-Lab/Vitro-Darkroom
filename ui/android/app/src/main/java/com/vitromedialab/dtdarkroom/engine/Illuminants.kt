package com.vitromedialab.dtdarkroom.engine

import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Color calibration's illuminant math, ported from darktable (src/common/illuminants.h,
 * src/common/colorspaces_inline_conversions.h, src/iop/channelmixerrgb.c) so the app's controls
 * behave like darkroom's:
 *  - the custom illuminant is stored as CIE xy, but shown as hue (0..360 deg) and chroma (%) in
 *    CIE Luv/LCh at L = 100 relative to D50, exactly as darktable's "hue" and "chroma" sliders;
 *  - changing the illuminant type, temperature or F/LED source commits x, y and the temperature
 *    the way darktable's gui_changed() does, so switching to "custom" starts from the illuminant
 *    that was in use instead of stale values.
 */
object Illuminants {
    // dt_illuminant_t
    const val PIPE = 0; const val A = 1; const val D = 2; const val E = 3; const val F = 4; const val LED = 5
    const val BB = 6; const val CUSTOM = 7; const val CAMERA = 10; const val FROM_WB = 11

    const val HUE_MAX = 360f      // ILLUM_X_MAX
    const val CHROMA_MAX = 300f   // ILLUM_Y_MAX (hard max; soft range 0..100 like darktable)

    private const val D50X = 0.34567f
    private const val D50Y = 0.35850f
    private const val D50U = 0.20915914598542354f
    private const val D50V = 0.488075320769787f

    private val fluorescent = arrayOf(
        floatArrayOf(0.31310f, 0.33727f), floatArrayOf(0.37208f, 0.37529f), floatArrayOf(0.40910f, 0.39430f),
        floatArrayOf(0.44018f, 0.40329f), floatArrayOf(0.31379f, 0.34531f), floatArrayOf(0.37790f, 0.38835f),
        floatArrayOf(0.31292f, 0.32933f), floatArrayOf(0.34588f, 0.35875f), floatArrayOf(0.37417f, 0.37281f),
        floatArrayOf(0.34609f, 0.35986f), floatArrayOf(0.38052f, 0.37713f), floatArrayOf(0.43695f, 0.40441f))
    private val led = arrayOf(
        floatArrayOf(0.4560f, 0.4078f), floatArrayOf(0.4357f, 0.4012f), floatArrayOf(0.3756f, 0.3723f),
        floatArrayOf(0.3422f, 0.3502f), floatArrayOf(0.3118f, 0.3236f), floatArrayOf(0.4474f, 0.4066f),
        floatArrayOf(0.4557f, 0.4211f), floatArrayOf(0.4560f, 0.4548f), floatArrayOf(0.3781f, 0.3775f))

    data class HueChroma(val hueDeg: Float, val chroma: Float)

    /** dt_xyY_to_Lch with Y = 1: chroma and hue (degrees, 0..360) */
    fun xyToHueChroma(x: Float, y: Float): HueChroma {
        val den = -2f * x + 12f * y + 3f
        val u = 4f * x / den
        val v = 9f * y / den
        val l = 100f // Y = 1 -> L = 116 - 16
        val uu = 13f * l * (u - D50U)
        val vv = 13f * l * (v - D50V)
        var h = atan2(vv, uu)
        if (h < 0f) h += (2.0 * Math.PI).toFloat()
        return HueChroma(Math.toDegrees(h.toDouble()).toFloat(), hypot(vv, uu))
    }

    /** dt_Lch_to_xyY with L = 100 */
    fun hueChromaToXy(hueDeg: Float, chroma: Float): Pair<Float, Float> {
        val h = Math.toRadians(hueDeg.toDouble()).toFloat()
        val l = 100f
        val uu = chroma * cos(h)
        val vv = chroma * sin(h)
        val u = uu / (l * 13f) + D50U
        val v = vv / (l * 13f) + D50V
        val den = 6f * u - 16f * v + 12f
        return Pair(9f * u / den, 4f * v / den)
    }

    fun daylightXy(t: Float): Pair<Float, Float> {
        var x = 0f
        if (t in 4000f..7000f) x = ((-4.6070e9f / t + 2.9678e6f) / t + 0.09911e3f) / t + 0.244063f
        else if (t > 7000f && t <= 25000f) x = ((-2.0064e9f / t + 1.9018e6f) / t + 0.24748e3f) / t + 0.237040f
        val y = (-3f * x + 2.87f) * x - 0.275f
        return Pair(x, y)
    }

    fun blackbodyXy(t: Float): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        if (t in 1667f..4000f) x = ((-0.2661239e9f / t - 0.2343589e6f) / t + 0.8776956e3f) / t + 0.179910f
        else if (t > 4000f && t <= 25000f) x = ((-3.0258469e9f / t + 2.1070379e6f) / t + 0.2226347e3f) / t + 0.240390f
        if (t in 1667f..2222f) y = ((-1.1063814f * x - 1.34811020f) * x + 2.18555832f) * x - 0.20219683f
        else if (t > 2222f && t <= 4000f) y = ((-0.9549476f * x - 1.37418593f) * x + 2.09137015f) * x - 0.16748867f
        else if (t > 4000f && t <= 25000f) y = ((3.0817580f * x - 5.87338670f) * x + 3.75112997f) * x - 0.37001483f
        return Pair(x, y)
    }

    /** illuminant_to_xy for the types the app can compute itself; null for custom, camera, from WB */
    fun illuminantXy(type: Int, t: Float, fluo: Int, iled: Int): Pair<Float, Float>? = when (type) {
        PIPE -> Pair(D50X, D50Y)
        E -> Pair(1f / 3f, 1f / 3f)
        A -> Pair(0.44757f, 0.40745f)
        F -> fluorescent.getOrNull(fluo)?.let { Pair(it[0], it[1]) }
        LED -> led.getOrNull(iled)?.let { Pair(it[0], it[1]) }
        D -> daylightXy(t).takeIf { it.first != 0f && it.second != 0f }
            ?: blackbodyXy(t).takeIf { it.first != 0f && it.second != 0f }
        BB -> blackbodyXy(t).takeIf { it.first != 0f && it.second != 0f }
        else -> null
    }

    private fun xyToCctMcCamy(x: Float, y: Float): Float {
        val n = (x - 0.3366f) / (y - 0.1735f)
        return -949.86315f + 6253.80338f * exp(-n / 0.92159f) + 28.70599f * exp(-n / 0.20039f) +
            0.00004f * exp(-n / 0.07125f)
    }

    private fun cctReverseLookup(x: Float, y: Float): Float {
        val tMin = 1667f; val tMax = 25000f
        val samples = 1 shl 16
        var best = Float.MAX_VALUE
        var bestT = 0f
        for (i in 0 until samples) {
            val step = (i.toFloat() / (samples - 1)).pow(4f)
            val t = tMin + step * (tMax - tMin)
            val (xb, yb) = if (t >= 4000f) daylightXy(t) else blackbodyXy(t)
            val r = hypot(xb - x, yb - y)
            if (r < best) { best = r; bestT = t }
        }
        return bestT
    }

    /** the temperature darktable commits for an x, y (_check_if_close_to_daylight) */
    fun xyToCct(x: Float, y: Float): Float {
        var t = xyToCctMcCamy(x, y)
        if (t < 3000f && t > 1667f) t = cctReverseLookup(x, y)
        return t
    }

    /** illuminant_xy_to_RGB: an sRGB preview of an illuminant, normalized to its max channel (0..1) */
    fun xyToPreviewRgb(x: Float, y: Float): FloatArray {
        val xx = x / y; val yy = 1f; val zz = (1f - x - y) / y
        val r = xx * 3.1338561f + yy * -1.6168667f + zz * -0.4906146f
        val g = xx * -0.9787684f + yy * 1.9161415f + zz * 0.0334540f
        val b = xx * 0.0719453f + yy * -0.2289914f + zz * 1.4052427f
        val m = max(r, max(g, b)).takeIf { it > 0f } ?: 1f
        return floatArrayOf(max(r / m, 0f), max(g / m, 0f), max(b / m, 0f))
    }

    /** display-encode a linear 0..1 channel (sRGB transfer) for the slider gradients */
    fun encode(c: Float): Float = if (c <= 0.0031308f) 12.92f * c else 1.055f * c.pow(1f / 2.4f) - 0.055f

    /**
     * darktable's gui_changed() synchronization for color calibration, applied to an edit:
     * when the illuminant type, temperature or F/LED source changes, commit x and y for the
     * types that define them indirectly, and commit the closest temperature for the types
     * that don't define one. Returns the extra params to send with the edit.
     */
    fun syncEdit(current: ParamValues, edit: Map<String, ParamValue>,
                 cameraXy: Pair<Float, Float>? = null): Map<String, ParamValue> {
        if (edit.keys.none { it == "illuminant" || it == "temperature" || it == "illum_fluo" || it == "illum_led" })
            return edit
        fun f(name: String, def: Float) = (edit[name] as? ParamValue.F)?.v ?: current.float(name, def)
        fun e(name: String, def: Int) = (edit[name] as? ParamValue.E)?.v ?: current.enumValue(name, def)
        val type = e("illuminant", D)
        var t = f("temperature", 5003f)
        var x = current.float("x", D50X)
        var y = current.float("y", D50Y)
        val out = edit.toMutableMap()
        // leaving "as shot in camera" / "from white balance": start from the camera's illuminant
        // (darktable re-reads it from the raw; the module's defaults for this image hold it)
        val prev = current.enumValue("illuminant", type)
        if ((prev == CAMERA || prev == FROM_WB) && type != prev && cameraXy != null) {
            x = cameraXy.first; y = cameraXy.second
            out["x"] = ParamValue.F(x); out["y"] = ParamValue.F(y)
            if ("temperature" !in edit) { t = xyToCct(x, y); out["temperature"] = ParamValue.F(t) }
        }
        if (type != CUSTOM && type != CAMERA && type != FROM_WB) {
            illuminantXy(type, t, e("illum_fluo", 0), e("illum_led", 0))?.let { (nx, ny) ->
                x = nx; y = ny
                out["x"] = ParamValue.F(nx); out["y"] = ParamValue.F(ny)
            }
        }
        if (type != D && type != BB && type != CAMERA && type != FROM_WB && "temperature" !in edit) {
            out["temperature"] = ParamValue.F(xyToCct(x, y))
        }
        return out
    }
}
