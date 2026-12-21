package com.vitromedialab.dtdarkroom.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Placeholder engine. It holds real darktable-shaped state (schemas, history,
 * params) and renders a crude CPU approximation of a few controls so the UI can
 * be exercised end to end. It is NOT darktable: no raw decoding, no demosaic,
 * no real spektrafilm. Raw files are not decoded; a procedural test scene is
 * shown instead. JPEG/PNG/HEIF files are decoded and used as the "scene".
 */
class FakeEngine(private val context: Context) : DarkroomEngine {

    override val info = EngineInfo("FakeEngine (CPU placeholder)", null, isPlaceholder = true)

    private val schemas = ModuleCatalog.all.associateBy { it.op }
    private val history = HistoryStack(schemas)
    private val stateLock = Mutex()
    private var autoApplied = 0

    // scene-linear working image, RGB interleaved
    @Volatile private var scene: FloatArray = FloatArray(0)
    @Volatile private var sceneW = 0
    @Volatile private var sceneH = 0
    private var imageInfo: ImageInfo? = null

    /** latest running job per channel: newer requests cancel older ones */
    private val running = ConcurrentHashMap<PreviewChannel, Job>()

    // ------------------------------------------------------------------ image

    override suspend fun open(source: ImageSource): ImageInfo = withContext(Dispatchers.IO) {
        running.values.forEach { it.cancel() }
        val (name, bmp) = when (source) {
            is ImageSource.FromUri -> decodeUri(source.uri)
            is ImageSource.FromFd -> source.fd.use { pfd ->
                source.displayName to BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts())
            }
        }
        val seed = name.hashCode()
        if (bmp != null) loadBitmap(bmp) else buildScene(seed)
        val isRaw = bmp == null
        val info = ImageInfo(
            displayName = name, width = if (isRaw) 9504 else sceneW, height = if (isRaw) 6336 else sceneH,
            maker = if (isRaw) "Sony" else null, model = if (isRaw) "ILCE-7RM4" else null,
            lens = if (isRaw) "FE 35mm F1.8" else null, iso = if (isRaw) 400f else null,
            exposureTime = if (isRaw) 1f / 125f else null, aperture = if (isRaw) 2.8f else null,
            focalLength = if (isRaw) 35f else null, isRaw = isRaw,
        )
        imageInfo = info
        stateLock.withLock { applyPresetStack() }
        info
    }

    /** What darktable writes into history on first open of a raw with Elijah's
     *  main preset: one item per module of the stack, pipe order. */
    private fun applyPresetStack() {
        history.clear()
        for (schema in ModuleCatalog.all) {
            var p = schema.defaults()
            when (schema.op) {
                // scene-referred workflow: exposure +0.7 EV, compensate camera bias
                "exposure" -> p = p + mapOf("exposure" to ParamValue.F(0.7f),
                    "compensate_exposure_bias" to ParamValue.B(true))
                // camera as-shot coefficients (a7R IV daylight-ish)
                "temperature" -> p = p + mapOf("red" to ParamValue.F(2.42f),
                    "green" to ParamValue.F(1f), "blue" to ParamValue.F(1.56f))
                // modern chromatic adaptation workflow: illuminant from WB module
                "channelmixerrgb" -> p = p + mapOf("illuminant" to ParamValue.E(11))
                "spektrafilm" -> p = p + mapOf(
                    "film_hash" to ParamValue.H(SpektraStocks.nameHash("kodak_portra_400")))
            }
            history.add(InstanceKey(schema.op), enabled = true, params = p,
                merge = HistoryMerge.NEW_ITEM, previous = schema.defaults())
        }
        autoApplied = history.end
    }

    // ------------------------------------------------------------- modules

    override fun modules(): List<ModuleSchema> = ModuleCatalog.all

    override suspend fun dynamicChoices(op: String, field: String): List<Choice> = when {
        op == "spektrafilm" && field == "film_hash" -> SpektraStocks.filmChoices()
        op == "spektrafilm" && field == "paper_hash" -> SpektraStocks.paperChoices()
        else -> emptyList()
    }

    override fun pipeState(): List<ModuleState> = stateFor(history.end)

    private fun stateFor(end: Int): List<ModuleState> {
        val applied = history.stateAt(end)
        return ModuleCatalog.all.map { s ->
            applied[InstanceKey(s.op)] ?: ModuleState(InstanceKey(s.op), s.version, s.defaultEnabled, s.defaults())
        }
    }

    override suspend fun setParams(instance: InstanceKey, params: ParamValues, merge: HistoryMerge): HistoryState =
        stateLock.withLock {
            val schema = schemas[instance.op] ?: error("unknown op ${instance.op}")
            params.keys.firstOrNull { schema.field(it) == null }?.let { error("${instance.op} has no field $it") }
            val cur = current(instance)
            history.add(instance, true, cur.params + params, merge, cur.params).withBaseline()
        }

    override suspend fun setEnabled(instance: InstanceKey, enabled: Boolean): HistoryState = stateLock.withLock {
        val cur = current(instance)
        history.add(instance, enabled, cur.params, HistoryMerge.NEW_ITEM, cur.params).withBaseline()
    }

    override suspend fun resetModule(instance: InstanceKey): HistoryState = stateLock.withLock {
        val schema = schemas.getValue(instance.op)
        val cur = current(instance)
        history.add(instance, cur.enabled, schema.defaults(), HistoryMerge.NEW_ITEM, cur.params).withBaseline()
    }

    private fun current(k: InstanceKey) = pipeState().first { it.key == k }

    // ------------------------------------------------------------- history

    private fun HistoryState.withBaseline() = copy(baseline = autoApplied.coerceAtMost(items.size))
    override fun history() = history.snapshot().withBaseline()
    override suspend fun undo() = stateLock.withLock { history.undo().withBaseline() }
    override suspend fun redo() = stateLock.withLock { history.redo().withBaseline() }
    override suspend fun jumpTo(historyEnd: Int) = stateLock.withLock { history.jumpTo(historyEnd).withBaseline() }
    override suspend fun compressHistory() = stateLock.withLock {
        // after compress the auto-applied items are folded into the edits
        autoApplied = 0
        history.compress().withBaseline()
    }

    // ------------------------------------------------------------- render

    override suspend fun renderPreview(request: PreviewRequest): PreviewFrame {
        val myJob = currentCoroutineContext().job
        running.put(request.channel, myJob)?.takeIf { it !== myJob }?.cancel()
        try {
            return withContext(Dispatchers.Default) { render(request) }
        } finally {
            running.remove(request.channel, myJob)
        }
    }

    private suspend fun render(req: PreviewRequest): PreviewFrame {
        val t0 = SystemClock.elapsedRealtime()
        val src = scene; val sw = sceneW; val sh = sceneH
        if (sw == 0) throw CancellationException("no image")
        // snapshot under the lock: edits mutate the history on another thread
        val state = stateLock.withLock { stateFor(req.historyEnd ?: history.end) }.associateBy { it.key.op }
        val look = Look.from(state)

        // cap the CPU work; the UI scales the bitmap up
        val cap = 1_200_000f
        val s = min(1f, kotlin.math.sqrt(cap / (req.width.toFloat() * req.height)))
        val w = max(1, (req.width * s).roundToInt()); val h = max(1, (req.height * s).roundToInt())
        val out = IntArray(w * h)
        val roi = req.roi
        val bands = 4
        coroutineScope {
            (0 until bands).map { band ->
                async {
                    for (y in (band * h / bands) until ((band + 1) * h / bands)) {
                        currentCoroutineContext().ensureActive()
                        val fy = roi.top + (roi.bottom - roi.top) * (y + 0.5f) / h
                        val sy = (fy * sh).toInt().coerceIn(0, sh - 1)
                        for (x in 0 until w) {
                            val fx = roi.left + (roi.right - roi.left) * (x + 0.5f) / w
                            val sx = (fx * sw).toInt().coerceIn(0, sw - 1)
                            val i = (sy * sw + sx) * 3
                            out[y * w + x] = look.shade(src[i], src[i + 1], src[i + 2], sx, sy, sw)
                        }
                    }
                }
            }.awaitAll()
        }
        val bmp = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        val hash = state.values.hashCode().toLong()
        return PreviewFrame(req, bmp, null, "sRGB", hash, SystemClock.elapsedRealtime() - t0)
    }

    /** The crude per-pixel model. Each line names the darktable module whose
     *  control it imitates; none of it is darktable math. */
    private class Look(
        val wbR: Float, val wbG: Float, val wbB: Float,
        val gain: Float,
        val sat: Float, val warm: Float,
        val shadows: Float, val highlights: Float,
        val contrast: Float,
        val film: Boolean, val bw: Boolean,
        val filmM: Float, val filmY: Float,
        val grain: Float, val grainScale: Int,
        val halation: Float,
        val enc: FloatArray,
    ) {
        fun shade(r0: Float, g0: Float, b0: Float, sx: Int, sy: Int, sw: Int): Int {
            // temperature: coefficients relative to as-shot; exposure: 2^EV
            var r = r0 * wbR * gain; var g = g0 * wbG * gain; var b = b0 * wbB * gain
            // channelmixerrgb: colorfulness, CAT warmth
            val yl = 0.2126f * r + 0.7152f * g + 0.0722f * b
            r = yl + (r - yl) * sat; g = yl + (g - yl) * sat; b = yl + (b - yl) * sat
            r *= 1f + warm; b *= 1f - warm
            // contrastntexture: shadows / highlights gain around middle grey
            val k = if (yl < 0.18f) 1f + shadows * 0.25f * (1f - yl / 0.18f) else 1f + highlights * 0.15f
            r *= k; g *= k; b *= k
            // spektrafilm: print filtration, halation glow, monochrome stocks
            if (film) {
                g *= filmM; b *= filmY
                if (halation > 0f && yl > 0.9f) r += (yl - 0.9f) * halation
                if (bw) { val m = 0.3f * r + 0.6f * g + 0.1f * b; r = m; g = m; b = m }
            }
            // sigmoid (and spektrafilm print gamma): log-logistic around 0.18
            r = tone(r); g = tone(g); b = tone(b)
            if (grain > 0f) {
                val n = noise(sx / grainScale, sy / grainScale, sw) * grain
                r += n; g += n; b += n
            }
            // colorout: sRGB encode through a LUT
            return (0xFF shl 24) or (encode(r) shl 16) or (encode(g) shl 8) or encode(b)
        }

        private fun tone(x: Float): Float {
            if (x <= 0f) return 0f
            val q = (0.18f / x).toDouble().pow(contrast.toDouble()).toFloat()
            return 1f / (1f + q * (1f / 0.18f - 1f))
        }

        private fun encode(v: Float): Int = enc[(v.coerceIn(0f, 1f) * (enc.size - 1)).toInt()].toInt()

        private fun noise(x: Int, y: Int, w: Int): Float {
            var h = x * 374761393 + y * 668265263 + w
            h = (h xor (h ushr 13)) * 1274126177
            return ((h xor (h ushr 16)) and 0xFFFF) / 65535f - 0.5f
        }

        companion object {
            private val ENC = FloatArray(4096) { i ->
                val v = i / 4095f
                val e = if (v <= 0.0031308f) 12.92f * v else 1.055f * v.toDouble().pow(1 / 2.4).toFloat() - 0.055f
                (e * 255f).coerceIn(0f, 255f)
            }

            fun from(st: Map<String, ModuleState>): Look {
                fun on(op: String) = st[op]?.enabled == true
                fun p(op: String) = st[op]?.params ?: emptyMap()
                val wb = p("temperature")
                val wbOn = on("temperature")
                val exp = if (on("exposure")) p("exposure").float("exposure") else 0f
                val cm = p("channelmixerrgb")
                val cmOn = on("channelmixerrgb")
                val satAdj = if (cmOn) (cm.float("saturation[0]") + cm.float("saturation[1]") + cm.float("saturation[2]")) / 3f else 0f
                val catWarm = if (cmOn && cm.enumValue("illuminant", 2) in setOf(2, 6))
                    ((5003f - cm.float("temperature", 5003f)) / 5003f) * 0.3f else 0f
                val ct = p("contrastntexture"); val ctOn = on("contrastntexture")
                val sg = p("sigmoid"); val sgOn = on("sigmoid")
                val sf = p("spektrafilm"); val sfOn = on("spektrafilm")
                val stock = SpektraStocks.film(sf.hash("film_hash"))
                val sfExp = if (sfOn) sf.float("exposure_ev") + sf.float("print_exposure_ev") else 0f
                var contrast = if (sgOn) sg.float("middle_grey_contrast", 1.5f) else 1.5f
                if (sfOn) contrast *= sf.float("print_contrast", 1f) * stock.fakeContrast *
                    SF_PUSH.pow(sf.float("push_pull_stops")) * sf.float("film_gamma_factor", 1f).pow(0.5f)
                val format = sf.float("film_format_mm", 36f).coerceAtLeast(5f)
                return Look(
                    wbR = if (wbOn) wb.float("red", 2.42f) / 2.42f else 1f / 2.42f * 1.6f,
                    wbG = if (wbOn) wb.float("green", 1f) else 1f,
                    wbB = if (wbOn) wb.float("blue", 1.56f) / 1.56f else 1f / 1.56f * 1.3f,
                    gain = 2f.pow(exp - 0.7f + sfExp),
                    sat = (1f + satAdj) * (if (sfOn) stock.fakeSat else 1f),
                    warm = catWarm + (if (sfOn) stock.fakeWarm else 0f),
                    shadows = if (ctOn) ct.float("gain_shadows") else 0f,
                    highlights = if (ctOn) ct.float("gain_highlights") else 0f,
                    contrast = contrast.coerceIn(0.2f, 6f),
                    film = sfOn, bw = sfOn && stock.kind == SpektraStocks.Kind.BW,
                    filmM = 10f.pow(sf.float("filter_m") / 100f),
                    filmY = 10f.pow(sf.float("filter_y") / 100f),
                    grain = if (sfOn && sf.bool("grain_on", true))
                        0.035f * sf.float("grain_amount", 1f) * sf.float("grain_granularity", 1f) * (36f / format).coerceIn(0.2f, 4f)
                    else 0f,
                    grainScale = max(1, (sf.float("grain_granularity", 1f) * 1.5f).roundToInt()),
                    halation = if (sfOn && sf.bool("halation_on", true)) 0.6f * sf.float("halation_amount", 1f) else 0f,
                    enc = ENC,
                )
            }
            private const val SF_PUSH = 1.15f
        }
    }

    // ------------------------------------------------------------- scene

    private fun opts() = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }

    private fun decodeUri(uri: Uri): Pair<String, Bitmap?> {
        if (uri.scheme == "fake") return (uri.lastPathSegment ?: "scene") to null
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "image"
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } }
        if (bounds.outWidth <= 0) return name to null   // raw or unreadable: procedural scene
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2000) sample *= 2
        val o = opts().apply { inSampleSize = sample }
        val bmp = runCatching { context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) } }.getOrNull()
        return name to bmp
    }

    private fun loadBitmap(bmp: Bitmap) {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val lin = FloatArray(256) { i ->
            val v = i / 255f
            if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
        }
        val f = FloatArray(w * h * 3)
        for (i in px.indices) {
            val c = px[i]
            // undo a display transform roughly so the fake "scene" sits around 0.18
            f[i * 3] = lin[(c shr 16) and 0xFF] * 0.9f
            f[i * 3 + 1] = lin[(c shr 8) and 0xFF] * 0.9f
            f[i * 3 + 2] = lin[c and 0xFF] * 0.9f
        }
        scene = f; sceneW = w; sceneH = h
    }

    /** 3:2 test scene: sky gradient, hills, grey ramp, colour patches, sun. */
    private fun buildScene(seed: Int) {
        val w = 1800; val h = 1200
        val f = FloatArray(w * h * 3)
        val hueShift = ((seed and 0xFF) / 255f - 0.5f) * 0.4f
        val patches = arrayOf(
            floatArrayOf(0.17f, 0.08f, 0.05f), floatArrayOf(0.55f, 0.30f, 0.22f), floatArrayOf(0.12f, 0.18f, 0.32f),
            floatArrayOf(0.10f, 0.15f, 0.06f), floatArrayOf(0.25f, 0.22f, 0.45f), floatArrayOf(0.13f, 0.48f, 0.42f),
            floatArrayOf(0.70f, 0.30f, 0.03f), floatArrayOf(0.07f, 0.10f, 0.40f), floatArrayOf(0.55f, 0.10f, 0.12f),
            floatArrayOf(0.10f, 0.04f, 0.15f), floatArrayOf(0.35f, 0.50f, 0.05f), floatArrayOf(0.80f, 0.45f, 0.02f),
        )
        for (y in 0 until h) for (x in 0 until w) {
            val u = x / w.toFloat(); val v = y / h.toFloat()
            var r: Float; var g: Float; var b: Float
            val horizon = 0.55f + 0.06f * kotlin.math.sin(u * 7f + seed * 0.01f)
            if (v < horizon) {
                val t = v / horizon
                r = 0.25f + 0.35f * t + hueShift * 0.2f; g = 0.40f + 0.25f * t; b = 0.85f - 0.25f * t - hueShift * 0.2f
                val d = (u - 0.78f) * (u - 0.78f) + (v - 0.18f) * (v - 0.18f) * 2.25f
                val sun = 12f * exp(-d * 400f)          // goes far over 1.0 for highlight work
                r += sun; g += sun * 0.95f; b += sun * 0.8f
            } else {
                val t = (v - horizon) / (1f - horizon)
                r = 0.07f + 0.05f * t; g = 0.12f - 0.04f * t; b = 0.04f
            }
            // grey ramp, 16 steps from -8 EV to +2 EV around 0.18
            if (v > 0.88f && v < 0.95f) {
                val step = (u * 16).toInt()
                val gv = 0.18f * 2f.pow(-8f + step * 10f / 15f)
                r = gv; g = gv; b = gv
            }
            // colour patches
            if (v > 0.66f && v < 0.84f && u > 0.05f && u < 0.95f) {
                val col = ((u - 0.05f) / 0.9f * 6).toInt().coerceIn(0, 5)
                val row = if (v < 0.75f) 0 else 1
                val lu = ((u - 0.05f) / 0.9f * 6) % 1f; val lv = ((v - 0.66f) / 0.09f) % 1f
                if (lu > 0.08f && lu < 0.92f && lv > 0.1f && lv < 0.9f) {
                    val p = patches[row * 6 + col]; r = p[0]; g = p[1]; b = p[2]
                }
            }
            val i = (y * w + x) * 3
            f[i] = max(0f, r); f[i + 1] = max(0f, g); f[i + 2] = max(0f, b)
        }
        scene = f; sceneW = w; sceneH = h
    }

    // ------------------------------------------------------------- export

    override suspend fun export(target: ParcelFileDescriptor, options: ExportOptions,
                                onProgress: (Float) -> Unit): ExportResult = withContext(Dispatchers.Default) {
        val t0 = SystemClock.elapsedRealtime()
        onProgress(0.1f)
        val frame = render(PreviewRequest(sceneW, sceneH, channel = PreviewChannel.THUMBNAIL))
        onProgress(0.8f)
        val bmp = frame.bitmap!!
        target.use { pfd ->
            FileOutputStream(pfd.fileDescriptor).use { os ->
                bmp.compress(Bitmap.CompressFormat.JPEG, options.quality, os)
            }
        }
        onProgress(1f)
        ExportResult(bmp.width, bmp.height, -1, SystemClock.elapsedRealtime() - t0)
    }

    // ------------------------------------------------------------- XMP

    override suspend fun importXmp(xmp: ParcelFileDescriptor): HistoryState {
        xmp.close()
        throw UnsupportedOperationException("FakeEngine cannot parse XMP; the native engine uses dt_exif_xmp_read()")
    }

    /**
     * Writes a darktable-shaped XMP. Params blobs are encoded from the schema
     * for modules whose struct is all 4-byte scalars (float, int32, uint32,
     * gboolean, enum): spektrafilm, exposure, sigmoid, highlights, sharpen,
     * contrastntexture, flip, temperature. That is exactly the C layout, so those
     * blobs are real. Other modules are written without params. No blendop
     * params. Unverified against desktop darktable.
     */
    override suspend fun exportXmp(xmp: ParcelFileDescriptor) = withContext(Dispatchers.IO) {
        val h = history.snapshot()
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="XMP Core 4.4.0-Exiv2">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about="" xmlns:darktable="http://darktable.sf.net/"
    darktable:xmp_version="5" darktable:history_end="${h.end}" darktable:iop_order_version="5">
   <darktable:history>
    <rdf:Seq>
""")
        for (it in h.items) {
            val blob = encodeParams(schemas.getValue(it.key.op), it.params)
            sb.append("     <rdf:li darktable:num=\"${it.num}\" darktable:operation=\"${it.key.op}\"")
            sb.append(" darktable:enabled=\"${if (it.enabled) 1 else 0}\" darktable:modversion=\"${it.moduleVersion}\"")
            if (blob != null) sb.append(" darktable:params=\"$blob\"")
            sb.append(" darktable:multi_name=\"\" darktable:multi_priority=\"${it.key.multiPriority}\"/>\n")
        }
        sb.append("""    </rdf:Seq>
   </darktable:history>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
""")
        xmp.use { pfd -> OutputStreamWriter(FileOutputStream(pfd.fileDescriptor), Charsets.UTF_8).use { w -> w.write(sb.toString()) } }
    }

    private fun encodeParams(schema: ModuleSchema, values: ParamValues): String? {
        if (schema.op == "rawprepare") return null // has uint16 members, not 4-byte packed
        val buf = ByteBuffer.allocate(schema.fields.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (f in schema.fields) {
            when (val v = values[f.name] ?: f.default) {
                is ParamValue.F -> buf.putFloat(v.v)
                is ParamValue.I -> buf.putInt(v.v)
                is ParamValue.B -> buf.putInt(if (v.v) 1 else 0)
                is ParamValue.E -> buf.putInt(v.v)
                is ParamValue.H -> buf.putInt(v.v.toInt())
                is ParamValue.Raw -> return null
            }
        }
        return buf.array().joinToString("") { "%02x".format(it) }
    }

    override fun wbCoeffsToTempTint(coeffs: WbCoeffs): TempTint {
        // monotone placeholder: red/blue ratio vs as-shot ~ 5500 K
        val rb = (coeffs.red / coeffs.blue) / (2.42f / 1.56f)
        val kelvin = (5500f * rb.toDouble().pow(1.6).toFloat()).coerceIn(1901f, 25000f)
        val tint = (2f * coeffs.green / (coeffs.red / 2.42f + coeffs.blue / 1.56f)).coerceIn(0.135f, 2.326f)
        return TempTint(kelvin, tint)
    }

    override fun tempTintToWbCoeffs(tt: TempTint): WbCoeffs {
        val rb = (tt.kelvin / 5500f).toDouble().pow(1 / 1.6).toFloat() * (2.42f / 1.56f)
        // keep red*blue constant at the as-shot product, green from tint
        val prod = 2.42f * 1.56f
        val blue = kotlin.math.sqrt(prod / rb); val red = rb * blue
        val green = tt.tint * (red / 2.42f + blue / 1.56f) / 2f
        return WbCoeffs(red, green, blue, 1f)
    }

    override fun close() { running.values.forEach { it.cancel() } }
}
