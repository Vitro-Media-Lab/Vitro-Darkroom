package com.vitromedialab.dtdarkroom.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.engine.HistoryMerge
import com.vitromedialab.dtdarkroom.engine.ParamValue
import com.vitromedialab.dtdarkroom.engine.ParamValues
import com.vitromedialab.dtdarkroom.engine.enumValue
import com.vitromedialab.dtdarkroom.engine.float
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlin.math.abs
import kotlin.math.hypot

/*
 * Curve and levels editors for rgbcurve, colorzones and rgblevels. Nodes live in the params as
 * one field per element (patch 0013): "<arr>[c][i].x/.y" with "curve_num_nodes[c]" and
 * "curve_type[c]"; levels as "levels[c][0..2]". Edits are written back with those exact names
 * (setParams -> dte_set_params_json); x stays sorted, 2..20 nodes, values clamped to 0..1.
 */

private const val MAX_NODES = 20
private const val MIN_NODES = 2
private val CURVE_TYPES = listOf(0 to "cubic spline", 1 to "catmull-rom", 2 to "monotonic")

private fun ParamValues.int(k: String) = (this[k] as? ParamValue.I)?.v ?: float(k).toInt()

private fun readNodes(v: ParamValues, arr: String, c: Int): List<Offset> =
    (0 until v.int("curve_num_nodes[$c]").coerceIn(0, MAX_NODES)).map { i ->
        Offset(v.float("$arr[$c][$i].x"), v.float("$arr[$c][$i].y"))
    }

private fun writeNodes(arr: String, c: Int, pts: List<Offset>): Map<String, ParamValue> = buildMap {
    put("curve_num_nodes[$c]", ParamValue.I(pts.size))
    pts.forEachIndexed { i, p ->
        put("$arr[$c][$i].x", ParamValue.F(p.x.coerceIn(0f, 1f)))
        put("$arr[$c][$i].y", ParamValue.F(p.y.coerceIn(0f, 1f)))
    }
}

@Composable
fun RgbCurvePanel(values: ParamValues, vm: DarkroomViewModel) {
    val linked = values.enumValue("curve_autoscale", 0) == 0
    var ch by rememberSaveable { mutableIntStateOf(0) }
    val c = if (linked) 0 else ch
    if (!linked) Row(Modifier.padding(top = 6.dp)) {
        listOf("red", "green", "blue").forEachIndexed { i, t -> Chip(t, ch == i) { ch = i } }
    }
    CurveTypeRow(values, c) { vm.setParam("rgbcurve", "curve_type[$c]", ParamValue.I(it), HistoryMerge.NEW_ITEM) }
    key(c) {
        CurveEditor(readNodes(values, "curve_nodes", c), neutral = null, xLabel = if (linked) "RGB" else listOf("red", "green", "blue")[c],
            type = values.int("curve_type[$c]")) { pts, _ ->
            vm.setParams("rgbcurve", writeNodes("curve_nodes", c, pts), HistoryMerge.MERGE_WITH_TOP)
        }
    }
    Hint()
}

@Composable
fun ColorZonesPanel(values: ParamValues, vm: DarkroomViewModel) {
    var ch by rememberSaveable { mutableIntStateOf(0) }
    val selectIdx = values.enumValue("channel", 2).coerceIn(0, 2)
    val selectBy = listOf("lightness", "chroma", "hue")[selectIdx]
    Text("adjust", color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
    Row(Modifier.padding(top = 4.dp)) {
        listOf("lightness", "chroma", "hue").forEachIndexed { i, t -> Chip(t, ch == i) { ch = i } }
    }
    CurveTypeRow(values, ch) { vm.setParam("colorzones", "curve_type[$ch]", ParamValue.I(it), HistoryMerge.NEW_ITEM) }
    key(ch) {
        val bg = remember(selectIdx, ch) { colorZonesBackground(selectIdx, ch) }
        CurveEditor(readNodes(values, "curve", ch), neutral = 0.5f,
            xLabel = "across: $selectBy of the colors selected   ·   up / down: more or less ${listOf("lightness", "chroma", "hue shift")[ch]}",
            type = values.int("curve_type[$ch]"), background = bg,
            // selected by hue: the curve is a closed loop, as on desktop (current spline version only)
            periodic = selectIdx == 2 && (values["splines_version"] as? ParamValue.I)?.v != 0) { pts, _ ->
            vm.setParams("colorzones", writeNodes("curve", ch, pts), HistoryMerge.MERGE_WITH_TOP)
        }
    }
    Hint()
}

@Composable
private fun Hint() = Text("drag a node to move it, tap to add one, long-press a node to delete it",
    color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))

@Composable
private fun CurveTypeRow(values: ParamValues, c: Int, onPick: (Int) -> Unit) {
    val t = values.int("curve_type[$c]")
    Row(Modifier.padding(top = 6.dp)) { for ((v, l) in CURVE_TYPES) Chip(l, t == v) { onPick(v) } }
}

/**
 * The curve through sorted points as darktable draws it, flat beyond the end nodes, for the three
 * curve types (0 cubic spline, 1 Catmull-Rom, 2 monotone Hermite). Hermite segments with slopes
 * in real x units, so unevenly spaced nodes draw correctly.
 */
private fun slopes(pts: List<Offset>, type: Int, periodic: Boolean = false): FloatArray {
    val n = pts.size
    val m = FloatArray(n)
    if (n < 2) return m
    if (periodic) return periodicSlopes(pts, type)
    val dx = FloatArray(n - 1) { (pts[it + 1].x - pts[it].x).coerceAtLeast(1e-6f) }
    val sl = FloatArray(n - 1) { (pts[it + 1].y - pts[it].y) / dx[it] }
    when (type) {
        0 -> { // natural cubic spline: solve for the second derivatives, then slopes
            val y2 = FloatArray(n); val u = FloatArray(n)
            for (k in 1 until n - 1) {
                val sig = dx[k - 1] / (dx[k - 1] + dx[k])
                val pq = sig * y2[k - 1] + 2f
                y2[k] = (sig - 1f) / pq
                u[k] = (6f * (sl[k] - sl[k - 1]) / (dx[k - 1] + dx[k]) - sig * u[k - 1]) / pq
            }
            for (k in n - 2 downTo 1) y2[k] = y2[k] * y2[k + 1] + u[k]
            for (k in 0 until n - 1) m[k] = sl[k] - dx[k] * (2f * y2[k] + y2[k + 1]) / 6f
            m[n - 1] = sl[n - 2] + dx[n - 2] * (y2[n - 2] + 2f * y2[n - 1]) / 6f
        }
        2 -> { // monotone (Fritsch-Carlson): no overshoot between nodes
            m[0] = sl[0]; m[n - 1] = sl[n - 2]
            for (k in 1 until n - 1) m[k] = if (sl[k - 1] * sl[k] <= 0f) 0f else (sl[k - 1] + sl[k]) / 2f
            for (k in 0 until n - 1) {
                if (sl[k] == 0f) { m[k] = 0f; m[k + 1] = 0f; continue }
                val a = m[k] / sl[k]; val b = m[k + 1] / sl[k]
                val q = a * a + b * b
                if (q > 9f) { val t = 3f / kotlin.math.sqrt(q); m[k] = t * a * sl[k]; m[k + 1] = t * b * sl[k] }
            }
        }
        else -> { // Catmull-Rom
            m[0] = sl[0]; m[n - 1] = sl[n - 2]
            for (k in 1 until n - 1) m[k] = (pts[k + 1].y - pts[k - 1].y) / (pts[k + 1].x - pts[k - 1].x).coerceAtLeast(1e-6f)
        }
    }
    return m
}

/**
 * Slopes of darktable's periodic splines (common/splines.cpp, period 1): what color zones uses when
 * colors are selected by hue, where the right edge continues at the left edge.
 */
internal fun periodicSlopes(pts: List<Offset>, type: Int): FloatArray {
    val n = pts.size
    val m = FloatArray(n)
    // segment k runs from node k to node k + 1; the last one wraps to node 0
    val dx = FloatArray(n) { k -> (if (k < n - 1) pts[k + 1].x - pts[k].x else pts[0].x - pts[n - 1].x + 1f).coerceAtLeast(1e-6f) }
    val dy = FloatArray(n) { k -> if (k < n - 1) pts[k + 1].y - pts[k].y else pts[0].y - pts[n - 1].y }
    val sl = FloatArray(n) { dy[it] / dx[it] }
    when (type) {
        0 -> { // smooth cubic spline: second derivatives from the cyclic system, then slopes
            val a = Array(n) { DoubleArray(n) }
            val b = DoubleArray(n)
            for (i in 1 until n - 1) {
                a[i][i - 1] = dx[i - 1] / 6.0; a[i][i] = (dx[i - 1] + dx[i]) / 3.0; a[i][i + 1] = dx[i] / 6.0
                b[i] = (sl[i] - sl[i - 1]).toDouble()
            }
            a[0][0] = (dx[n - 1] + dx[0]) / 3.0
            a[n - 1][n - 1] = (dx[n - 2] + dx[n - 1]) / 3.0
            b[0] = (sl[0] - sl[n - 1]).toDouble()
            b[n - 1] = (sl[n - 1] - sl[n - 2]).toDouble()
            if (n > 2) {
                a[0][1] = dx[0] / 6.0; a[n - 1][n - 2] = dx[n - 2] / 6.0
                a[0][n - 1] = dx[n - 1] / 6.0; a[n - 1][0] = dx[n - 1] / 6.0
            } else {
                a[0][1] = (dx[0] + dx[1]) / 6.0; a[1][0] = a[0][1]
            }
            // Gauss elimination with pivoting (at most 20 nodes)
            for (c in 0 until n) {
                val pv = (c until n).maxByOrNull { abs(a[it][c]) } ?: c
                if (abs(a[pv][c]) < 1e-12) return m
                if (pv != c) { val t = a[pv]; a[pv] = a[c]; a[c] = t; val tb = b[pv]; b[pv] = b[c]; b[c] = tb }
                for (r in c + 1 until n) {
                    val f = a[r][c] / a[c][c]
                    if (f == 0.0) continue
                    for (k in c until n) a[r][k] -= f * a[c][k]
                    b[r] -= f * b[c]
                }
            }
            for (r in n - 1 downTo 0) {
                var v = b[r]
                for (k in r + 1 until n) v -= a[r][k] * b[k]
                b[r] = v / a[r][r]
            }
            var ci = 0.0
            for (i in 0 until n - 1) {
                ci = sl[i] - dx[i] / 6.0 * (b[i + 1] - b[i])
                m[i] = (-dx[i] * b[i] / 2.0 + ci).toFloat()
            }
            m[n - 1] = (dx[n - 2] * b[n - 1] / 2.0 + ci).toFloat()
        }
        2 -> { // monotone Hermite (darktable's variant): weighted harmonic mean of the two secants
            for (i in 0 until n) {
                val p = if (i == 0) n - 1 else i - 1
                val s1 = sl[p]; val s2 = sl[i]
                m[i] = if (s1 * s2 > 0f) {
                    val al = (dx[p] + 2f * dx[i]) / (3f * (dx[p] + dx[i]))
                    s1 * s2 / (al * s2 + (1f - al) * s1)
                } else 0f
            }
        }
        else -> { // Catmull-Rom: central differences around the circle
            for (i in 0 until n) {
                val p = if (i == 0) n - 1 else i - 1
                val q = if (i == n - 1) 0 else i + 1
                m[i] = (pts[q].y - pts[p].y) / (dx[p] + dx[i])
            }
        }
    }
    return m
}

internal fun samplePeriodic(pts: List<Offset>, m: FloatArray, x0: Float): Float {
    val n = pts.size
    if (n == 0) return 0.5f
    if (n == 1) return pts[0].y
    var x = x0 - kotlin.math.floor(x0)
    if (x < pts[0].x) x += 1f
    val i = pts.indexOfLast { it.x <= x }.coerceAtLeast(0)
    val j = if (i + 1 < n) i + 1 else 0
    val hx = (if (j > i) pts[j].x - pts[i].x else pts[j].x - (pts[i].x - 1f)).coerceAtLeast(1e-6f)
    val t = ((x - pts[i].x) / hx).coerceIn(0f, 1f)
    val t2 = t * t; val t3 = t2 * t
    return (2 * t3 - 3 * t2 + 1) * pts[i].y + (t3 - 2 * t2 + t) * hx * m[i] + (-2 * t3 + 3 * t2) * pts[j].y + (t3 - t2) * hx * m[j]
}

private fun sample(pts: List<Offset>, m: FloatArray, x: Float): Float {
    if (pts.isEmpty()) return x
    if (x <= pts.first().x || pts.size < 2) return pts.first().y
    if (x >= pts.last().x) return pts.last().y
    val i = pts.indexOfLast { it.x <= x }.coerceIn(0, pts.size - 2)
    val p1 = pts[i]; val p2 = pts[i + 1]
    val hx = (p2.x - p1.x).coerceAtLeast(1e-6f)
    val t = ((x - p1.x) / hx).coerceIn(0f, 1f)
    val t2 = t * t; val t3 = t2 * t
    return (2 * t3 - 3 * t2 + 1) * p1.y + (t3 - 2 * t2 + t) * hx * m[i] + (-2 * t3 + 3 * t2) * p2.y + (t3 - t2) * hx * m[i + 1]
}

/** CIE LCh (L 0..100, C, h as 0..1 of the circle) to a display color, as darktable's graphs use */
private fun lchColor(l: Float, c: Float, h: Float): Color {
    val ang = h * 2f * Math.PI.toFloat()
    val a = c * kotlin.math.cos(ang); val b = c * kotlin.math.sin(ang)
    val fy = (l + 16f) / 116f; val fx = fy + a / 500f; val fz = fy - b / 200f
    fun f(t: Float) = if (t > 6f / 29f) t * t * t else 3f * (6f / 29f) * (6f / 29f) * (t - 4f / 29f)
    val x = 0.9642f * f(fx); val y = f(fy); val z = 0.8249f * f(fz)
    val r = x * 3.1338561f + y * -1.6168667f + z * -0.4906146f
    val g = x * -0.9787684f + y * 1.9161415f + z * 0.0334540f
    val bl = x * 0.0719453f + y * -0.2289914f + z * 1.4052427f
    fun e(v: Float) = com.vitromedialab.dtdarkroom.engine.Illuminants.encode(v.coerceIn(0f, 1f)).coerceIn(0f, 1f)
    return Color(e(r), e(g), e(bl))
}

private const val BG_COLS = 48
private const val BG_ROWS = 12

/**
 * Color zones background, like darktable's: across, the colors being selected (by lightness,
 * chroma or hue, in LCh so the positions match what the module selects); up and down, what
 * raising or lowering the curve there does to them on this tab.
 */
private fun colorZonesBackground(selectBy: Int, tab: Int): List<Color> = List(BG_COLS * BG_ROWS) { k ->
    val x = (k % BG_COLS + 0.5f) / BG_COLS
    val yy = 0.5f - (k / BG_COLS + 0.5f) / BG_ROWS      // +0.5 at the top
    var l = 55f; var c = 50f; var h = 0.78f
    when (selectBy) { 0 -> l = 100f * x; 1 -> c = 100f * x; else -> h = x }
    when (tab) { 0 -> l = (l + 70f * yy).coerceIn(0f, 100f); 1 -> c *= (1f + 2f * yy).coerceAtLeast(0f); else -> h += yy }
    lchColor(l, c, h - kotlin.math.floor(h))
}

@Composable
private fun CurveEditor(points: List<Offset>, neutral: Float?, xLabel: String, type: Int = 1,
                        background: List<Color>? = null, periodic: Boolean = false, onChange: (List<Offset>, Boolean) -> Unit) {
    val st = remember { mutableStateOf(points.sortedBy { it.x }) }
    var dragging by remember { mutableStateOf(-1) }
    LaunchedEffect(points) { if (dragging < 0) st.value = points.sortedBy { it.x } }
    val change by rememberUpdatedState(onChange)
    val r = with(LocalDensity.current) { 26.dp.toPx() }
    fun nearest(p: Offset, size: Size): Int {
        val l = st.value
        val i = l.indices.minByOrNull { hypot(l[it].x * size.width - p.x, (1 - l[it].y) * size.height - p.y) } ?: return -1
        return if (hypot(l[i].x * size.width - p.x, (1 - l[i].y) * size.height - p.y) <= r) i else -1
    }
    Text(xLabel, color = Dt.textFaint, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
    Canvas(
        Modifier.fillMaxWidth().aspectRatio(1.3f).padding(vertical = 4.dp)
            .pointerInput(Unit) {
                val sz = Size(size.width.toFloat(), size.height.toFloat())
                detectTapGestures(
                    onTap = { p ->
                        val l = st.value
                        if (nearest(p, sz) >= 0 || l.size >= MAX_NODES) return@detectTapGestures
                        val n = Offset((p.x / sz.width).coerceIn(0f, 1f), (1 - p.y / sz.height).coerceIn(0f, 1f))
                        if (l.any { abs(it.x - n.x) < 0.01f }) return@detectTapGestures
                        st.value = (l + n).sortedBy { it.x }; change(st.value, true)
                    },
                    onLongPress = { p ->
                        val i = nearest(p, sz)
                        if (i >= 0 && st.value.size > MIN_NODES) {
                            st.value = st.value.filterIndexed { j, _ -> j != i }; change(st.value, true)
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                val sz = Size(size.width.toFloat(), size.height.toFloat())
                // only a touch that starts on a node drags; anywhere else the panel scrolls as usual
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val i = nearest(down.position, sz)
                    if (i < 0) return@awaitEachGesture
                    var travelled = 0f
                    var moved = false
                    try {
                        while (true) {
                            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            val d = c.positionChange()
                            if (d == Offset.Zero) continue
                            travelled += hypot(d.x, d.y)
                            if (!moved && travelled < viewConfiguration.touchSlop / 3f) continue   // a tap or long-press
                            c.consume(); moved = true; dragging = i
                            val l = st.value.toMutableList()
                            val lo = if (i > 0) l[i - 1].x + 0.005f else 0f
                            val hi = if (i < l.lastIndex) l[i + 1].x - 0.005f else 1f
                            l[i] = Offset((l[i].x + d.x / sz.width).coerceIn(lo, hi.coerceAtLeast(lo)),
                                (l[i].y - d.y / sz.height).coerceIn(0f, 1f))
                            st.value = l; change(l, false)
                        }
                    } finally {
                        if (moved) change(st.value, true)
                        dragging = -1
                    }
                }
            },
    ) {
        val w = size.width; val h = size.height
        drawRect(Dt.panelRaised, size = size)
        if (background != null && background.size == BG_COLS * BG_ROWS) {
            val cw = w / BG_COLS; val chh = h / BG_ROWS
            for (k in background.indices)
                drawRect(background[k], Offset((k % BG_COLS) * cw, (k / BG_COLS) * chh), Size(cw + 1f, chh + 1f), alpha = 0.55f)
        }
        for (k in 1..3) {
            drawLine(Dt.line, Offset(w * k / 4, 0f), Offset(w * k / 4, h), 1f)
            drawLine(Dt.line, Offset(0f, h * k / 4), Offset(w, h * k / 4), 1f)
        }
        if (neutral != null) drawLine(Dt.textFaint, Offset(0f, h * (1 - neutral)), Offset(w, h * (1 - neutral)), 1.5f)
        else drawLine(Dt.textFaint, Offset(0f, h), Offset(w, 0f), 1f)
        val l = st.value
        val m = slopes(l, type, periodic)
        val path = Path()
        for (s in 0..160) {
            val x = s / 160f
            val y = h * (1 - (if (periodic) samplePeriodic(l, m, x) else sample(l, m, x)).coerceIn(0f, 1f))
            if (s == 0) path.moveTo(0f, y) else path.lineTo(x * w, y)
        }
        drawPath(path, Dt.text, style = Stroke(2f * density))
        l.forEachIndexed { i, p ->
            drawCircle(if (i == dragging) Dt.on else Dt.text, radius = (if (i == dragging) 7f else 5f) * density,
                center = Offset(p.x * w, (1 - p.y) * h))
        }
    }
}

/** rgblevels: black / gray / white handles per channel (one when channels are linked). */
@Composable
fun RgbLevelsPanel(values: ParamValues, vm: DarkroomViewModel) {
    val linked = values.enumValue("autoscale", 0) == 0
    val names = if (linked) listOf("RGB") else listOf("red", "green", "blue")
    for ((c, name) in names.withIndex()) {
        val lv = (0..2).map { values.float("levels[$c][$it]", listOf(0f, 0.5f, 1f)[it]) }
        Text(name, color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
        key(c) {
            LevelsBar(lv) { nv ->
                vm.setParams("rgblevels", nv.withIndex().associate { (i, v) -> "levels[$c][$i]" to ParamValue.F(v) },
                    HistoryMerge.MERGE_WITH_TOP)
            }
        }
    }
    Text("drag the black, gray and white handles", color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun LevelsBar(levels: List<Float>, onChange: (List<Float>) -> Unit) {
    val st = remember { mutableStateOf(levels) }
    var dragging by remember { mutableStateOf(-1) }
    LaunchedEffect(levels) { if (dragging < 0) st.value = levels }
    val change by rememberUpdatedState(onChange)
    Canvas(
        Modifier.fillMaxWidth().height(48.dp).padding(vertical = 4.dp)
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { p ->
                        val x = p.x / size.width
                        dragging = st.value.indices.minByOrNull { abs(st.value[it] - x) } ?: -1
                    },
                    onDragEnd = { dragging = -1 },
                    onDragCancel = { dragging = -1 },
                ) { ch, d ->
                    val i = dragging
                    if (i < 0) return@detectHorizontalDragGestures
                    ch.consume()
                    val (b0, g0, w0) = st.value
                    val dx = d / size.width
                    val gRel = if (w0 - b0 > 1e-4f) (g0 - b0) / (w0 - b0) else 0.5f
                    val nv = when (i) {
                        0 -> { val b = (b0 + dx).coerceIn(0f, w0 - 0.02f); listOf(b, b + gRel * (w0 - b), w0) }
                        2 -> { val w = (w0 + dx).coerceIn(b0 + 0.02f, 1f); listOf(b0, b0 + gRel * (w - b0), w) }
                        else -> listOf(b0, (g0 + dx).coerceIn(b0 + 0.01f, w0 - 0.01f), w0)
                    }
                    st.value = nv; change(nv)
                }
            },
    ) {
        val w = size.width; val h = size.height
        drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.White)), size = Size(w, h * 0.55f))
        val handleColors = listOf(Color.Black, Color.Gray, Color.White)
        st.value.forEachIndexed { i, v ->
            val x = v * w
            val p = Path().apply { moveTo(x, h * 0.55f); lineTo(x - 9f * density, h); lineTo(x + 9f * density, h); close() }
            drawPath(p, handleColors[i])
            drawPath(p, if (i == dragging) Dt.on else Dt.textDim, style = Stroke(1.5f * density))
        }
    }
}
