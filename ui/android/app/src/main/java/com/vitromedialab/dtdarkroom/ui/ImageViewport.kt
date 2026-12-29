package com.vitromedialab.dtdarkroom.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.engine.NormRect
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The image. Pinch to zoom, drag to pan, double tap toggles fit / 1:1.
 * Press and hold the "before" button (bottom left) to see the original (darktable history item 0, no edits).
 * Press and hold the histogram button (bottom right) for an RGB histogram of the picture as shown at fit.
 *
 * Past fit, a zoom > 0 render (darktable's full pipe) covers the visible window plus a margin of
 * half the viewport on each side (clamped to the image), at screen resolution. While panning or
 * zooming, that last sharp frame is drawn transformed to the new view over the scaled fit
 * preview. A new zoomed render is requested (after 150 ms still) only when the view leaves the
 * rendered area or the zoom differs from the rendered one by more than 15%; the render in
 * flight is cancelled only then.
 *
 * Layout contract (Round 3): the viewport is a fixed, clipped rectangle. Nothing it draws leaves
 * its bounds. When its size changes (rotation, split screen) the same image point stays centered
 * at the same zoom, and the new size reaches the engine once, 150 ms after it settles, so a
 * rotation or a window resize costs one fit render, not one per intermediate size.
 */
@Composable
fun ImageViewport(
    preview: Bitmap?,
    detail: Bitmap?,
    detailRoi: NormRect?,
    imageAspect: Float,          // width / height of the full image
    fullResWidth: Int,           // for the 1:1 zoom level
    showBefore: Boolean,
    onViewport: (Int, Int) -> Unit,
    onDetail: (List<DetailStage>) -> Unit,
    onDetailPending: () -> Unit,
    viewEpoch: Int,
    initialZoom: Float,
    initialCx: Float,
    initialCy: Float,
    onView: (Float, Float, Float) -> Unit,
    /** crop editing: fit view, no pan/zoom, the crop frame on top */
    crop: CropBinding? = null,
    onBefore: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    // crop editing: keep the frame's edges off the viewport edge (handles, system back gesture)
    val inset = if (crop != null) with(LocalDensity.current) { 20.dp.toPx() } else 0f
    var zs by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var gestureTick by remember { mutableStateOf(0) }
    // fingers on the image: zoomed renders wait until they lift (no renders thrown away mid-pinch)
    var fingersDown by remember { mutableStateOf(false) }

    // fitted (zs 1) rectangle of the image inside the viewport
    fun fitted(): Rect {
        if (size.width == 0 || size.height == 0) return Rect.Zero
        val vw = (size.width - 2f * inset).coerceAtLeast(1f); val vh = (size.height - 2f * inset).coerceAtLeast(1f)
        val fw: Float; val fh: Float
        if (vw / vh > imageAspect) { fh = vh; fw = vh * imageAspect } else { fw = vw; fh = vw / imageAspect }
        val l = (size.width - fw) / 2f; val t = (size.height - fh) / 2f
        return Rect(l, t, l + fw, t + fh)
    }
    fun clampOffset(o: Offset, s: Float): Offset {
        val f = fitted()
        val maxX = max(0f, (f.width * s - size.width) / 2f)
        val maxY = max(0f, (f.height * s - size.height) / 2f)
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }
    val oneToOne = if (size.width > 0) max(1f, fullResWidth / max(1f, fitted().width)) else 1f

    fun toImage(sx: Float, sy: Float): Offset {
        val f = fitted(); val c = Offset(size.width / 2f, size.height / 2f)
        if (f.width <= 0f || f.height <= 0f) return Offset(0.5f, 0.5f)
        val px = c.x + (sx - c.x - offset.x) / zs
        val py = c.y + (sy - c.y - offset.y) / zs
        return Offset(((px - f.left) / f.width).coerceIn(0f, 1f), ((py - f.top) / f.height).coerceIn(0f, 1f))
    }
    /** offset that puts image point (cx, cy) at the center at zoom [s] */
    fun centerOn(cx: Float, cy: Float, s: Float): Offset {
        val f = fitted()
        return clampOffset(Offset((size.width / 2f - f.left - cx * f.width) * s,
            (size.height / 2f - f.top - cy * f.height) * s), s)
    }

    // the engine hears about a new size once it has settled (first size at once)
    var reported by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(size) {
        if (size.width <= 0 || size.height <= 0 || size == reported) return@LaunchedEffect
        if (reported != IntSize.Zero) delay(150)
        reported = size
        onViewport(size.width, size.height)
    }

    // apply the stored view (open, session restore, new Activity) once the size is known
    var appliedEpoch by remember { mutableStateOf(-1) }
    LaunchedEffect(viewEpoch, size.width > 0) {
        if (size.width == 0 || appliedEpoch == viewEpoch) return@LaunchedEffect
        appliedEpoch = viewEpoch
        val s = initialZoom.coerceAtLeast(1f)
        zs = s
        offset = centerOn(initialCx, initialCy, s)
        gestureTick++
    }

    LaunchedEffect(crop != null) { if (crop != null) { zs = 1f; offset = Offset.Zero; gestureTick++ } }

    // area and scale (displayed width of the whole image, px) of the last zoomed render requested
    var reqRoi by remember { mutableStateOf<NormRect?>(null) }
    var reqWidth by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(viewEpoch) { reqRoi = null }
    val curDetail by androidx.compose.runtime.rememberUpdatedState(detail)
    val curDetailRoi by androidx.compose.runtime.rememberUpdatedState(detailRoi)
    LaunchedEffect(gestureTick, size, zs > 1.01f, fingersDown) {
        if (zs <= 1.01f || size.width == 0) {
            reqRoi = null; onDetail(emptyList())
            delay(300); onView(1f, 0.5f, 0.5f)
            return@LaunchedEffect
        }
        val a = toImage(0f, 0f); val b = toImage(size.width.toFloat(), size.height.toFloat())
        val f = fitted()
        val want = f.width * zs                       // displayed width of the whole image, px
        // tolerance: tiny moves past the edge of a rendered area do not count
        val tx = (b.x - a.x) * 0.01f; val ty = (b.y - a.y) * 0.01f
        fun NormRect.holdsView() = a.x >= left - tx && a.y >= top - ty && b.x <= right + tx && b.y <= bottom + ty
        // what is on screen right now: the last zoomed frame, if it covers the view at this zoom
        val shownRoi = curDetailRoi; val shownBmp = curDetail
        val shownOk = shownRoi != null && shownBmp != null && shownRoi.holdsView() &&
            kotlin.math.abs(shownBmp.width / (shownRoi.right - shownRoi.left).coerceAtLeast(1e-6f) / want - 1f) <= 0.15f
        // what is being rendered: only counts while it would cover the view once it lands
        val r = reqRoi
        val pendingOk = r != null && reqWidth > 0f && r.holdsView() && kotlin.math.abs(want / reqWidth - 1f) <= 0.15f
        if (shownOk || pendingOk) { delay(300); val c = toImage(size.width / 2f, size.height / 2f); onView(zs, c.x, c.y); return@LaunchedEffect }
        // neither the frame on screen nor the render in flight fits this view: cancel and start over
        reqRoi = null
        onDetailPending()
        if (fingersDown) return@LaunchedEffect   // start once the gesture ends
        delay(80)
        // exactly the visible part of the image at screen resolution: no margin, no extra passes
        val vis = NormRect(a.x, a.y, b.x, b.y)
        val w = ((vis.right - vis.left) * f.width * zs).roundToInt().coerceAtLeast(1)
        val h = ((vis.bottom - vis.top) * f.height * zs).roundToInt().coerceAtLeast(1)
        reqRoi = vis; reqWidth = want
        onDetail(listOf(DetailStage(vis, w, h)))
        val c = toImage(size.width / 2f, size.height / 2f)
        onView(zs, c.x, c.y)
    }

    Box(
        modifier
            .clipToBounds()
            .background(Dt.surround)
            .onSizeChanged { new ->
                // keep the same image point centered at the same zoom (rotation, split screen)
                if (size.width > 0 && size.height > 0 && new != size && zs > 1.01f) {
                    val c = toImage(size.width / 2f, size.height / 2f)
                    size = new
                    offset = centerOn(c.x, c.y, zs)
                } else size = new
            }
            .pointerInput(imageAspect, fullResWidth, crop != null) {
                if (crop != null) return@pointerInput
                detectTapGestures(onDoubleTap = { tap ->
                    if (zs > 1.01f) { zs = 1f; offset = Offset.Zero } else {
                        // zoom to 1:1 around the tapped point
                        val s = oneToOne.coerceAtLeast(2f)
                        val c = Offset(size.width / 2f, size.height / 2f)
                        offset = clampOffset((c - tap) * (s - 1f), s)
                        zs = s
                    }
                    gestureTick++
                })
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    fingersDown = true
                    do { val e = awaitPointerEvent(PointerEventPass.Final) } while (e.changes.any { it.pressed })
                    fingersDown = false
                }
            }
            .pointerInput(imageAspect, crop != null) {
                if (crop != null) return@pointerInput
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val c = Offset(size.width / 2f, size.height / 2f)
                    val ns = (zs * zoom).coerceIn(1f, max(8f, oneToOne * 2f))
                    // keep the point under the fingers fixed while zooming
                    val o = (offset + pan) + (centroid - c - offset) * (1f - ns / zs)
                    zs = ns
                    offset = clampOffset(o, ns)
                    gestureTick++
                }
            },
    ) {
        val f = fitted()
        if (preview != null && f.width > 0f) {
            val img = remember(preview) { preview.asImageBitmap() }
            val detailImg = remember(detail) { detail?.asImageBitmap() }
            Canvas(Modifier.fillMaxSize()) {
                withTransform({
                    translate(offset.x, offset.y)
                    scale(zs, zs, Offset(this.size.width / 2f, this.size.height / 2f))
                }) {
                    drawImage(img, srcOffset = IntOffset.Zero, srcSize = IntSize(img.width, img.height),
                        dstOffset = IntOffset(f.left.roundToInt(), f.top.roundToInt()),
                        dstSize = IntSize(f.width.roundToInt(), f.height.roundToInt()),
                        filterQuality = FilterQuality.Medium)
                }
                // last zoomed render, transformed to the current view (stays during gestures)
                if (detailImg != null && detailRoi != null && zs > 1.01f) {
                    val d = detailImg
                    val c = Offset(this.size.width / 2f, this.size.height / 2f)
                    fun toScreen(u: Float, v: Float) = Offset(
                        c.x + offset.x + (f.left + u * f.width - c.x) * zs,
                        c.y + offset.y + (f.top + v * f.height - c.y) * zs)
                    val tl = toScreen(detailRoi.left, detailRoi.top)
                    val br = toScreen(detailRoi.right, detailRoi.bottom)
                    drawImage(d, srcOffset = IntOffset.Zero, srcSize = IntSize(d.width, d.height),
                        dstOffset = IntOffset(tl.x.roundToInt(), tl.y.roundToInt()),
                        dstSize = IntSize((br.x - tl.x).roundToInt().coerceAtLeast(1), (br.y - tl.y).roundToInt().coerceAtLeast(1)),
                        filterQuality = FilterQuality.Low)
                }
            }
            if (crop != null) CropOverlay(crop, f, imageAspect)
        } else {
            Text("rendering…", color = Dt.textDim, modifier = Modifier.align(Alignment.Center))
        }

        // press and hold: before
        Box(
            Modifier.align(Alignment.BottomStart).padding(10.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(if (showBefore) Dt.fillActive else Dt.scrim)
                .pointerInput(Unit) {
                    detectTapGestures(onPress = {
                        onBefore(true)
                        tryAwaitRelease()
                        onBefore(false)
                    })
                }
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) { Text(if (showBefore) "before" else "hold: before", color = Dt.text, fontSize = 12.sp) }

        // bottom right: histogram button (press and hold), zoom readout (render times are in diagnostics)
        if (preview != null) {
            var histHeld by remember { mutableStateOf(false) }
            var hist by remember { mutableStateOf<Histogram?>(null) }
            // counted while the button is held, again whenever the picture on screen changes
            LaunchedEffect(histHeld, preview) {
                if (!histHeld) { hist = null; return@LaunchedEffect }
                hist = withContext(Dispatchers.Default) { Histogram.of(preview) }
            }
            if (histHeld) HistogramPanel(hist, Modifier.align(Alignment.BottomEnd).padding(end = 10.dp, bottom = 52.dp))
            Row(Modifier.align(Alignment.BottomEnd).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.clip(RoundedCornerShape(16.dp))
                        .background(if (histHeld) Dt.fillActive else Dt.scrim)
                        .pointerInput(Unit) {
                            detectTapGestures(onPress = {
                                histHeld = true
                                tryAwaitRelease()
                                histHeld = false
                            })
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) { HistogramGlyph(Dt.text) }
                Spacer(Modifier.width(6.dp))
                Text(
                    "${(zs * 100f / oneToOne).roundToInt()}%",
                    color = Dt.textDim, fontSize = 11.sp,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Dt.scrim).padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        if (showBefore) Text("BEFORE", color = Dt.text, fontSize = 12.sp,
            modifier = Modifier.align(Alignment.TopCenter).padding(10.dp))
    }
}
