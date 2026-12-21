package com.vitromedialab.dtdarkroom.engine

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * DarkroomEngine over libdarktable through dte.h (via libdtjni).
 *
 * History model: dte v1 has no undo / history_end control, so the Kotlin
 * HistoryStack is the source of truth for the UI (undo, redo, jump, compress,
 * before/after). The engine is kept in sync lazily: edits only touch Kotlin state,
 * and right before a render or export the differences between the wanted pipe
 * state and what the engine last received are pushed with dte_set_params_json /
 * dte_set_enabled. A slider drag therefore costs one engine commit per rendered
 * frame, not one per touch event. Every engine commit is persisted by darktable in
 * library.db, so edits survive restarts.
 *
 * Threading: one engine thread (dte.h). Renders on the same channel supersede each
 * other: a newer request sets the older one's cancel flag, and coroutine
 * cancellation does the same.
 */
class RealEngine private constructor(
    private val ctx: Context,
    private val data: DataInstaller,
) : DarkroomEngine {

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "dte-engine") }
    private val engineThread = exec.asCoroutineDispatcher()

    var gpuActive = false; private set
    var gpuName = ""; private set
    var libName = ""; private set

    override val info get() = EngineInfo(
        "darktable (${if (gpuActive) "GPU Vulkan" else "CPU"})",
        "dte api ${if (caps and NativeBridge.CAP_EXPORT2 != 0) 2 else 1}, $libName", isPlaceholder = false,
    )

    /** optional dte v2 symbols found at load (NativeBridge.CAP_*) */
    var caps = 0; private set
    private fun has(cap: Int) = caps and cap != 0
    override val exportCaps get() = ExportCaps(
        scaled = has(NativeBridge.CAP_EXPORT2),
        progress = has(NativeBridge.CAP_EXPORT2) && has(NativeBridge.CAP_EXPORT_PROGRESS),
        cancel = has(NativeBridge.CAP_CANCEL_EXPORT),
    )
    @Volatile var lastTrimLevel = -1; private set

    /** hand-written catalog plus the modules generated from darktable's introspection (start) */
    private val schemas = HashMap<String, ModuleSchema>().apply { putAll(ModuleCatalog.all.associateBy { it.op }) }
    private var allModules: List<ModuleSchema> = ModuleCatalog.all
    private val history = HistoryStack(schemas)
    private val stateLock = Mutex()

    /** per op: engine-side scalar fields (name -> type) and enum name -> value */
    private val engineFields = HashMap<String, Map<String, String>>()
    private val engineEnums = HashMap<String, Map<String, Map<String, Int>>>()
    /** per op: engine min/max per numeric field; values are clamped before they are sent */
    private val engineRange = HashMap<String, Map<String, Pair<Double, Double>>>()
    /** per op: darktable instance name (a preset sets it, "_builtin_" prefix stripped) */
    private val multiNames = HashMap<String, String>()
    /** catalog fields the engine cannot take as JSON (arrays, char[]): UI-only for now */
    val unsupportedFields = LinkedHashMap<String, List<String>>()

    private var img = 0L
    private var imagePath: File? = null
    private var imageInfo: ImageInfo? = null
    private var dims = intArrayOf(0, 0)
    private var dimsDirty = true

    /** state at open (after preset): per-image defaults like as-shot WB live here */
    private var initial: Map<String, ModuleState> = emptyMap()
    /** what the engine last received */
    private var applied: Map<String, ModuleState> = emptyMap()
    private var baselineEnd = 0
    private var asShot = WbCoeffs(2f, 1f, 1.5f, 1f)

    private val token = AtomicInteger(0)
    private val latest = ConcurrentHashMap<PreviewChannel, Int>()
    private val rings = ConcurrentHashMap<PreviewChannel, BitmapRing>()
    /** last good frame per channel (engine thread): same layout + same state = no render */
    private class Last(val layout: Layout, val target: Map<String, ModuleState>, val bitmap: Bitmap, val millis: Long, val hash: Long)
    private val lastFrames = HashMap<PreviewChannel, Last>()
    /** "before" (darktable history item 0, the original) has its own frames and buffers, so letting go
     *  of the button shows the edited frame again without a render */
    private val beforeFrames = HashMap<PreviewChannel, Last>()
    private val beforeRings = ConcurrentHashMap<PreviewChannel, BitmapRing>()

    // ------------------------------------------------------------------ init

    private suspend fun start(useGpu: Boolean): String? = withContext(engineThread) {
        libName = NativeBridge.nativeLibName()
        val r = NativeBridge.nativeInit(data.datadir.absolutePath, data.configdir.absolutePath,
            data.cachedir.absolutePath, useGpu)
        if (r != NativeBridge.DTE_OK) return@withContext "dte_init failed ($r): ${NativeBridge.nativeLastError()}"
        gpuActive = NativeBridge.nativeGpuActive()
        gpuName = NativeBridge.nativeGpuName()
        caps = NativeBridge.nativeCaps()
        LibraryEngine.probeLoadedEngine()   // dte_lib_* symbols, before anything opens an image
        for (s in ModuleCatalog.all) loadEngineSchema(s)
        // the full list: every visible darktable module when dte_module_info_json says which,
        // else the catalog's modules (modules.json) plus the production list in ModuleRegistry.extras
        ModuleRegistry.loadCatalog(ctx)
        val candidates: List<Pair<String, Pair<String, ModuleGroup>>> = if (has(NativeBridge.CAP_MODULE_INFO))
            ModuleRegistry.pipeOrder.filter { it !in schemas && it !in ModuleRegistry.plumbing }.mapNotNull { op ->
                val info = NativeBridge.nativeModuleInfoJson(op)?.let { runCatching { JSONObject(it) }.getOrNull() }
                    ?: return@mapNotNull null
                if (info.optBoolean("hidden") || info.optBoolean("deprecated")) return@mapNotNull null
                val groups = info.optJSONArray("groups")?.let { g -> (0 until g.length()).map { g.getString(it) } }.orEmpty()
                op to (info.optString("name", op) to (ModuleRegistry.extras[op]?.second ?: ModuleRegistry.groupOf(groups)))
            }
        else (ModuleRegistry.extras + ModuleRegistry.catalogOffers()).entries
            .filter { it.key !in schemas && it.key !in ModuleRegistry.plumbing }.map { it.key to it.value }
        for ((op, ng) in candidates) {
            val json = NativeBridge.nativeSchemaJson(op) ?: run { Log.i(TAG, "no module $op in this build"); continue }
            val g = ModuleRegistry.generate(op, ng.first, ng.second, json) ?: continue
            schemas[op] = g
            loadEngineSchema(g)
        }
        allModules = schemas.values.sortedBy { ModuleRegistry.orderOf(it.op) }
        null
    }

    private fun loadEngineSchema(s: ModuleSchema) {
        val json = NativeBridge.nativeSchemaJson(s.op) ?: run {
            Log.w(TAG, "engine has no module ${s.op}: ${NativeBridge.nativeLastError()}"); return
        }
        val o = JSONObject(json)
        val arr = o.optJSONArray("fields") ?: return
        val fields = HashMap<String, String>()
        val enums = HashMap<String, Map<String, Int>>()
        val ranges = HashMap<String, Pair<Double, Double>>()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val name = f.getString("name"); val type = f.getString("type")
            fields[name] = type
            f.optJSONArray("values")?.let { vals ->
                enums[name] = (0 until vals.length()).associate { j ->
                    vals.getJSONObject(j).let { it.getString("name") to it.getInt("value") }
                }
            }
        }
        for (i in 0 until arr.length()) arr.getJSONObject(i).let { f ->
            if (f.has("min") && f.has("max")) ranges[f.getString("name")] = f.getDouble("min") to f.getDouble("max")
        }
        engineFields[s.op] = fields; engineEnums[s.op] = enums; engineRange[s.op] = ranges
        val missing = s.fields.filter { it !is ParamField.HiddenField && it.name !in fields }.map { it.name }
        if (missing.isNotEmpty()) unsupportedFields[s.op] = missing
        if (o.optInt("params_version", s.version) != s.version)
            Log.w(TAG, "${s.op}: engine params v${o.optInt("params_version")} vs catalog v${s.version}")
    }

    // ------------------------------------------------------------------ image

    /** darktable imgid of the open image (library), -1 when unknown */
    @Volatile override var openImageId = -1
        private set

    override suspend fun open(source: ImageSource): ImageInfo {
        // library images (dtlib://image/<id>) and files in shared storage open by imgid on the real
        // file (LibraryEngine.openTarget); anything else (cloud documents, ...) via a private copy
        // picking another image: whatever is rendering for the old one is wasted work, stop it now
        cancelRenders()
        LibraryEngine.openTarget(ctx, source)?.let { (id, name) ->
            withContext(kotlinx.coroutines.Dispatchers.IO) { File(ctx.cacheDir, "open").listFiles()?.forEach { it.delete() } }
            return openWith(name, null, id) { LibraryNative.nativeOpenId(id) }
        }
        val (name, file) = withContext(kotlinx.coroutines.Dispatchers.IO) { copyIn(source) }
        return openWith(name, file, -1) { NativeBridge.nativeOpen(file.absolutePath) }
    }

    /** Any thread: stop the renders in flight and make queued ones give up. */
    private fun cancelRenders() {
        for (ch in latest.keys.toList()) latest.put(ch, token.incrementAndGet())?.let { NativeBridge.nativeCancel(it % SLOTS) }
    }

    private var lastEditOp = ""
    private var lastEditFields = ""
    private var lastEditAt = 0L
    /** modules whose next engine edit starts a new history item */
    private val breakOps: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** edits since the sidecar was last written */
    @Volatile private var sidecarDirty = false
    private val sidecarScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
    private var sidecarJob: kotlinx.coroutines.Job? = null

    /** an edit reached darktable: write the sidecar once things have been quiet for a moment */
    private fun edited() {
        sidecarDirty = true
        sidecarJob?.cancel()
        sidecarJob = sidecarScope.launch { kotlinx.coroutines.delay(2500); withContext(engineThread) { writeSidecar() } }
    }

    /** Engine thread. darktable's .xmp next to the file, where the folder allows it. */
    private fun writeSidecar() {
        if (!sidecarDirty || img == 0L || openImageId <= 0) return
        sidecarDirty = false
        runCatching { LibraryNative.nativeWriteSidecar(openImageId) }
    }

    private suspend fun openWith(name: String, file: File?, knownId: Int, opener: () -> Long): ImageInfo =
        withContext(engineThread) {
            writeSidecar()
            if (img != 0L) { NativeBridge.nativeClose(img); img = 0L; openImageId = -1 }
            lastFrames.clear(); beforeFrames.clear()
            img = opener()
            if (img == 0L) error("cannot open $name: ${NativeBridge.nativeLastError()}")
            openImageId = when {
                knownId > 0 -> knownId
                LibraryEngine.has(LibraryNative.CAP_IMAGE_ID) -> LibraryNative.nativeImageId(img)
                else -> -1
            }
            imagePath = file
            // new images get darktable's own defaults (its auto-applied presets: the scene-referred
            // workflow for raws, next to nothing for JPEGs); no preset of ours is applied
            stateLock.withLock { reloadFromEngine() }
            dimsDirty = true
            val d = dimensions()
            ImageInfo(name, d[0], d[1], null, null, null, null, null, null, null, isRaw = true)
                .also { imageInfo = it }
        }

    /** Raw files go through a private copy: rawspeed and exiv2 want a seekable path. */
    private fun copyIn(source: ImageSource): Pair<String, File> {
        val dir = File(ctx.cacheDir, "open").apply { mkdirs() }
        val name = when (source) {
            is ImageSource.FromUri -> displayName(source.uri)
            is ImageSource.FromFd -> source.displayName
        }.replace('/', '_')
        val dest = File(dir, name)
        dir.listFiles()?.filter { it != dest }?.forEach { it.delete() }   // keep one raw in cache
        if (!dest.exists() || dest.length() == 0L) {
            val tmp = File(dir, "$name.part")
            when (source) {
                is ImageSource.FromUri -> ctx.contentResolver.openInputStream(source.uri)
                    ?.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                    ?: error("cannot read ${source.uri}")
                is ImageSource.FromFd -> source.fd.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                }
            }
            tmp.renameTo(dest)
        }
        return name to dest
    }

    private fun displayName(uri: Uri): String {
        if (uri.scheme == "file") return uri.lastPathSegment ?: "image"
        ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0)?.let { return it } }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "image"
    }

    /** Engine thread, under stateLock. Rebuilds Kotlin history from the engine's. */
    /** darktable history index of each app history item (items of unknown modules are skipped) */
    private val dtIndex = ArrayList<Int>()
    private fun dtEndFor(end: Int) = if (end <= 0 || dtIndex.isEmpty()) 0 else dtIndex[(end - 1).coerceAtMost(dtIndex.lastIndex)] + 1

    /**
     * Mirror darktable's history (items and history_end). keepBaseline: an edit inside the session
     * (preset, style, undo through darktable): the open state stays the base, so before/after still
     * compares against the image as opened; else (open, XMP) the engine's current state is the base.
     */
    private fun reloadFromEngine(keepBaseline: Boolean = false) {
        // darktable applies its defaults for this image (raw: scene-referred modules; JPEG: almost
        // nothing) when the image is first developed; reading any params triggers that, so the
        // history below already says which modules are really on
        NativeBridge.nativeGetParamsJson(img, "exposure")
        val raw = NativeBridge.nativeHistoryJson(img)
        val items = historyItems(raw)
        val dtEnd = runCatching { JSONObject(raw!!.trim()).optInt("history_end", -1) }.getOrDefault(-1)
            .let { if (it < 0) items.length() else it }
        history.clear(); dtIndex.clear(); multiNames.clear()
        var kEnd = 0
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val op = it.optString("op")
            if (op !in schemas || it.optInt("multi_priority", 0) != 0) continue
            it.optString("multi_name").let { mn ->
                if (mn.isBlank()) multiNames.remove(op)
                else multiNames[op] = mn.removePrefix("_builtin_").replace("|", " / ")
            }
            val params = it.optJSONObject("params")?.let { p -> fromEngineJson(op, p) } ?: emptyMap()
            history.add(InstanceKey(op), it.optBoolean("enabled", true), schemas.getValue(op).defaults() + params,
                HistoryMerge.NEW_ITEM, null)
            dtIndex += i
            if (i < dtEnd) kEnd = dtIndex.size
        }
        if (kEnd < history.end) history.jumpTo(kEnd)
        if (keepBaseline) edited()   // preset, style, undo through darktable
        if (keepBaseline && initial.isNotEmpty()) {
            applied = wanted(history.end)   // what darktable now holds
            baselineEnd = baselineEnd.coerceAtMost(history.end)
            return
        }
        val enabledInHistory = history.stateAt().mapKeys { it.key.op }
        initial = allModules.associate { s ->
            val p = NativeBridge.nativeGetParamsJson(img, s.op)?.let { fromEngineJson(s.op, JSONObject(it)) } ?: emptyMap()
            // a module that is not in the history is off for this image, whatever its usual default
            val en = enabledInHistory[s.op]?.enabled ?: (enabledInHistory.isEmpty() && s.defaultEnabled)
            s.op to ModuleState(InstanceKey(s.op), s.version, en, s.defaults() + p)
        }
        applied = initial
        colorCalDefaults = runCatching {
            NativeBridge.nativeGetDefaultParamsJson(img, "channelmixerrgb")?.let { fromEngineJson("channelmixerrgb", JSONObject(it)) }
        }.getOrNull()
        baselineEnd = if (keepBaseline) baselineEnd.coerceAtMost(history.end) else history.end
        initial["temperature"]?.params?.let {
            asShot = WbCoeffs(it.float("red", 2f), it.float("green", 1f), it.float("blue", 1.5f), it.float("various", 1f))
        }
    }

    // ------------------------------------------------------------------ params

    private fun fromEngineJson(op: String, o: JSONObject): ParamValues {
        val schema = schemas.getValue(op)
        val types = engineFields[op] ?: emptyMap()
        val out = HashMap<String, ParamValue>()
        for (k in o.keys()) {
            val f = schema.field(k) ?: continue
            val v = o.get(k)
            out[k] = when {
                f is ParamField.HashChoiceField || (f is ParamField.HiddenField && f.default is ParamValue.H) ->
                    ParamValue.H((v as Number).toLong().toUInt())
                types[k] == "enum" || f is ParamField.EnumField -> when (v) {
                    is String -> ParamValue.E(engineEnums[op]?.get(k)?.get(v) ?: continue)
                    is Number -> ParamValue.E(v.toInt())
                    else -> continue
                }
                v is Boolean -> ParamValue.B(v)
                f is ParamField.FloatField -> ParamValue.F((v as Number).toFloat())
                f is ParamField.IntField -> ParamValue.I((v as Number).toInt())
                f is ParamField.BoolField -> ParamValue.B(v == true || (v is Number && v.toInt() != 0))
                v is Number && f.default is ParamValue.F -> ParamValue.F(v.toFloat())
                v is Number -> ParamValue.I(v.toInt())
                else -> continue
            }
        }
        return out
    }

    private fun toEngineJson(op: String, values: ParamValues): JSONObject {
        val known = engineFields[op] ?: emptyMap()
        val range = engineRange[op] ?: emptyMap()
        val o = JSONObject()
        for ((k, v) in values) {
            if (k !in known) continue
            val r = range[k]
            when (v) {
                // darktable rejects out-of-range values: clamp to the schema's min/max
                is ParamValue.F -> o.put(k, v.v.toDouble().let { d -> r?.let { d.coerceIn(it.first, it.second) } ?: d })
                is ParamValue.I -> o.put(k, v.v.let { d -> r?.let { d.toDouble().coerceIn(it.first, it.second).toInt() } ?: d })
                is ParamValue.B -> o.put(k, v.v)
                is ParamValue.E -> o.put(k, v.v)
                is ParamValue.H -> o.put(k, v.v.toLong())
                is ParamValue.Raw -> Unit
            }
        }
        return o
    }

    private fun wanted(end: Int): Map<String, ModuleState> {
        val hs = history.stateAt(end)
        return initial.mapValues { (op, init) ->
            hs[InstanceKey(op)]?.let { s -> s.copy(params = init.params + s.params) } ?: init
        }
    }

    /** Engine thread. Push differences between [target] and [applied]. */
    private fun sync(target: Map<String, ModuleState>) {
        for ((op, want) in target) {
            val have = applied[op]
            val diff = want.params.filter { (k, v) -> have?.params?.get(k) != v }
            if (diff.isNotEmpty()) {
                val json = toEngineJson(op, diff)
                // lens: darktable only uses manual settings once has_been_set is true
                if (op == "lens" && json.length() > 0 && engineFields["lens"]?.containsKey("has_been_set") == true)
                    json.put("has_been_set", true)
                if (json.length() > 0) {
                    edited()
                    if (breakOps.remove(op)) runCatching { NativeBridge.nativeHistoryBreak(img) }
                    val r = NativeBridge.nativeSetParamsJson(img, op, json.toString())
                    if (r != NativeBridge.DTE_OK) Log.w(TAG, "$op params: ${NativeBridge.nativeLastError()}")
                }
                if (op in ModuleRegistry.geometry) dimsDirty = true
            }
            // set_params enables the module, so the enabled flag goes last
            if (have?.enabled != want.enabled || (diff.isNotEmpty() && !want.enabled)) {
                if (op in ModuleRegistry.geometry) dimsDirty = true
                edited()
                val r = NativeBridge.nativeSetEnabled(img, op, want.enabled)
                if (r != NativeBridge.DTE_OK) Log.w(TAG, "$op enable: ${NativeBridge.nativeLastError()}")
            }
        }
        applied = target
    }

    override fun modules(): List<ModuleSchema> = allModules

    override suspend fun dynamicChoices(op: String, field: String): List<Choice> = when {
        op == "spektrafilm" && field == "film_hash" -> engineFilms(paper = false) ?: packProfiles().let { p ->
            if (p.isEmpty()) SpektraStocks.filmChoices() else SpektraPack.filmChoices(p) }
        op == "spektrafilm" && field == "paper_hash" -> engineFilms(paper = true) ?: packProfiles().let { p ->
            if (p.isEmpty()) SpektraStocks.paperChoices() else SpektraPack.paperChoices(p) }
        else -> emptyList()
    }

    /** the installed packs' film and paper profiles (darktable's own list), read once */
    private var profiles: List<SpektraPack.Profile>? = null
    private suspend fun packProfiles() = profiles ?: withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { SpektraPack.scan(SpektraPack.profileDirs(data.datadir)) }
            .onFailure { Log.w(TAG, "spektrafilm profiles: ${it.message}") }.getOrDefault(emptyList())
    }.also { if (it.isNotEmpty()) profiles = it }

    /** darktable's own film/paper list (dte_list_film_profiles_json), or null without it */
    private suspend fun engineFilms(paper: Boolean): List<Choice>? {
        if (!has(NativeBridge.CAP_FILM_LIST)) return null
        val json = withContext(engineThread) { NativeBridge.nativeListFilmProfilesJson() } ?: return null
        return runCatching { SpektraPack.choicesFromEngine(json, paper) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    override val features get() = EngineFeatures(has(NativeBridge.CAP_PRESETS), has(NativeBridge.CAP_STYLES))

    override suspend fun presets(op: String): List<ModulePreset> = withContext(engineThread) {
        if (!has(NativeBridge.CAP_PRESETS) || img == 0L) return@withContext emptyList()
        val o = NativeBridge.nativeModulePresetsJson(img, op)?.let { JSONObject(it) } ?: return@withContext emptyList()
        val a = o.optJSONArray("presets") ?: return@withContext emptyList()
        (0 until a.length()).map { i ->
            val p = a.getJSONObject(i)
            val path = p.optJSONArray("path")?.let { pa -> (0 until pa.length()).map { pa.getString(it) } }
                ?: p.getString("name").split('|')
            ModulePreset(p.getString("name"), path.map { it.removePrefix("_builtin_") }, p.optBoolean("builtin"),
                p.optBoolean("applicable", true))
        }
    }

    /** Push the current edit, let darktable change its history, then mirror darktable's history. */
    private suspend fun engineEdit(what: String, call: () -> Int): HistoryState = withContext(engineThread) {
        check(img != 0L) { "no image" }
        sync(stateLock.withLock { wanted(history.end) })
        val r = call()
        if (r != NativeBridge.DTE_OK) error("$what failed ($r): ${NativeBridge.nativeLastError()}")
        dimsDirty = true
        lastFrames.clear(); beforeFrames.clear()
        stateLock.withLock { reloadFromEngine(keepBaseline = true); history.snapshot().withBaseline() }
    }

    override suspend fun applyPreset(op: String, name: String): HistoryState =
        engineEdit("preset") { NativeBridge.nativeApplyPreset(img, op, name) }

    override suspend fun applyStyle(dtstyle: ParcelFileDescriptor): Pair<String, HistoryState> {
        val f = File(ctx.cacheDir, "import.dtstyle")
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            dtstyle.use { pfd -> FileInputStream(pfd.fileDescriptor).use { i -> f.outputStream().use { i.copyTo(it) } } }
        }
        var name = ""
        val h = try {
            engineEdit("style") {
                val n = NativeBridge.nativeApplyStyleFile(img, f.absolutePath)
                if (n == null) -1 else { name = n; NativeBridge.DTE_OK }
            }
        } finally { f.delete() }
        return name to h
    }

    override suspend fun saveStyle(target: ParcelFileDescriptor, name: String) = withContext(engineThread) {
        check(img != 0L) { "no image" }
        sync(stateLock.withLock { wanted(history.end) })
        val f = File(ctx.cacheDir, "export.dtstyle")
        val r = NativeBridge.nativeSaveStyleFile(img, f.absolutePath, name)
        if (r != NativeBridge.DTE_OK) { target.close(); error("style save failed ($r): ${NativeBridge.nativeLastError()}") }
        target.use { pfd -> FileOutputStream(pfd.fileDescriptor).use { o -> f.inputStream().use { it.copyTo(o) } } }
        f.delete()
        Unit
    }

    override fun renderProgress(): Float =
        if (has(NativeBridge.CAP_RENDER_PROGRESS)) NativeBridge.nativeRenderProgress().toFloat() else -1f

    @Volatile override var colorCalDefaults: ParamValues? = null
        private set

    override fun pipeState(): List<ModuleState> = wanted(history.end).values.map { st ->
        multiNames[st.key.op]?.let { st.copy(multiName = it) } ?: st
    }

    private fun cur(k: InstanceKey): ModuleState =
        wanted(history.end)[k.op] ?: initial[k.op] ?: schemas.getValue(k.op).let { s ->
            ModuleState(InstanceKey(s.op), s.version, s.defaultEnabled, s.defaults())
        }

    /**
     * History items in the dte.h shape ({op, params, enabled, multi_priority}).
     * Accepts both the documented object {"items":[...]} and a bare dt_bridge array
     * ({operation, fields, ...}), and never throws: an unreadable history is an empty one.
     */
    private fun historyItems(json: String?): JSONArray {
        if (json.isNullOrBlank()) return JSONArray()
        return try {
            val t = json.trimStart()
            if (t.startsWith("[")) {
                val src = JSONArray(t); val out = JSONArray()
                for (i in 0 until src.length()) {
                    val o = src.optJSONObject(i) ?: continue
                    if (!o.has("op") && o.has("operation")) o.put("op", o.optString("operation"))
                    if (!o.has("params") && o.has("fields")) o.put("params", o.optJSONObject("fields"))
                    out.put(o)
                }
                out
            } else JSONObject(t).optJSONArray("items") ?: JSONArray()
        } catch (e: Exception) {
            Log.w(TAG, "unreadable history JSON: ${e.message}"); JSONArray()
        }
    }

    override suspend fun setParams(instance: InstanceKey, params: ParamValues, merge: HistoryMerge) = stateLock.withLock {
        val c = cur(instance)
        // undo steps per field: a different field, another module or a pause starts a new history
        // item; one continuous adjustment of the same control stays one step
        val fields = params.keys.sorted().joinToString(",")
        val now = SystemClock.elapsedRealtime()
        val sameRun = merge == HistoryMerge.MERGE_WITH_TOP && instance.op == lastEditOp && fields == lastEditFields &&
            now - lastEditAt < 1200
        lastEditOp = instance.op; lastEditFields = fields; lastEditAt = now
        if (!sameRun) breakOps += instance.op
        history.add(instance, true, c.params + params, if (sameRun) HistoryMerge.MERGE_WITH_TOP else HistoryMerge.NEW_ITEM, c.params).withBaseline()
    }

    override suspend fun setEnabled(instance: InstanceKey, enabled: Boolean) = stateLock.withLock {
        val c = cur(instance)
        history.add(instance, enabled, c.params, HistoryMerge.NEW_ITEM, c.params).withBaseline()
    }

    override suspend fun resetModule(instance: InstanceKey): HistoryState {
        // darktable's own defaults for this module and image. The schema's per-field defaults are not
        // enough: modules that set their defaults in code (the nodes of color zones and the curve
        // modules, the tone equalizer, ...) have zeros there, which reset to a broken graph.
        val schema = schemas.getValue(instance.op)
        val fromEngine = if (img == 0L) null else withContext(engineThread) {
            runCatching {
                NativeBridge.nativeGetDefaultParamsJson(img, instance.op)?.let { schema.defaults() + fromEngineJson(instance.op, JSONObject(it)) }
            }.getOrNull()
        }
        return stateLock.withLock {
            val c = cur(instance)
            // without the engine's answer: per-image defaults (as-shot white balance, camera black and
            // white points) from the open state, as before
            val def = fromEngine
                ?: (if (instance.op in setOf("temperature", "rawprepare", "colorin")) initial[instance.op]?.params else null)
                ?: schema.defaults()
            history.add(instance, c.enabled, def, HistoryMerge.NEW_ITEM, c.params).withBaseline()
        }
    }

    private fun HistoryState.withBaseline() = copy(baseline = baselineEnd.coerceAtMost(items.size))
    override fun history() = history.snapshot().withBaseline()
    /** undo / redo / jump / compress go through darktable's own history when the engine has
     *  dte_set_history_end + dte_compress_history; else they run on the app's mirror */
    private val dtHistory get() = has(NativeBridge.CAP_HISTORY) && img != 0L

    private suspend fun viaDarktable(what: String, call: () -> Int): HistoryState = withContext(engineThread) {
        sync(stateLock.withLock { wanted(history.end) })      // pending edits first
        val r = call()
        if (r != NativeBridge.DTE_OK) error("$what failed ($r): ${NativeBridge.nativeLastError()}")
        dimsDirty = true
        stateLock.withLock { reloadFromEngine(keepBaseline = true); history.snapshot().withBaseline() }
    }

    /** app history end -> darktable history_end, after mirroring darktable's items so indices line up */
    private suspend fun setEnd(target: (Int, Int) -> Int): HistoryState = withContext(engineThread) {
        sync(stateLock.withLock { wanted(history.end) })
        val dtEnd = stateLock.withLock {
            reloadFromEngine(keepBaseline = true)
            dtEndFor(target(history.end, history.snapshot().items.size))
        }
        val r = NativeBridge.nativeSetHistoryEnd(img, dtEnd)
        if (r != NativeBridge.DTE_OK) error("history failed ($r): ${NativeBridge.nativeLastError()}")
        dimsDirty = true
        stateLock.withLock { reloadFromEngine(keepBaseline = true); history.snapshot().withBaseline() }
    }

    override suspend fun undo() = if (dtHistory) setEnd { e, _ -> (e - 1).coerceAtLeast(0) }
        else stateLock.withLock { history.undo().withBaseline() }
    override suspend fun redo() = if (dtHistory) setEnd { e, n -> (e + 1).coerceAtMost(n) }
        else stateLock.withLock { history.redo().withBaseline() }
    override suspend fun jumpTo(historyEnd: Int) = if (dtHistory) setEnd { _, n -> historyEnd.coerceIn(0, n) }
        else stateLock.withLock { history.jumpTo(historyEnd).withBaseline() }
    override suspend fun compressHistory() = if (dtHistory) viaDarktable("compress") {
        NativeBridge.nativeCompressHistory(img).also { if (it == NativeBridge.DTE_OK) baselineEnd = 0 }
    } else stateLock.withLock {
        // app side: the engine already holds one item per change it received
        baselineEnd = 0
        history.compress().withBaseline()
    }

    // ------------------------------------------------------------------ render

    private fun dimensions(): IntArray {
        if (dimsDirty) {
            NativeBridge.nativeDimensions(img)?.let { dims = it }
            dimsDirty = false
        }
        return dims
    }

    override suspend fun renderPreview(request: PreviewRequest): PreviewFrame {
        val t = token.incrementAndGet()
        latest.put(request.channel, t)?.let { NativeBridge.nativeCancel(it % SLOTS) }
        val slot = t % SLOTS
        return coroutineScope {
            val watcher = launch { try { awaitCancellation() } finally { NativeBridge.nativeCancel(slot) } }
            try {
                withContext(engineThread) {
                    if (latest[request.channel] != t) throw CancellationException("superseded")
                    if (img == 0L) throw CancellationException("no image")
                    if (request.historyEnd == 0 && dtHistory) return@withContext renderOriginal(request, slot)
                    val target = stateLock.withLock { wanted(request.historyEnd ?: history.end) }.let { t ->
                        if (request.disabledOps.isEmpty()) t
                        else t.mapValues { (op, st) -> if (op in request.disabledOps) st.copy(enabled = false) else st }
                    }
                    sync(target)
                    val lay = layout(request, dimensions())
                    // nothing changed since the last frame on this channel (e.g. the UI came back): reuse it
                    lastFrames[request.channel]?.let { l ->
                        if (l.layout == lay && l.target == target)
                            return@withContext PreviewFrame(request, l.bitmap, null, "sRGB", l.hash, l.millis, dims[0], dims[1])
                    }
                    val (w, h, zoom, cx, cy) = lay
                    val ring = rings.getOrPut(request.channel) { BitmapRing() }
                    val bmp = ring.next(w, h)
                    val t0 = SystemClock.elapsedRealtime()
                    val r = NativeBridge.nativeRender(img, bmp, zoom, cx, cy, slot)
                    if (r == NativeBridge.DTE_ECANCELED) throw CancellationException("cancelled")
                    if (r != NativeBridge.DTE_OK) error("render failed ($r): ${NativeBridge.nativeLastError()}")
                    val ms = SystemClock.elapsedRealtime() - t0
                    ring.shown(bmp)
                    lastFrames[request.channel] = Last(lay, target, bmp, ms, target.hashCode().toLong())
                    PreviewFrame(request, bmp, null, "sRGB", target.hashCode().toLong(), ms, dims[0], dims[1])
                }
            } finally {
                watcher.cancel()
            }
        }
    }

    /** Engine thread. The image before the edit, laid out exactly like the edit: crop, rotation,
     *  perspective and lens correction stay, every other module is at darktable's defaults. Same
     *  dimensions as the edit, so the same request shows the same part of the picture. */
    private suspend fun renderOriginal(request: PreviewRequest, slot: Int): PreviewFrame {
        // edits still queued go in first; while the crop frame is being set the edit view shows the
        // uncropped image, and so does this one
        val now = stateLock.withLock { wanted(history.end) }.let { t ->
            if (request.disabledOps.isEmpty()) t
            else t.mapValues { (op, st) -> if (op in request.disabledOps) st.copy(enabled = false) else st }
        }
        sync(now)
        val geo = now.filterKeys { it in ModuleRegistry.geometry || it == "liquify" }
        val alay = layout(request, dimensions())
        beforeFrames[request.channel]?.let { l ->
            if (l.layout == alay && l.target == geo) return PreviewFrame(request, l.bitmap, null, "sRGB", l.hash, l.millis, dims[0], dims[1])
        }
        if (NativeBridge.nativeSetBefore(img, true) == NativeBridge.DTE_OK) {
            val t1 = SystemClock.elapsedRealtime()
            val aring = beforeRings.getOrPut(request.channel) { BitmapRing() }
            val abmp = aring.next(alay.w, alay.h)
            val ar = try { NativeBridge.nativeRender(img, abmp, alay.zoom, alay.cx, alay.cy, slot) }
                     finally { NativeBridge.nativeSetBefore(img, false) }
            if (ar == NativeBridge.DTE_ECANCELED) throw CancellationException("cancelled")
            if (ar != NativeBridge.DTE_OK) error("render failed ($ar): ${NativeBridge.nativeLastError()}")
            val ams = SystemClock.elapsedRealtime() - t1
            aring.shown(abmp)
            beforeFrames[request.channel] = Last(alay, geo, abmp, ams, -1L)
            return PreviewFrame(request, abmp, null, "sRGB", -1L, ams, dims[0], dims[1])
        }
        // older engine: darktable's history item 0 (uncropped original)
        val end = runCatching { JSONObject(NativeBridge.nativeHistoryJson(img) ?: "{}").optInt("history_end", -1) }.getOrDefault(-1)
        if (end < 0) error("before: no history end")
        val t0 = SystemClock.elapsedRealtime()
        if (end > 0 && NativeBridge.nativeSetHistoryEnd(img, 0) != NativeBridge.DTE_OK)
            error("before: ${NativeBridge.nativeLastError()}")
        val lay: Layout
        val bmp: Bitmap
        val ring = beforeRings.getOrPut(request.channel) { BitmapRing() }
        val r = try {
            // the original has its own size (no crop, no rotation): lay it out with that
            lay = layout(request, NativeBridge.nativeDimensions(img) ?: dimensions())
            beforeFrames[request.channel]?.let { l ->
                if (l.layout == lay && l.target.isEmpty()) return PreviewFrame(request, l.bitmap, null, "sRGB", l.hash, l.millis, dims[0], dims[1])
            }
            bmp = ring.next(lay.w, lay.h)
            NativeBridge.nativeRender(img, bmp, lay.zoom, lay.cx, lay.cy, slot)
        } finally { if (end > 0) NativeBridge.nativeSetHistoryEnd(img, end); dimsDirty = true }
        if (r == NativeBridge.DTE_ECANCELED) throw CancellationException("cancelled")
        if (r != NativeBridge.DTE_OK) error("render failed ($r): ${NativeBridge.nativeLastError()}")
        val ms = SystemClock.elapsedRealtime() - t0
        ring.shown(bmp)
        beforeFrames[request.channel] = Last(lay, emptyMap(), bmp, ms, -1L)
        return PreviewFrame(request, bmp, null, "sRGB", -1L, ms, dims[0], dims[1])
    }

    private data class Layout(val w: Int, val h: Int, val zoom: Float, val cx: Float, val cy: Float)

    private fun layout(req: PreviewRequest, d: IntArray): Layout {
        val fw = max(1, d[0]); val fh = max(1, d[1])
        return if (req.channel == PreviewChannel.DETAIL) {
            val roiW = (req.roi.right - req.roi.left).coerceAtLeast(1e-4f)
            Layout(req.width, req.height, req.width / (roiW * fw),
                (req.roi.left + req.roi.right) / 2f, (req.roi.top + req.roi.bottom) / 2f)
        } else {
            // fit, sized to the image aspect so dte adds no letterbox
            val s = min(req.width.toFloat() / fw, req.height.toFloat() / fh)
            Layout(max(1, (fw * s).roundToInt()), max(1, (fh * s).roundToInt()), 0f, 0.5f, 0.5f)
        }
    }

    /** Three bitmaps per channel: shown, previous (may still be on screen), rendering.
     *  A cancelled render never takes the shown or previous one, however many in a row. */
    private class BitmapRing {
        private val slots = arrayOfNulls<Bitmap>(3)
        private var shown: Bitmap? = null
        private var prev: Bitmap? = null
        fun next(w: Int, h: Int): Bitmap {
            val i = slots.indices.first { slots[it] == null || (slots[it] !== shown && slots[it] !== prev) }
            val b = slots[i]
            if (b != null && b.width == w && b.height == h) return b
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { slots[i] = it }
        }
        fun shown(b: Bitmap) { if (b !== shown) { prev = shown; shown = b } }
    }

    // ------------------------------------------------------------------ output

    /**
     * dte_export2 (long edge, progress, cancel) when the engine has it, else dte_export at full
     * size with indeterminate progress. Progress is polled every 300 ms from another thread
     * while the engine thread is in the export; before that (a render still running) it is 0.
     */
    override suspend fun export(target: ParcelFileDescriptor, options: ExportOptions, onProgress: (Float) -> Unit) =
        coroutineScope {
            val determinate = exportCaps.progress
            val inExport = java.util.concurrent.atomic.AtomicBoolean(false)
            onProgress(if (determinate) 0f else -1f)
            val poll = if (determinate) launch(kotlinx.coroutines.Dispatchers.Default) {
                while (true) {
                    kotlinx.coroutines.delay(300)
                    if (!inExport.get()) continue
                    val p = NativeBridge.nativeExportProgress()
                    if (p >= 0) onProgress(p.toFloat().coerceIn(0f, 1f))
                }
            } else null
            try {
                withContext(engineThread) {
                    check(img != 0L) { "no image" }
                    sync(stateLock.withLock { wanted(history.end) })
                    val t0 = SystemClock.elapsedRealtime()
                    val tiff = options.format == ExportFormat.TIFF16
                    val out = File(ctx.cacheDir, if (tiff) "export.tif" else "export.jpg")
                    val edge = if (has(NativeBridge.CAP_EXPORT2)) options.maxLongEdge.coerceAtLeast(0) else 0
                    inExport.set(true)
                    val r = try {
                        NativeBridge.nativeExport2(img, out.absolutePath,
                            if (tiff) NativeBridge.FORMAT_TIFF16 else NativeBridge.FORMAT_JPEG, options.quality,
                            edge, options.highQualityResampling)
                    } finally { inExport.set(false) }
                    if (r == NativeBridge.DTE_ECANCELED) { out.delete(); throw ExportCancelled() }
                    if (r != NativeBridge.DTE_OK) { out.delete(); error("export failed ($r): ${NativeBridge.nativeLastError()}") }
                    poll?.cancel()
                    if (determinate) onProgress(1f)
                    target.use { pfd -> FileOutputStream(pfd.fileDescriptor).use { o -> out.inputStream().use { it.copyTo(o, 1 shl 20) } } }
                    val bytes = out.length(); out.delete()
                    val d = dimensions()
                    val s = if (edge > 0) min(1f, edge.toFloat() / max(d[0], d[1])) else 1f
                    ExportResult((d[0] * s).roundToInt(), (d[1] * s).roundToInt(), bytes, SystemClock.elapsedRealtime() - t0)
                }
            } finally {
                poll?.cancel()
            }
        }

    class ExportCancelled : Exception("export cancelled")

    override fun cancelExport(): Boolean {
        if (!has(NativeBridge.CAP_CANCEL_EXPORT)) return false
        NativeBridge.nativeCancelExport(); return true
    }

    /** dte.h v2: callable from any thread; the engine defers it past a call in flight. */
    override fun trimMemory(level: Int) {
        lastTrimLevel = level
        if (has(NativeBridge.CAP_TRIM_MEMORY)) NativeBridge.nativeTrimMemory(level)
    }

    /** library.db gets the edits not pushed yet (the engine syncs lazily, before renders) */
    override suspend fun flushEdits() = withContext(engineThread) {
        if (img != 0L) { sync(stateLock.withLock { wanted(history.end) }); writeSidecar() }
    }

    override suspend fun closeImage() = withContext(engineThread) {
        writeSidecar()
        if (img != 0L) NativeBridge.nativeClose(img)
        img = 0L; imageInfo = null; imagePath = null; openImageId = -1
        lastFrames.clear(); beforeFrames.clear()
        stateLock.withLock { history.clear(); initial = emptyMap(); applied = emptyMap(); baselineEnd = 0 }
        if (has(NativeBridge.CAP_TRIM_MEMORY)) NativeBridge.nativeTrimMemory(80)
    }

    override suspend fun importXmp(xmp: ParcelFileDescriptor): HistoryState = withContext(engineThread) {
        check(img != 0L) { "no image" }
        val f = File(ctx.cacheDir, "import.xmp")
        xmp.use { pfd -> FileInputStream(pfd.fileDescriptor).use { i -> f.outputStream().use { i.copyTo(it) } } }
        sync(stateLock.withLock { wanted(history.end) })
        val r = NativeBridge.nativeLoadXmp(img, f.absolutePath)
        f.delete()
        if (r != NativeBridge.DTE_OK) error("XMP load failed ($r): ${NativeBridge.nativeLastError()}")
        dimsDirty = true
        lastFrames.clear(); beforeFrames.clear()
        stateLock.withLock { reloadFromEngine(); history.snapshot().withBaseline() }
    }

    override suspend fun exportXmp(xmp: ParcelFileDescriptor) = withContext(engineThread) {
        check(img != 0L) { "no image" }
        sync(stateLock.withLock { wanted(history.end) })
        val f = File(ctx.cacheDir, "export.xmp")
        val r = NativeBridge.nativeSaveXmp(img, f.absolutePath)
        if (r != NativeBridge.DTE_OK) error("XMP save failed ($r): ${NativeBridge.nativeLastError()}")
        xmp.use { pfd -> FileOutputStream(pfd.fileDescriptor).use { o -> f.inputStream().use { it.copyTo(o) } } }
        f.delete()
        Unit
    }

    // white balance: dte v1 has no camera-matrix conversion; approximate around as-shot
    override fun wbCoeffsToTempTint(coeffs: WbCoeffs): TempTint {
        val rb = (coeffs.red / coeffs.blue) / (asShot.red / asShot.blue)
        val kelvin = (5500f * rb.toDouble().pow(1.6).toFloat()).coerceIn(1901f, 25000f)
        val tint = (2f * coeffs.green / asShot.green / (coeffs.red / asShot.red + coeffs.blue / asShot.blue)).coerceIn(0.135f, 2.326f)
        return TempTint(kelvin, tint)
    }

    override fun tempTintToWbCoeffs(tt: TempTint): WbCoeffs {
        val rb = (tt.kelvin / 5500f).toDouble().pow(1 / 1.6).toFloat() * (asShot.red / asShot.blue)
        val prod = asShot.red * asShot.blue
        val blue = kotlin.math.sqrt(prod / rb); val red = rb * blue
        val green = tt.tint * asShot.green * (red / asShot.red + blue / asShot.blue) / 2f
        return WbCoeffs(red, green, blue, asShot.g2)
    }

    // ------------------------------------------------------------------ diagnostics

    data class DiagRender(val bitmap: Bitmap?, val millis: Long, val stats: String?, val error: String?)

    /** Renders [path] (+ preset) in a second image handle at [w] x [h] fit, on the active backend. */
    suspend fun diagRender(path: File, w: Int, h: Int): DiagRender = withContext(engineThread) {
        val t = NativeBridge.nativeOpen(path.absolutePath)
        if (t == 0L) return@withContext DiagRender(null, 0, null, NativeBridge.nativeLastError())
        try {
            if (data.presetFile.isFile) NativeBridge.nativeLoadXmp(t, data.presetFile.absolutePath)
            val d = NativeBridge.nativeDimensions(t) ?: intArrayOf(w, h)
            val s = min(w.toFloat() / d[0], h.toFloat() / d[1])
            val bmp = Bitmap.createBitmap(max(1, (d[0] * s).roundToInt()), max(1, (d[1] * s).roundToInt()), Bitmap.Config.ARGB_8888)
            val t0 = SystemClock.elapsedRealtime()
            val r = NativeBridge.nativeRender(t, bmp, 0f, 0.5f, 0.5f, SLOTS - 1)
            val ms = SystemClock.elapsedRealtime() - t0
            if (r != NativeBridge.DTE_OK) DiagRender(null, ms, null, "render ($r): ${NativeBridge.nativeLastError()}")
            else DiagRender(bmp, ms, NativeBridge.nativePipeStatsJson(), null)
        } finally {
            NativeBridge.nativeClose(t)
        }
    }

    /** Only when the engine exports dte_set_gpu (not in dte.h v1). */
    suspend fun setGpu(on: Boolean): Boolean = withContext(engineThread) {
        NativeBridge.nativeHasSetGpu() && NativeBridge.nativeSetGpu(on) == NativeBridge.DTE_OK
    }

    override fun close() {
        exec.execute {
            if (img != 0L) NativeBridge.nativeClose(img)
            img = 0L
        }
    }

    companion object {
        private const val TAG = "dt-engine"
        private const val SLOTS = 16

        /** Starts darktable. Returns the engine or the reason it could not start. */
        suspend fun create(ctx: Context, data: DataInstaller, useGpu: Boolean): Pair<RealEngine?, String?> {
            val e = RealEngine(ctx.applicationContext, data)
            val err = e.start(useGpu)
            return if (err == null) e to null else { e.exec.shutdown(); null to err }
        }
    }
}
