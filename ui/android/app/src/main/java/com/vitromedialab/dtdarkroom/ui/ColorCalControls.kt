package com.vitromedialab.dtdarkroom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.engine.HistoryMerge
import com.vitromedialab.dtdarkroom.engine.Illuminants
import com.vitromedialab.dtdarkroom.engine.ParamValue
import com.vitromedialab.dtdarkroom.engine.ParamValues
import com.vitromedialab.dtdarkroom.engine.float
import com.vitromedialab.dtdarkroom.ui.theme.Dt

private fun previewColor(x: Float, y: Float): Color {
    val rgb = Illuminants.xyToPreviewRgb(x, y)
    return Color(Illuminants.encode(rgb[0]), Illuminants.encode(rgb[1]), Illuminants.encode(rgb[2]))
}

/**
 * Color calibration's custom illuminant, as darkroom shows it: hue and chroma sliders (CIE LCh,
 * relative to D50) with color stops, the illuminant's color and its approximate temperature.
 * The module stores x, y; this converts both ways and commits x, y and the temperature together.
 */
@Composable
fun CustomIlluminantControls(op: String, values: ParamValues, vm: DarkroomViewModel, enabled: Boolean = true) {
    val x = values.float("x", 0.34567f)
    val y = values.float("y", 0.35850f)
    val hc = Illuminants.xyToHueChroma(x, y)
    // with no chroma there is no hue: keep the slider where it was (darktable does the same)
    var lastHue by remember(op) { mutableFloatStateOf(hc.hueDeg) }
    if (hc.chroma > 0.05f) lastHue = hc.hueDeg
    val hue = lastHue
    val chroma = hc.chroma

    fun commit(h: Float, c: Float) {
        val (nx, ny) = Illuminants.hueChromaToXy(h, c)
        vm.setParams(op, mapOf("x" to ParamValue.F(nx), "y" to ParamValue.F(ny),
            "temperature" to ParamValue.F(Illuminants.xyToCct(nx, ny))), HistoryMerge.MERGE_WITH_TOP)
    }

    val hueStops = remember {
        (0..24).map { i ->
            val (sx, sy) = Illuminants.hueChromaToXy(i / 24f * Illuminants.HUE_MAX, 50f)
            previewColor(sx, sy)
        }
    }
    val chromaStops = remember(hue) {
        (0..16).map { i ->
            val (sx, sy) = Illuminants.hueChromaToXy(hue, i / 16f * 100f)
            previewColor(sx, sy)
        }
    }

    ParamSlider("hue", hue, 0f, 0f, Illuminants.HUE_MAX, 0f, Illuminants.HUE_MAX,
        digits = 1, unit = "°", enabled = enabled, gradient = hueStops) { lastHue = it; commit(it, chroma) }
    ParamSlider("chroma", chroma, 0f, 0f, Illuminants.CHROMA_MAX, 0f, 100f,
        digits = 1, unit = "%", enabled = enabled, gradient = chromaStops) { commit(hue, it) }

    val cct = Illuminants.xyToCct(x, y)
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(18.dp).clip(RoundedCornerShape(3.dp)).background(previewColor(x, y)))
        Spacer(Modifier.width(10.dp))
        Text("CCT ≈ ${"%.0f".format(cct)} K   ·   x ${"%.4f".format(x)}  y ${"%.4f".format(y)}",
            color = Dt.textDim, fontSize = 13.sp)
    }
}
