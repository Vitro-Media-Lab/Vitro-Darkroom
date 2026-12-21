package com.vitromedialab.dtdarkroom.ui.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.engine.LibImage
import com.vitromedialab.dtdarkroom.engine.LibraryEngine
import com.vitromedialab.dtdarkroom.engine.LibraryNative
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen loupe for culling: swipe between the roll's images, big one-handed rating
 * buttons at the bottom (0-5 stars, reject), cull mode (a rating moves on to the next image),
 * pinch / double-tap to 100%, "edit" opens the exact version in the darkroom.
 */
@Composable
fun LoupeScreen(vm: LibraryViewModel, ui: LibraryUi) {
    val ids = ui.loupeIds
    BackHandler { vm.closeLoupe() }
    if (ids.isEmpty()) { LaunchedEffect(Unit) { vm.closeLoupe() }; return }
    val byId = ui.byId
    val pager = rememberPagerState(initialPage = ids.indexOf(ui.loupeId).coerceAtLeast(0)) { ids.size }
    // cull mode / restore: the ViewModel moved on, the pager follows
    LaunchedEffect(ui.loupeId) {
        val i = ids.indexOf(ui.loupeId)
        if (i >= 0 && i != pager.currentPage) pager.animateScrollToPage(i)
    }
    LaunchedEffect(pager) { snapshotFlow { pager.settledPage }.collect { p -> ids.getOrNull(p)?.let(vm::loupeAt) } }
    val pickStyle = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::styleChosen) }
    var zoomed by remember { mutableStateOf(false) }
    val edge = loupeEdge()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = !zoomed, beyondViewportPageCount = 1,
            key = { ids[it] }) { page ->
            val img = byId[ids[page]]
            if (img != null) ZoomableImage(img, ui.stamps[img.id] ?: 0L, edge, active = page == pager.currentPage,
                onZoomed = { z -> if (page == pager.currentPage) zoomed = z })
        }
        val cur = byId[ids.getOrNull(pager.currentPage) ?: -1]
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            LoupeTopBar(vm, ui, cur, "${pager.currentPage + 1} / ${ids.size}", pickStyle = { pickStyle.launch(arrayOf("*/*")) })
            Box(Modifier.weight(1f))
            if (cur != null) CullControls(vm, ui, cur)
        }
    }
}

/** long edge in px of the loupe's base thumbnail: the screen's long side, capped */
@Composable
private fun loupeEdge(): Int {
    val cfg = androidx.compose.ui.platform.LocalConfiguration.current
    val d = LocalDensity.current.density
    return (max(cfg.screenWidthDp, cfg.screenHeightDp) * d).roundToInt().coerceIn(800, 2560)
}

@Composable
private fun LoupeTopBar(vm: LibraryViewModel, ui: LibraryUi, img: LibImage?, position: String, pickStyle: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(Dt.panel.copy(alpha = 0.82f)).heightIn(min = 52.dp).padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("‹", color = Dt.text, fontSize = 22.sp, modifier = Modifier.clickable { vm.closeLoupe() }.padding(horizontal = 14.dp, vertical = 6.dp))
        Column(Modifier.weight(1f)) {
            Text(img?.displayName ?: "", color = Dt.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(position, img?.datetime?.takeIf { it.isNotBlank() }?.replace('T', ' ')?.take(19),
                img?.takeIf { it.altered }?.let { "edited" }).joinToString("  ·  "), color = Dt.textDim, fontSize = 11.sp, maxLines = 1)
            img?.shootingSettings?.takeIf { it.isNotBlank() }?.let {
                Text(it, color = Dt.text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            img?.gear?.takeIf { it.isNotBlank() }?.let {
                Text(it, color = Dt.textDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val clip = ui.clipboard
        Overflow(listOf(
            Triple("edit in darkroom", LibraryEngine.has(LibraryNative.CAP_OPEN_ID)) { vm.editFocused() },
            Triple("export…", LibraryEngine.has(LibraryNative.CAP_OPEN_ID)) { vm.askExport() },
            sep,
            Triple("copy", LibraryEngine.has(LibraryNative.CAP_PASTE)) { vm.copy(false) },
            Triple("selective copy…", LibraryEngine.has(LibraryNative.CAP_PASTE)) { vm.copy(true) },
            Triple(if (clip != null) "paste (${clip.name})" else "paste", clip != null) { vm.paste(false) },
            Triple("paste (overwrite)", clip != null) { vm.paste(true) },
            Triple("discard history…", LibraryEngine.has(LibraryNative.CAP_DISCARD)) { vm.askDiscard() },
            Triple("apply style (.dtstyle)…", LibraryEngine.has(LibraryNative.CAP_APPLY_STYLE), pickStyle),
            sep,
            Triple("duplicate", LibraryEngine.has(LibraryNative.CAP_DUPLICATE)) { vm.duplicateSelection(false) },
            Triple("duplicate (virgin)", LibraryEngine.has(LibraryNative.CAP_DUPLICATE)) { vm.duplicateSelection(true) },
        ))
    }
}

/** bottom: stars, reject, cull mode, edit; sized for a thumb */
@Composable
private fun CullControls(vm: LibraryViewModel, ui: LibraryUi, img: LibImage) {
    Column(Modifier.fillMaxWidth().background(Dt.panel.copy(alpha = 0.82f)).padding(horizontal = 6.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            for (s in 0..5) {
                val lit = !img.rejected && s in 1..img.stars
                val isZero = s == 0
                BigButton(if (isZero) "0" else "★", Modifier.weight(1f),
                    on = lit || (isZero && img.stars == 0 && !img.rejected), sub = if (isZero) null else "$s") { vm.rateLoupe(s) }
            }
            BigButton("✕", Modifier.weight(1f), on = img.rejected, sub = "reject") { vm.rejectLoupe() }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.clip(RoundedCornerShape(18.dp)).background(if (ui.cull) Dt.fill else Dt.panelRaised)
                .clickable { vm.setCull(!ui.cull) }.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(if (ui.cull) "cull: on (rating moves on)" else "cull: off", color = if (ui.cull) Dt.on else Dt.textDim, fontSize = 13.sp)
            }
            Box(Modifier.weight(1f))
            Box(Modifier.clip(RoundedCornerShape(18.dp)).background(Dt.fill)
                .clickable(enabled = LibraryEngine.has(LibraryNative.CAP_OPEN_ID)) { vm.editFocused() }
                .padding(horizontal = 22.dp, vertical = 10.dp)) {
                Text("edit ›", color = Dt.on, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun BigButton(label: String, modifier: Modifier, on: Boolean, sub: String?, onClick: () -> Unit) {
    Column(modifier.height(58.dp).clip(RoundedCornerShape(8.dp)).background(if (on) Dt.fill else Dt.panelRaised)
        .clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(label, color = if (on) Dt.on else Dt.textDim, fontSize = 22.sp)
        if (sub != null) Text(sub, color = if (on) Dt.on else Dt.textFaint, fontSize = 10.sp)
    }
}

// ----------------------------------------------------------------- zoomable image

/** pixels at 100%: a region decoder over the original / a full size engine render */
private class FullSource(val decoder: BitmapRegionDecoder, val width: Int, val height: Int) {
    fun close() = runCatching { decoder.recycle() }
}

private fun openFull(f: File): FullSource? = runCatching {
    val d = if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(f.absolutePath)
        else @Suppress("DEPRECATION") BitmapRegionDecoder.newInstance(f.absolutePath, false)
    d?.let { FullSource(it, it.width, it.height) }
}.getOrNull()

/** a decoded window of the full image: [bitmap] covers normalized [l, t, r, b] */
private class Detail(val bitmap: ImageBitmap, val l: Float, val t: Float, val r: Float, val b: Float)

/**
 * One loupe page. Zoom is relative to fit (1 = whole image); the view center is in normalized
 * image coordinates. Single-finger drags at fit go to the pager (swipe to the next image);
 * pinch, and any drag while zoomed, stay here. When the screen shows more pixels than the base
 * thumbnail has, the visible window is decoded from the 100% source once the gesture settles.
 */
@Composable
private fun ZoomableImage(img: LibImage, stamp: Long, edge: Int, active: Boolean, onZoomed: (Boolean) -> Unit) {
    val grid by rememberThumb(img, stamp)
    val base by rememberThumb(img, stamp, edge)
    val shown = base ?: grid
    val shownImage = remember(shown) { shown?.asImageBitmap() }
    var zoom by remember(img.id) { mutableFloatStateOf(1f) }
    var cx by remember(img.id) { mutableFloatStateOf(0.5f) }
    var cy by remember(img.id) { mutableFloatStateOf(0.5f) }
    var settle by remember(img.id) { mutableIntStateOf(0) }
    var full by remember(img.id, stamp) { mutableStateOf<FullSource?>(null) }
    var fullLoading by remember(img.id, stamp) { mutableStateOf(false) }
    var fullPath by remember(img.id, stamp) { mutableStateOf<String?>(null) }
    var sharpTried by remember(img.id, stamp) { mutableStateOf(false) }
    var detail by remember(img.id, stamp) { mutableStateOf<Detail?>(null) }
    DisposableEffect(full) { val f = full; onDispose { f?.close() } }
    LaunchedEffect(active, zoom > 1.01f) { if (active) onZoomed(zoom > 1.01f) }
    // swiped away: back to fit for when it comes back
    LaunchedEffect(active) { if (!active) { zoom = 1f; cx = 0.5f; cy = 0.5f; detail = null } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val h = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val b = shown
        // logical image size in px: the 100% source when known, else the library size along the thumbnail's aspect
        val aspect = if (b != null && b.height > 0) b.width.toFloat() / b.height else img.width.toFloat().coerceAtLeast(1f) / img.height.coerceAtLeast(1)
        val long = full?.let { max(it.width, it.height) } ?: max(img.width, img.height).takeIf { it > 0 } ?: max(b?.width ?: 1, b?.height ?: 1)
        val iw = if (aspect >= 1f) long.toFloat() else long * aspect
        val ih = if (aspect >= 1f) long / aspect else long.toFloat()
        val fit = min(w / iw, h / ih)
        val zoom100 = 1f / fit
        val maxZoom = max(zoom100 * 2f, 3f)

        fun clampCenter() {
            val s = fit * zoom
            val hx = w / (2f * iw * s); val hy = h / (2f * ih * s)
            cx = if (hx >= 0.5f) 0.5f else cx.coerceIn(hx, 1f - hx)
            cy = if (hy >= 0.5f) 0.5f else cy.coerceIn(hy, 1f - hy)
        }

        // hi-res window once the view rests, when the screen needs more than the base has
        LaunchedEffect(settle, full, active, w, h) {
            if (!active) return@LaunchedEffect
            val s = fit * zoom
            val baseW = (shown?.width ?: 0).toFloat()
            if (zoom <= 1.01f || iw * s <= baseW * 1.1f) { detail = null; return@LaunchedEffect }
            delay(120)
            val src = full ?: run {
                fullLoading = true
                // quick first (a raw's embedded preview, a small render of an edit): sharp follows below
                val f = try { Thumbs.fullSource(img, quick = true) } finally { fullLoading = false }
                val opened = f?.let { withContext(Dispatchers.IO) { openFull(it) } }
                fullPath = f?.absolutePath
                full = opened
                return@LaunchedEffect   // the size may change; this effect runs again with the source
            }
            val l = (cx - w / (2f * iw * s)).coerceIn(0f, 1f); val r = (cx + w / (2f * iw * s)).coerceIn(0f, 1f)
            val t = (cy - h / (2f * ih * s)).coerceIn(0f, 1f); val bt = (cy + h / (2f * ih * s)).coerceIn(0f, 1f)
            val rect = Rect((l * src.width).toInt(), (t * src.height).toInt(), (r * src.width).roundToInt(), (bt * src.height).roundToInt())
            if (rect.width() <= 0 || rect.height() <= 0) return@LaunchedEffect
            val onScreen = (r - l) * iw * s
            var sample = 1
            while (rect.width() / (sample * 2) >= onScreen) sample *= 2
            val bmp: Bitmap? = withContext(Dispatchers.IO) {
                runCatching { src.decoder.decodeRegion(rect, BitmapFactory.Options().apply { inSampleSize = sample }) }.getOrNull()
            }
            if (bmp != null) detail = Detail(bmp.asImageBitmap(), l, t, r, bt)
            // the view is up: now the sharp source, swapped in when it is ready (same place, more detail)
            if (!sharpTried) {
                val f = Thumbs.fullSource(img, quick = false)
                sharpTried = true
                if (f != null && f.absolutePath != fullPath) {
                    val opened = withContext(Dispatchers.IO) { openFull(f) }
                    if (opened != null) { fullPath = f.absolutePath; full = opened }
                }
            }
        }

        Canvas(Modifier.fillMaxSize()
            .pointerInput(img.id, w, h, iw, ih) {
                detectTapGestures(onDoubleTap = { p ->
                    if (zoom > 1.01f) { zoom = 1f; cx = 0.5f; cy = 0.5f; detail = null }
                    else {
                        val s = fit * zoom
                        val px = cx + (p.x - w / 2f) / (iw * s); val py = cy + (p.y - h / 2f) / (ih * s)
                        zoom = max(zoom100, 2f).coerceAtMost(maxZoom); cx = px; cy = py; clampCenter()
                    }
                    settle++
                })
            }
            .pointerInput(img.id, w, h, iw, ih) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var moved = false
                    do {
                        val ev = awaitPointerEvent()
                        val fingers = ev.changes.count { it.pressed }
                        if (fingers >= 2 || zoom > 1.01f) {
                            val zc = ev.calculateZoom(); val pan = ev.calculatePan(); val c = ev.calculateCentroid(useCurrent = true)
                            if (zc != 1f || pan != Offset.Zero) {
                                val s0 = fit * zoom
                                val z1 = (zoom * zc).coerceIn(1f, maxZoom)
                                val s1 = fit * z1
                                if (c != Offset.Unspecified) {
                                    // the point under the fingers stays under them
                                    val px = cx + (c.x - w / 2f) / (iw * s0); val py = cy + (c.y - h / 2f) / (ih * s0)
                                    cx = px - (c.x - w / 2f) / (iw * s1); cy = py - (c.y - h / 2f) / (ih * s1)
                                }
                                cx -= pan.x / (iw * s1); cy -= pan.y / (ih * s1)
                                zoom = z1; clampCenter(); moved = true
                                ev.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (ev.changes.any { it.pressed })
                    if (moved) { if (zoom <= 1.01f) { zoom = 1f; cx = 0.5f; cy = 0.5f }; settle++ }
                }
            }) {
            val si = shownImage ?: return@Canvas
            val s = fit * zoom
            val dw = iw * s; val dh = ih * s
            val left = w / 2f - cx * dw; val top = h / 2f - cy * dh
            drawImage(si, IntOffset.Zero, IntSize(si.width, si.height), IntOffset(left.roundToInt(), top.roundToInt()),
                IntSize(dw.roundToInt().coerceAtLeast(1), dh.roundToInt().coerceAtLeast(1)), filterQuality = FilterQuality.Medium)
            detail?.let { d ->
                val dl = left + d.l * dw; val dt = top + d.t * dh
                drawImage(d.bitmap, IntOffset.Zero, IntSize(d.bitmap.width, d.bitmap.height), IntOffset(dl.roundToInt(), dt.roundToInt()),
                    IntSize(((d.r - d.l) * dw).roundToInt().coerceAtLeast(1), ((d.b - d.t) * dh).roundToInt().coerceAtLeast(1)),
                    filterQuality = FilterQuality.Medium)
            }
        }
        if (shown == null) CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp), color = Dt.textDim, strokeWidth = 2.dp)
        if (fullLoading) Row(Modifier.align(Alignment.Center).clip(RoundedCornerShape(12.dp)).background(Dt.panel.copy(alpha = 0.85f))
            .padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(12.dp), color = Dt.textDim, strokeWidth = 1.5.dp)
            Text("100%…", color = Dt.textDim, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp))
        }
        if (zoom > 1.01f) Text("${(fit * zoom * 100).roundToInt()}%", color = Dt.textDim, fontSize = 11.sp,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 10.dp).clip(RoundedCornerShape(8.dp))
                .background(Dt.panel.copy(alpha = 0.7f)).padding(horizontal = 6.dp, vertical = 2.dp))
    }
}
