package com.vitromedialab.dtdarkroom.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Size
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.vitromedialab.dtdarkroom.engine.Backend
import com.vitromedialab.dtdarkroom.engine.Choice
import com.vitromedialab.dtdarkroom.engine.CompareResult
import com.vitromedialab.dtdarkroom.engine.DataInstaller
import com.vitromedialab.dtdarkroom.engine.EngineFactory
import com.vitromedialab.dtdarkroom.engine.GpuCpuCompare
import com.vitromedialab.dtdarkroom.engine.MemoryReport
import com.vitromedialab.dtdarkroom.engine.NativeBridge
import com.vitromedialab.dtdarkroom.engine.RealEngine
import java.io.File
import com.vitromedialab.dtdarkroom.engine.DarkroomEngine
import com.vitromedialab.dtdarkroom.engine.ExportOptions
import com.vitromedialab.dtdarkroom.engine.FakeEngine
import com.vitromedialab.dtdarkroom.engine.HistoryMerge
import com.vitromedialab.dtdarkroom.engine.HistoryState
import com.vitromedialab.dtdarkroom.engine.ImageInfo
import com.vitromedialab.dtdarkroom.engine.ImageSource
import com.vitromedialab.dtdarkroom.engine.InstanceKey
import com.vitromedialab.dtdarkroom.engine.ModuleCatalog
import com.vitromedialab.dtdarkroom.engine.ModuleSchema
import com.vitromedialab.dtdarkroom.engine.ModuleState
import com.vitromedialab.dtdarkroom.engine.NormRect
import com.vitromedialab.dtdarkroom.engine.ParamValue
import com.vitromedialab.dtdarkroom.engine.PreviewChannel
import com.vitromedialab.dtdarkroom.engine.PreviewRequest
import com.vitromedialab.dtdarkroom.engine.TempTint
import com.vitromedialab.dtdarkroom.engine.WbCoeffs
import com.vitromedialab.dtdarkroom.engine.float
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import com.vitromedialab.dtdarkroom.engine.ExportCaps
import com.vitromedialab.dtdarkroom.session.EngineHolder
import com.vitromedialab.dtdarkroom.session.EngineService
import com.vitromedialab.dtdarkroom.session.ExportManager
import com.vitromedialab.dtdarkroom.session.ExportState
import com.vitromedialab.dtdarkroom.session.SessionStore

data class FilmItem(val uri: Uri, val name: String, val thumb: Bitmap? = null)

data class DarkroomUi(
    val image: ImageInfo? = null,
    val pipe: Map<String, ModuleState> = emptyMap(),
    val history: HistoryState = HistoryState.EMPTY,
    val preview: Bitmap? = null,
    val detail: Bitmap? = null,
    val detailRoi: NormRect? = null,
    val renderMillis: Long = 0,
    val activeOp: String? = "spektrafilm",
    val showBefore: Boolean = false,
    val showHistory: Boolean = false,
    val film: List<FilmItem> = emptyList(),
    val currentUri: Uri? = null,
    /** the image being opened (tapped, not on screen yet) */
    val openingUri: Uri? = null,
    val message: String? = null,
    val dynamicChoices: Map<String, List<Choice>> = emptyMap(),
    val engineStarting: Boolean = true,
    val backend: Backend? = null,
    val gpuName: String = "",
    val banner: String? = null,
    val engineDetails: List<String> = emptyList(),
    val diag: DiagUi? = null,
    /** folder the filmstrip came from (restored with the session) */
    val folder: Uri? = null,
    /** view (zoom relative to fit, center in normalized image coords); the viewport applies it
     *  when viewEpoch changes (open, session restore) and reports it back when it settles */
    val viewEpoch: Int = 0,
    val viewZoom: Float = 1f,
    val viewCx: Float = 0.5f,
    val viewCy: Float = 0.5f,
    /** the fit preview / zoomed render on screen does not reflect the latest edit or view yet */
    val renderFit: Boolean = false,
    val renderDetail: Boolean = false,
    /** every module the engine offers, in pipe order */
    val modules: List<ModuleSchema> = ModuleCatalog.all,
    /** modules added from the full list / taken off the active list by him */
    val added: Set<String> = emptySet(),
    val removed: Set<String> = emptySet(),
    /** processed full resolution size of the frame on screen (0 = unknown) */
    val imageW: Int = 0,
    val imageH: Int = 0,
    /** crop aspect lock, pixel w/h; 0 = free */
    val cropRatio: Float = 0f,
) {
    /** darktable's "active modules": on, in his stack (the catalog), or added; last in pipe first */
    val shown: List<ModuleSchema> get() = modules.asReversed().filter { m ->
        m.op !in removed && (pipe[m.op]?.enabled == true || m.op in CATALOG_OPS || m.op in added)
    }
    /** crop editing: its panel is open, so the image shows uncropped with the crop frame on top */
    val cropEditing: Boolean get() = activeOp == "crop" && image != null
}

/** off while the crop frame is edited: the uncropped image, without framing borders */
private val CROP_EDIT_OFF = setOf("crop", "borders")

private val CATALOG_OPS = ModuleCatalog.all.map { it.op }.toSet()

data class DiagUi(
    val vulkanJson: String,
    val memory: MemoryReport,
    val running: Boolean = false,
    val result: CompareResult? = null,
    val testImage: String? = null,
    /** session service, notifications, export, engine v2 symbols, trim */
    val session: List<Pair<String, String>> = emptyList(),
)

/** One zoomed render: [roi] of the image at [w] x [h] output pixels (scale = w / roi width in px). */
data class DetailStage(val roi: NormRect, val w: Int, val h: Int, val background: Boolean = false)

/** Zoomed detail render wanted by the viewport. */
private sealed interface Detail {
    data object Off : Detail
    /** gesture in progress: cancel the in-flight render, keep showing the last one */
    data object Pending : Detail
    /** rendered in order, each drawn as it lands: e.g. 50% preview, viewport, viewport + margin */
    data class Want(val stages: List<DetailStage>) : Detail
}

/** One edit queued for the engine. Applied strictly in order by one worker. */
private sealed interface Edit {
    data class Params(val op: String, val values: Map<String, ParamValue>, val merge: HistoryMerge) : Edit
    data class Enable(val op: String, val on: Boolean) : Edit
    data class Reset(val op: String) : Edit
    data object Undo : Edit
    data object Redo : Edit
    data class Jump(val end: Int) : Edit
    data object Compress : Edit
    data class Preset(val op: String, val name: String) : Edit
    data class Style(val uri: Uri) : Edit
}

class DarkroomViewModel(app: Application) : AndroidViewModel(app) {

    /** The process-wide engine (EngineHolder); a placeholder until EngineFactory has decided. */
    @Volatile var engine: DarkroomEngine = EngineHolder.selection?.engine ?: EngineHolder.placeholder(app)
        private set
    val modules: List<ModuleSchema> get() = _ui.value.modules
    /** darktable's active-module list order: last in pipe at the top. */

    /** lives in EngineHolder: a recreated ViewModel finds the open image, history and last preview */
    private val _ui = EngineHolder.ui
    val ui: StateFlow<DarkroomUi> = _ui.asStateFlow()

    private val edits = Channel<Edit>(Channel.UNLIMITED)
    private val viewport = MutableStateFlow(Size(0, 0))
    private val renderTick = MutableStateFlow(0L)
    private val detailReq = MutableStateFlow<Detail>(Detail.Off)
    /** 0..1 of the render in flight while a frame is out of date; negative = indeterminate */
    val renderProgress = MutableStateFlow(-1f)
    /** share of the detail progress bar done before the current stage, and the current stage's share */
    @Volatile private var chainBase = 0f
    @Volatile private var chainWeight = 1f
    private var asShotWb: WbCoeffs?
        get() = EngineHolder.asShotWb
        set(v) { EngineHolder.asShotWb = v }
    val exportState: StateFlow<ExportState> = ExportManager.state

    init {
        // single writer: params reach the engine in the order the user made them
        viewModelScope.launch {
            for (e in edits) {
                val h = try { when (e) {
                    is Edit.Params -> engine.setParams(InstanceKey(e.op), e.values, e.merge)
                    is Edit.Enable -> engine.setEnabled(InstanceKey(e.op), e.on)
                    is Edit.Reset -> engine.resetModule(InstanceKey(e.op))
                    Edit.Undo -> engine.undo()
                    Edit.Redo -> engine.redo()
                    is Edit.Jump -> engine.jumpTo(e.end)
                    Edit.Compress -> engine.compressHistory()
                    is Edit.Preset -> engine.applyPreset(e.op, e.name).also {
                        _ui.update { u -> u.copy(message = "preset applied: ${e.name.removePrefix("_builtin_").replace("|", " / ")}") }
                    }
                    is Edit.Style -> {
                        val pfd = getApplication<Application>().contentResolver.openFileDescriptor(e.uri, "r")
                            ?: error("cannot read the style file")
                        val (name, h) = engine.applyStyle(pfd)
                        _ui.update { u -> u.copy(message = "style applied: $name") }
                        h
                    }
                } } catch (ce: CancellationException) { throw ce } catch (t: Throwable) {
                    _ui.update { it.copy(message = "engine: ${t.message}") }
                    engine.history()
                }
                syncFromEngine(h)
            }
        }
        // full-frame preview: collectLatest cancels a running render when a
        // newer state arrives; the engine also cancels per channel
        viewModelScope.launch {
            combine(viewport, renderTick, _ui.map { it.showBefore }.distinctUntilChanged(),
                _ui.map { it.cropEditing }.distinctUntilChanged()) { v, _, b, c -> Triple(v, b, c) }
                .collectLatest { (size, before, crop) ->
                    if (size.width <= 0 || _ui.value.image == null) { _ui.update { it.copy(renderFit = false) }; return@collectLatest }
                    val end = if (before) 0 else null
                    _ui.update { it.copy(renderFit = true) }
                    try {
                        val f = engine.renderPreview(PreviewRequest(size.width, size.height, historyEnd = end,
                            disabledOps = if (crop) CROP_EDIT_OFF else emptySet()))
                        _ui.update { it.copy(preview = f.bitmap, renderMillis = f.renderMillis, renderFit = false,
                            imageW = f.fullWidth, imageH = f.fullHeight) }
                    } catch (ce: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw ce
                    } catch (t: Throwable) {
                        _ui.update { it.copy(message = "render failed: ${t.message}", renderFit = false) }
                    }
                }
        }
        // zoomed detail (dte_render zoom > 0, exactly the visible window): same pattern on its own
        // channel. Pending (gesture running) cancels the in-flight render and keeps the last one.
        viewModelScope.launch {
            combine(detailReq, renderTick, _ui.map { it.showBefore }.distinctUntilChanged()) { d, _, b -> d to b }
                .collectLatest { (d, before) ->
                when (d) {
                    Detail.Off -> { _ui.update { it.copy(detail = null, detailRoi = null, renderDetail = false) }; return@collectLatest }
                    Detail.Pending -> { _ui.update { it.copy(renderDetail = true) }; return@collectLatest }
                    is Detail.Want -> Unit
                }
                _ui.update { it.copy(renderDetail = true) }
                // one progress bar for the stages that bring the view up to date: each stage's share
                // follows its edge length (a 50% stage costs about half a full one)
                val fg = d.stages.filter { !it.background }
                val weights = fg.map { kotlin.math.sqrt(it.w.toFloat() * it.h) }
                val total = weights.sum().coerceAtLeast(1f)
                chainBase = 0f; chainWeight = 1f; renderProgress.value = 0f
                try {
                    for ((i, st) in d.stages.withIndex()) {
                        val fi = fg.indexOf(st)
                        if (fi >= 0) { chainBase = weights.take(fi).sum() / total; chainWeight = weights[fi] / total }
                        val f = engine.renderPreview(PreviewRequest(st.w, st.h, roi = st.roi,
                            historyEnd = if (before) 0 else null,
                            channel = PreviewChannel.DETAIL,
                            disabledOps = if (_ui.value.cropEditing) CROP_EDIT_OFF else emptySet()))
                        // the status stays until the view is current; the background margin stage
                        // only replaces the frame when it lands
                        _ui.update { it.copy(detail = f.bitmap, detailRoi = st.roi,
                            renderDetail = d.stages.drop(i + 1).any { s -> !s.background }) }
                    }
                } catch (ce: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw ce
                } catch (t: Throwable) {
                    _ui.update { it.copy(message = "detail render failed: ${t.message}", renderDetail = false) }
                }
            }
        }
        // render status: poll dte_render_progress while a frame is out of date
        viewModelScope.launch {
            _ui.map { it.renderFit || it.renderDetail }.distinctUntilChanged().collectLatest { busy ->
                if (!busy) { renderProgress.value = -1f; return@collectLatest }
                while (true) {
                    val p = engine.renderProgress()
                    val u = _ui.value
                    renderProgress.value = if (u.renderDetail && !u.renderFit && p >= 0f)
                        maxOf(renderProgress.value, chainBase + p.coerceIn(0f, 1f) * chainWeight).coerceAtMost(1f)
                    else p
                    kotlinx.coroutines.delay(100)
                }
            }
        }
        // finished exports: a short in-app message (the notification says the same)
        viewModelScope.launch {
            ExportManager.state.drop(1).collect { s ->
                when (s) {
                    is ExportState.Done -> _ui.update { it.copy(message = "saved to ${s.where}" +
                        (if (s.width > 0) " (${s.width}x${s.height}, ${s.millis / 1000} s)" else " (${s.millis / 1000} s)")) }
                    is ExportState.Failed -> _ui.update { it.copy(message = s.message) }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch {
            val attached = EngineHolder.selection != null
            val sel = EngineHolder.start(app).await()
            engine = sel.engine
            _ui.update {
                it.copy(engineStarting = false, modules = sel.engine.modules(), backend = sel.backend, gpuName = sel.gpuName, banner = sel.banner,
                    engineDetails = sel.details, diag = null, showBefore = false, detail = null, detailRoi = null)
            }
            if (attached) {
                // the engine already runs in this process: keep the open image as it is. The preview
                // bitmap is still in the state; the engine returns its last frame for an unchanged
                // viewport and state, so nothing re-renders.
                val p = EngineHolder.pendingOpen
                if (p != null) { EngineHolder.pendingOpen = null; openUri(p) }
                else if (_ui.value.image != null) syncFromEngine()
                return@launch
            }
            if (sel.backend == Backend.FAKE) {
                _ui.update { it.copy(film = demoRoll()) }
                openUri(demoRoll().first().uri)
            } else {
                val saved = SessionStore.load(app)
                EngineHolder.pendingOpen?.let { EngineHolder.pendingOpen = null; openUri(it) }
                    ?: saved?.takeIf { !EngineHolder.freshStart }?.let { restore(it) }
                // nothing to reopen: the screen shows its empty state with "open photo" (the bundled
                // test raw is for the diagnostics GPU/CPU check only, never opened on its own)
            }
        }
    }

    private fun syncFromEngine(h: HistoryState = engine.history()) {
        _ui.update { it.copy(history = h, pipe = engine.pipeState().associateBy { s -> s.key.op }) }
        renderTick.value++
    }

    // ---------------------------------------------------------------- image

    /** the open in progress: picking another image drops it (taps on the filmstrip must not queue up) */
    private var openJob: kotlinx.coroutines.Job? = null

    fun openUri(uri: Uri) {
        openJob?.cancel()
        _ui.update { it.copy(openingUri = uri) }   // shown at once: the tap registered
        openJob = viewModelScope.launch {
            try { openUriNow(uri) } finally { _ui.update { if (it.openingUri == uri) it.copy(openingUri = null) else it } }
        }
    }

    private suspend fun openUriNow(uri: Uri) {
        if (_ui.value.engineStarting) { EngineHolder.pendingOpen = uri; return }
        keepAccess(uri)
        detailReq.value = Detail.Off   // zoomed renders of the image being left are wasted work
        if (open(uri, uri, null)) _ui.update { it.copy(viewEpoch = it.viewEpoch + 1, viewZoom = 1f, viewCx = 0.5f, viewCy = 0.5f) }
    }

    /** SAF grants end with the process unless taken: keep them so a restored session can reopen. */
    private fun keepAccess(uri: Uri) {
        if (uri.scheme == "content") runCatching {
            getApplication<Application>().contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** After the process was killed: the saved image (from the private copy when it is still there),
     *  its edits from the saved XMP, the folder and the view. */
    /** the photo of the last session, when none is open (the library's darkroom button) */
    fun restoreLast() {
        if (_ui.value.image != null || openJob?.isActive == true) return
        SessionStore.load(getApplication())?.let { restore(it) }
    }

    private fun restore(s: SessionStore.Saved) = viewModelScope.launch {
        val app = getApplication<Application>()
        val cached = File(File(app.cacheDir, "open"), s.name)
        val src = if (cached.isFile && cached.length() > 0) Uri.fromFile(cached) else s.uri
        val xmp = SessionStore.xmp(app).takeIf { it.isFile && it.length() > 0 }
        if (!open(src, s.uri, xmp)) { _ui.update { it.copy(message = "could not reopen ${s.name}: open it again") }; return@launch }
        _ui.update { it.copy(viewEpoch = it.viewEpoch + 1, viewZoom = s.zoom, viewCx = s.cx, viewCy = s.cy,
            activeOp = s.activeOp ?: it.activeOp, message = "reopened ${s.name}") }
        s.folder?.let { loadFolder(it, openFirst = false) }
    }

    /** Opens [src] (shown as [shown]), then applies [xmp] when given. False on failure. */
    private suspend fun open(src: Uri, shown: Uri, xmp: File?): Boolean {
        try {
            val info = engine.open(ImageSource.FromUri(src))
            xmp?.let { f ->
                runCatching { engine.importXmp(android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY)) }
                    .onFailure { e -> _ui.update { it.copy(message = "saved edits not restored: ${e.message}") } }
            }
            val choices = mapOf(
                "spektrafilm.film_hash" to engine.dynamicChoices("spektrafilm", "film_hash"),
                "spektrafilm.paper_hash" to engine.dynamicChoices("spektrafilm", "paper_hash"),
            )
            asShotWb = engine.pipeState().firstOrNull { it.key.op == "temperature" }?.params?.let {
                WbCoeffs(it.float("red"), it.float("green"), it.float("blue"), it.float("various"))
            }
            _ui.update { it.copy(image = info, currentUri = shown, dynamicChoices = choices, detail = null, detailRoi = null) }
            detailReq.value = Detail.Off
            syncFromEngine()
            return true
        } catch (ce: CancellationException) { throw ce } catch (e: Exception) {
            _ui.update { it.copy(message = "could not open: ${e.message}") }
            return false
        }
    }

    fun openFolder(tree: Uri) = viewModelScope.launch { keepAccess(tree); loadFolder(tree, openFirst = true) }

    private suspend fun loadFolder(tree: Uri, openFirst: Boolean) {
        val items = withContext(Dispatchers.IO) { runCatching { listFolder(tree) }.getOrDefault(emptyList()) }
        if (items.isEmpty()) { if (openFirst) _ui.update { it.copy(message = "no images in that folder") }; return }
        _ui.update { it.copy(film = items, folder = tree) }
        if (openFirst) openUri(items.first().uri)
        withContext(Dispatchers.IO) {
            items.forEachIndexed { i, item ->
                val t = runCatching {
                    getApplication<Application>().contentResolver.loadThumbnail(item.uri, Size(240, 240), null)
                }.getOrNull()
                if (t != null) _ui.update { u -> u.copy(film = u.film.toMutableList().also { l -> if (i < l.size) l[i] = item.copy(thumb = t) }) }
            }
        }
    }

    private fun listFolder(tree: Uri): List<FilmItem> {
        val exts = setOf("arw", "dng", "nef", "cr2", "cr3", "raf", "orf", "rw2", "pef", "srw",
            "jpg", "jpeg", "png", "heic", "heif", "tif", "tiff", "avif", "jxl")
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = ArrayList<FilmItem>()
        getApplication<Application>().contentResolver.query(children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                if (name.substringAfterLast('.', "").lowercase() !in exts) continue
                out += FilmItem(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), name)
            }
        }
        return out.sortedBy { it.name }
    }

    private fun demoRoll() = (1..8).map { i ->
        val name = "DSC0%04d.ARW".format(1180 + i * 7)
        FilmItem(Uri.parse("fake://scene/$name"), name)
    }

    // ---------------------------------------------------------------- edits

    fun setActive(op: String?) = _ui.update { it.copy(activeOp = if (it.activeOp == op) null else op) }

    /** From the full module list: switch it on (darktable defaults) and open its panel. */
    fun addModule(op: String) {
        _ui.update { it.copy(added = it.added + op, removed = it.removed - op, activeOp = op) }
        if (_ui.value.pipe[op]?.enabled != true) toggleEnabled(op)
    }

    /** crop frame from the overlay (normalized, in the image before crop) */
    fun setCrop(r: NormRect) = setParams("crop", mapOf("cx" to ParamValue.F(r.left), "cy" to ParamValue.F(r.top),
        "cw" to ParamValue.F(r.right), "ch" to ParamValue.F(r.bottom)), HistoryMerge.NEW_ITEM)

    /** Lock the crop aspect (0 = free) and fit the frame to it around its current center. */
    fun setCropRatio(ratio: Float) {
        _ui.update { it.copy(cropRatio = ratio) }
        if (ratio <= 0f) return
        val u = _ui.value
        val aspect = if (u.imageW > 0 && u.imageH > 0) u.imageW.toFloat() / u.imageH
            else u.preview?.let { it.width.toFloat() / it.height } ?: return
        val p = u.pipe["crop"]?.params
        val c = androidx.compose.ui.geometry.Offset(
            ((p?.float("cx", 0f) ?: 0f) + (p?.float("cw", 1f) ?: 1f)) / 2f,
            ((p?.float("cy", 0f) ?: 0f) + (p?.float("ch", 1f) ?: 1f)) / 2f)
        setCrop(fitRatio(c, ratio, aspect))
    }

    /** Off and off the active list (it stays in the full list, and in darktable's history). */
    fun removeModule(op: String) {
        if (_ui.value.pipe[op]?.enabled == true) toggleEnabled(op)
        _ui.update { it.copy(added = it.added - op, removed = it.removed + op, activeOp = null) }
    }

    fun setParam(op: String, name: String, value: ParamValue, merge: HistoryMerge = HistoryMerge.MERGE_WITH_TOP) =
        setParams(op, mapOf(name to value), merge)

    fun setParams(op: String, edit: Map<String, ParamValue>, merge: HistoryMerge = HistoryMerge.MERGE_WITH_TOP) {
        // color calibration: keep x, y and temperature in step with the illuminant, as darkroom does
        val values = if (op == "channelmixerrgb")
            com.vitromedialab.dtdarkroom.engine.Illuminants.syncEdit(_ui.value.pipe[op]?.params ?: emptyMap(), edit,
                engine.colorCalDefaults?.let { d -> d["x"]?.let { _ -> d.float("x") to d.float("y") } })
        else edit
        // optimistic local update so controls track the finger without waiting
        _ui.update { u ->
            val cur = u.pipe[op] ?: return@update u
            u.copy(pipe = u.pipe + (op to cur.copy(params = cur.params + values, enabled = true)))
        }
        markStale()
        edits.trySend(Edit.Params(op, values, merge))
    }

    fun toggleEnabled(op: String) {
        val schema = modules.firstOrNull { it.op == op } ?: return
        if (schema.alwaysOn) return
        val on = !(_ui.value.pipe[op]?.enabled ?: false)
        _ui.update { u -> u.pipe[op]?.let { u.copy(pipe = u.pipe + (op to it.copy(enabled = on))) } ?: u }
        markStale()
        edits.trySend(Edit.Enable(op, on))
    }

    fun resetModule(op: String) { markStale(); edits.trySend(Edit.Reset(op)) }
    fun undo() { markStale(); edits.trySend(Edit.Undo) }
    fun redo() { markStale(); edits.trySend(Edit.Redo) }
    fun jumpTo(end: Int) { markStale(); edits.trySend(Edit.Jump(end)) }
    fun compress() { markStale(); edits.trySend(Edit.Compress) }

    /** An edit is on its way: the frames on screen are out of date until the renders land. */
    private fun markStale() {
        if (_ui.value.image == null) return
        val zoomed = detailReq.value != Detail.Off
        _ui.update { it.copy(renderFit = true, renderDetail = it.renderDetail || zoomed) }
    }

    // white balance helpers (temperature/tint are a view of the coefficients)
    fun tempTint(): TempTint? = _ui.value.pipe["temperature"]?.params?.let {
        engine.wbCoeffsToTempTint(WbCoeffs(it.float("red"), it.float("green"), it.float("blue"), it.float("various")))
    }
    fun asShotTempTint(): TempTint? = asShotWb?.let { engine.wbCoeffsToTempTint(it) }
    fun setTempTint(tt: TempTint) {
        val c = engine.tempTintToWbCoeffs(tt)
        setParams("temperature", mapOf("red" to ParamValue.F(c.red), "green" to ParamValue.F(c.green),
            "blue" to ParamValue.F(c.blue)))
    }

    // ---------------------------------------------------------------- view

    fun setViewport(w: Int, h: Int) { if (w > 0 && h > 0) viewport.value = Size(w, h) }
    fun setBefore(b: Boolean) { if (b != _ui.value.showBefore) { markStale(); _ui.update { it.copy(showBefore = b) } } }
    /** the viewport settled: remembered for the session */
    fun setView(zoom: Float, cx: Float, cy: Float) = _ui.update { it.copy(viewZoom = zoom, viewCx = cx, viewCy = cy) }

    /** Activity ON_STOP: save the session (XMP + view) and let darktable drop what it can. In the
     *  process scope, so it finishes even if the Activity goes away. */
    fun onStop() {
        val app = getApplication<Application>()
        val u = _ui.value
        val eng = engine
        val info = u.image
        val uri = u.currentUri
        val save = info != null && uri != null && u.backend != Backend.FAKE
        EngineHolder.scope.launch {
            runCatching { eng.flushEdits() }   // pending edits and the sidecar next to the file
            if (save) runCatching {
                SessionStore.save(app, eng, SessionStore.Saved(uri!!, info!!.displayName, u.folder,
                    u.viewZoom, u.viewCx, u.viewCy, u.activeOp))
            }.onFailure { android.util.Log.w("dt-session", "save: ${it.message}") }
            eng.trimMemory(20) // ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        }
    }
    /** Zoomed renders for the view, in order (empty = back to fit). A new call supersedes the chain. */
    fun requestDetail(stages: List<DetailStage>) {
        val ok = stages.filter { it.w > 0 && it.h > 0 }
        detailReq.value = if (ok.isEmpty()) Detail.Off else Detail.Want(ok)
    }
    /** The view is moving: stop the zoomed render in flight; a new one follows when it settles. */
    fun detailPending() { if (detailReq.value != Detail.Off) detailReq.value = Detail.Pending }
    fun toggleHistory() = _ui.update { it.copy(showHistory = !it.showHistory) }
    fun showMessage(m: String) = _ui.update { it.copy(message = m) }
    fun consumeMessage() = _ui.update { it.copy(message = null) }

    // ---------------------------------------------------------------- output

    fun exportCaps(): ExportCaps = engine.exportCaps

    /** Export into Pictures/dt-darkroom (MediaStore, no permission needed), in the background. */
    fun exportToPictures(options: ExportOptions) = startExport(options, null)

    /** Remember the sheet's options while the system "save as" picker is open. */
    fun prepareDocumentExport(options: ExportOptions) { EngineHolder.pendingExport = options }

    fun exportToDocument(target: Uri) {
        val o = EngineHolder.pendingExport ?: ExportOptions(maxLongEdge = 4096, highQualityResampling = false)
        EngineHolder.pendingExport = null
        startExport(o, target)
    }

    private fun startExport(options: ExportOptions, dest: Uri?) {
        if (_ui.value.image == null) { _ui.update { it.copy(message = "no image open") }; return }
        val base = _ui.value.image?.displayName?.substringBeforeLast('.') ?: "export"
        if (!ExportManager.start(getApplication(), engine, options, base, dest))
            _ui.update { it.copy(message = "an export is already running") }
    }

    fun cancelExport() {
        if (!ExportManager.cancel()) _ui.update { it.copy(message = "this engine build cannot cancel an export") }
    }

    /** Close the image: frees darktable's buffers and ends the session service. */
    fun closeImage() = viewModelScope.launch {
        if (ExportManager.running) {
            _ui.update { it.copy(message = "the image closes when the export finishes") }
            ExportManager.state.first { it !is ExportState.Running }
        }
        runCatching { engine.closeImage() }
        SessionStore.clear(getApplication())
        detailReq.value = Detail.Off
        _ui.update {
            it.copy(image = null, preview = null, detail = null, detailRoi = null, history = HistoryState.EMPTY,
                pipe = emptyMap(), currentUri = null, showBefore = false)
        }
    }

    // ---------------------------------------------------------------- notifications

    /** True once (first image opened) when Android 13+ needs the notification permission asked. */
    fun shouldAskNotifications(): Boolean {
        val app = getApplication<Application>()
        if (Build.VERSION.SDK_INT < 33 ||
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return false
        val prefs = app.getSharedPreferences("dt-darkroom", 0)
        if (prefs.getBoolean("asked_notifications", false)) return false
        prefs.edit().putBoolean("asked_notifications", true).apply()
        return true
    }

    fun onNotificationPermission(granted: Boolean) {
        if (!granted) _ui.update {
            it.copy(message = "notifications off: everything still works, export progress shows in the app only")
        }
    }

    // ---------------------------------------------------------------- diagnostics

    fun openDiagnostics() {
        val app = getApplication<Application>()
        val vk = if (NativeBridge.loadJni()) runCatching { NativeBridge.nativeVulkanReport() }.getOrElse { "{\"error\":\"${it.message}\"}" }
            else "{\"error\":\"libdtjni not packaged: ${NativeBridge.jniError}\"}"
        val test = DataInstaller(app).assetDir.listFiles()?.firstOrNull { it.name.startsWith("test-image") }
        _ui.update { it.copy(diag = DiagUi(vk, MemoryReport.read(app), testImage = test?.name, session = sessionReport())) }
    }

    private fun sessionReport(): List<Pair<String, String>> {
        val app = getApplication<Application>()
        val out = ArrayList<Pair<String, String>>()
        out += "saved session" to (SessionStore.load(app)?.let { "${it.name}, zoom ${"%.2f".format(it.zoom)}" } ?: "none")
        out += "export service" to ((if (EngineService.running.value) "running (foreground, export)" else "stopped") +
            (EngineService.lastError?.let { "; last error: $it" } ?: ""))
        out += "notifications" to (if (EngineService.canPost(app)) "allowed" else "off (the app works without them)")
        out += "open image" to (_ui.value.image?.displayName ?: "none")
        out += "export" to when (val s = ExportManager.state.value) {
            ExportState.Idle -> "idle"
            is ExportState.Running -> "${s.name}: " + (if (s.progress < 0) "running (no progress report)" else "${(s.progress * 100).toInt()}%") +
                (if (s.cancelling) ", cancelling" else "")
            is ExportState.Done -> "last: ${s.where} ${s.width}x${s.height} in ${s.millis / 1000} s"
            is ExportState.Failed -> "last: ${s.message}"
        }
        (engine as? RealEngine)?.let { r ->
            val c = r.caps
            fun yn(bit: Int) = if (c and bit != 0) "yes" else "no"
            out += "dte v2 symbols" to "export2 ${yn(NativeBridge.CAP_EXPORT2)}, export_progress ${yn(NativeBridge.CAP_EXPORT_PROGRESS)}, " +
                "cancel_export ${yn(NativeBridge.CAP_CANCEL_EXPORT)}, trim_memory ${yn(NativeBridge.CAP_TRIM_MEMORY)}"
        }
        // why Android ended the app the last times (a low memory kill leaves no crash report)
        if (android.os.Build.VERSION.SDK_INT >= 30) runCatching {
            val am = app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val exits = am.getHistoricalProcessExitReasons(app.packageName, 0, 3)
            out += "last app exits" to if (exits.isEmpty()) "none recorded" else exits.joinToString("  |  ") { e ->
                val why = when (e.reason) {
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "killed: phone out of memory"
                    android.app.ApplicationExitInfo.REASON_CRASH -> "crash"
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                    android.app.ApplicationExitInfo.REASON_ANR -> "not responding"
                    android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by signal ${e.status}"
                    android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by you"
                    android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "force stopped"
                    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "killed: used too much"
                    android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "exited itself"
                    android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "app update"
                    else -> "reason ${e.reason}"
                }
                "${com.vitromedialab.dtdarkroom.crash.CrashReporter.stamp(e.timestamp)} $why (${e.rss / 1024} MB)" +
                    (e.description?.let { " $it" } ?: "")
            }
        }
        out += "last onTrimMemory" to (EngineHolder.lastTrim?.let { (lvl, t) ->
            "level $lvl, ${(System.currentTimeMillis() - t) / 1000} s ago" } ?: "none yet")
        return out
    }

    fun closeDiagnostics() = _ui.update { it.copy(diag = null) }

    /** GPU vs CPU render of the bundled test image, or of the current image if none is bundled. */
    fun runGpuCpuCompare() = viewModelScope.launch {
        val app = getApplication<Application>()
        val real = engine as? RealEngine ?: run {
            _ui.update { it.copy(message = "needs the real engine (currently ${_ui.value.backend?.label})") }; return@launch
        }
        val image = DataInstaller(app).assetDir.listFiles()?.firstOrNull { it.name.startsWith("test-image") }
            ?: File(app.cacheDir, "open").listFiles()?.firstOrNull { !it.name.endsWith(".part") }
            ?: run { _ui.update { it.copy(message = "no test image packaged and no image open") }; return@launch }
        _ui.update { u -> u.copy(diag = u.diag?.copy(running = true, result = null)) }
        val r = runCatching { GpuCpuCompare.run(app, real, image, 1024, 1024) }
            .getOrElse { CompareResult(image.name, 0, 0, null, null, null, null, null, it.message ?: it.toString()) }
        _ui.update { u -> u.copy(diag = u.diag?.copy(running = false, result = r, memory = MemoryReport.read(app))) }
    }

    // ---------------------------------------------------------------- presets and styles

    val features get() = engine.features

    suspend fun presets(op: String): List<com.vitromedialab.dtdarkroom.engine.ModulePreset> =
        runCatching { engine.presets(op) }.getOrDefault(emptyList())

    fun applyPreset(op: String, name: String) { markStale(); edits.trySend(Edit.Preset(op, name)) }

    fun applyStyle(uri: Uri) {
        if (!engine.features.styles) { showMessage("this engine build has no styles yet"); return }
        markStale(); edits.trySend(Edit.Style(uri))
    }

    /** Current edit as a .dtstyle (named after the image) at [target]. */
    fun saveStyle(target: Uri) = viewModelScope.launch {
        if (!engine.features.styles) { showMessage("this engine build has no styles yet"); return@launch }
        val name = _ui.value.image?.displayName?.substringBeforeLast('.') ?: com.vitromedialab.dtdarkroom.AppInfo.NAME
        val pfd = getApplication<Application>().contentResolver.openFileDescriptor(target, "w") ?: return@launch
        runCatching { engine.saveStyle(pfd, name) }
            .onSuccess { showMessage("style saved: $name") }
            .onFailure { e -> showMessage(e.message ?: "style save failed") }
    }

    fun exportXmp(target: Uri) = viewModelScope.launch {
        val pfd = getApplication<Application>().contentResolver.openFileDescriptor(target, "w") ?: return@launch
        runCatching { engine.exportXmp(pfd) }
            .onSuccess { _ui.update { it.copy(message = "XMP written") } }
            .onFailure { e -> _ui.update { it.copy(message = "XMP failed: ${e.message}") } }
    }

    fun importXmp(source: Uri) = viewModelScope.launch {
        val pfd = getApplication<Application>().contentResolver.openFileDescriptor(source, "r") ?: return@launch
        runCatching { engine.importXmp(pfd) }
            .onSuccess { h -> syncFromEngine(h) }
            .onFailure { e -> _ui.update { it.copy(message = e.message ?: "XMP import failed") } }
    }

    /** The engine belongs to the process (EngineHolder), not to this ViewModel: nothing to close. */
    override fun onCleared() {}
}
