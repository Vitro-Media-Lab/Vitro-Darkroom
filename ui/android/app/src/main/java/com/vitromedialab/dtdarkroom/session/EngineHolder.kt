package com.vitromedialab.dtdarkroom.session

import android.content.ComponentCallbacks2
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import com.vitromedialab.dtdarkroom.AppInfo
import com.vitromedialab.dtdarkroom.engine.DarkroomEngine
import com.vitromedialab.dtdarkroom.engine.EngineFactory
import com.vitromedialab.dtdarkroom.engine.EngineSelection
import com.vitromedialab.dtdarkroom.engine.ExportFormat
import com.vitromedialab.dtdarkroom.engine.ExportOptions
import com.vitromedialab.dtdarkroom.engine.FakeEngine
import com.vitromedialab.dtdarkroom.engine.RealEngine
import com.vitromedialab.dtdarkroom.engine.WbCoeffs
import com.vitromedialab.dtdarkroom.ui.DarkroomUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process singleton for the darktable engine and the open image's UI state.
 *
 * darktable is started once per process (dte_init cannot run twice), so the engine is not
 * owned by the ViewModel. A recreated Activity/ViewModel attaches to [selection] and to [ui],
 * which still holds the open image, history, module state and the last preview bitmap.
 * EngineService keeps the process alive (foreground) while an image is open.
 */
object EngineHolder {
    private const val TAG = "dt-holder"

    /** Outlives every Activity and ViewModel: engine startup and exports run here. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile var selection: EngineSelection? = null
        private set
    private var starting: Deferred<EngineSelection>? = null
    private var placeholder: FakeEngine? = null

    /** UI state of the open image; the ViewModel's state flow. */
    val ui = MutableStateFlow(DarkroomUi())
    /** launched by the user (not brought back by Android after it killed the app in the background):
     *  start in the library, do not reopen the last darkroom image */
    @Volatile var freshStart = false
    var asShotWb: WbCoeffs? = null
    /** an image asked for before the engine was up */
    var pendingOpen: Uri? = null
    /** options picked in the export sheet while the system "save as" picker is open */
    var pendingExport: ExportOptions? = null

    /** level and wall time of the last onTrimMemory, for diagnostics */
    @Volatile var lastTrim: Pair<Int, Long>? = null
        private set

    val engine: DarkroomEngine? get() = selection?.engine

    /** Starts the engine once per process; later calls return the same result. */
    @Synchronized
    fun start(ctx: Context): Deferred<EngineSelection> {
        val app = ctx.applicationContext
        starting?.let { return it }
        app.registerComponentCallbacks(trimCallbacks)
        return scope.async { EngineFactory.create(app).also { selection = it } }.also { starting = it }
    }

    @Synchronized
    fun placeholder(ctx: Context): FakeEngine = placeholder ?: FakeEngine(ctx.applicationContext).also { placeholder = it }

    private val trimCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            lastTrim = level to System.currentTimeMillis()
            Log.i(TAG, "onTrimMemory $level")
            selection?.engine?.trimMemory(level)
            // the app left the screen or the phone is short of memory: decoded thumbnails go
            // (they come back from disk), which matters most while an export runs in the background
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                runCatching { com.vitromedialab.dtdarkroom.ui.library.Thumbs.dropMemory() }
        }
        override fun onConfigurationChanged(newConfig: Configuration) {}
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() { onTrimMemory(80) }
    }
}

sealed interface ExportState {
    data object Idle : ExportState
    /** progress 0..1, or negative when the engine cannot report it (indeterminate) */
    data class Running(val name: String, val progress: Float, val canCancel: Boolean, val cancelling: Boolean = false) : ExportState
    data class Done(val name: String, val uri: Uri, val mime: String, val where: String,
                    val width: Int, val height: Int, val millis: Long) : ExportState
    data class Failed(val name: String, val message: String) : ExportState
}

/**
 * One export at a time, in the process scope, so it keeps running when the app is in the
 * background or the Activity is gone. EngineService turns [state] into notifications.
 */
object ExportManager {
    val state = MutableStateFlow<ExportState>(ExportState.Idle)
    val running get() = state.value is ExportState.Running
    private var job: Job? = null

    /** A note on disk while an export runs: if the app is gone before the export ends (Android
     *  ended it, the battery died), the next launch can say so instead of leaving the user guessing. */
    private fun marker(ctx: Context) = java.io.File(ctx.filesDir, "export-running.txt")
    private fun mark(ctx: Context, what: String) { runCatching { marker(ctx).writeText(what) } }
    private fun unmark(ctx: Context) { runCatching { marker(ctx).delete() } }

    /** the export a previous run of the app did not finish, once; null if there was none */
    fun takeInterrupted(ctx: Context): String? {
        if (running) return null
        val f = marker(ctx.applicationContext)
        if (!f.isFile) return null
        return runCatching { f.readText().trim().ifEmpty { "export" } }.getOrDefault("export").also { f.delete() }
    }

    /** [dest] null: Pictures/<AppInfo.EXPORT_DIR> through MediaStore; else a document from "save as". */
    fun start(ctx: Context, engine: DarkroomEngine, options: ExportOptions, baseName: String, dest: Uri?): Boolean {
        if (running) return false
        val app = ctx.applicationContext
        // A photo of the library (every photo the darkroom opens is one) is exported the way the
        // library does it: on its own copy of the image, off the darkroom's thread. The darkroom
        // stays usable, and the export hands over between tiles when an edit needs the engine.
        val id = engine.openImageId
        if (id > 0 && com.vitromedialab.dtdarkroom.engine.LibraryEngine.has(com.vitromedialab.dtdarkroom.engine.LibraryNative.CAP_OPEN_ID)
            && com.vitromedialab.dtdarkroom.engine.LibraryEngine.has(com.vitromedialab.dtdarkroom.engine.LibraryNative.CAP_IMAGE)) {
            state.value = ExportState.Running(baseName, 0f, canCancel = true)
            job = EngineHolder.scope.launch {
                val im = runCatching { engine.flushEdits(); com.vitromedialab.dtdarkroom.engine.LibraryEngine.image(id) }.getOrNull()
                if (im == null) { state.value = ExportState.Failed(baseName, "the photo is no longer in the library"); return@launch }
                startBatch(app, listOf(im), options, folder = "", dest = dest, label = baseName, claimed = true)
            }
            return true
        }
        val tiff = options.format == ExportFormat.TIFF16
        val mime = if (tiff) "image/tiff" else "image/jpeg"
        val name = baseName + if (tiff) ".tif" else ".jpg"
        val caps = engine.exportCaps
        state.value = ExportState.Running(name, if (caps.progress) 0f else -1f, caps.cancel)
        mark(app, name)
        EngineService.ensure(app)
        job = EngineHolder.scope.launch {
            val cr = app.contentResolver
            var cleanup: Uri? = null
            // as for the batch export: the CPU stays on with the screen off or the app in the
            // background, thumbnails wait, and the engine gives back what the darkroom view held
            val wake = runCatching {
                (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "dtdarkroom:export").apply { acquire(60 * 60 * 1000L) }
            }.getOrNull()
            val thumbsWerePaused = com.vitromedialab.dtdarkroom.ui.library.Thumbs.paused
            com.vitromedialab.dtdarkroom.ui.library.Thumbs.paused = true
            try {
                val uri = dest ?: withContext(Dispatchers.IO) {
                    cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, mime)
                        put(MediaStore.Images.Media.RELATIVE_PATH, AppInfo.EXPORT_PATH)
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    })
                } ?: error("MediaStore refused the export")
                cleanup = uri
                val pfd = withContext(Dispatchers.IO) { cr.openFileDescriptor(uri, "w") } ?: error("cannot write $uri")
                val progress = { p: Float -> state.update { s -> if (s is ExportState.Running) s.copy(progress = p) else s } }
                runCatching { engine.trimMemory(80) }
                val r = try { engine.export(pfd, options, progress) } catch (t: Throwable) {
                    if (t is CancellationException || t is RealEngine.ExportCancelled) throw t
                    // once more with everything the engine can free (the first try may have run out of memory)
                    android.util.Log.w("dt-export", "export failed, retrying once: ${t.message}")
                    runCatching { pfd.close() }
                    runCatching { engine.trimMemory(80) }
                    val again = withContext(Dispatchers.IO) { cr.openFileDescriptor(uri, "wt") } ?: throw t
                    engine.export(again, options, progress)
                }
                if (dest == null) withContext(Dispatchers.IO) {
                    cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                }
                cleanup = null
                state.value = ExportState.Done(name, uri, mime, if (dest == null) "${AppInfo.EXPORT_PATH}/$name" else name,
                    r.width, r.height, r.millis)
            } catch (ce: CancellationException) {
                state.value = ExportState.Failed(name, "export stopped")
                throw ce
            } catch (t: Throwable) {
                state.value = ExportState.Failed(name,
                    if (t is RealEngine.ExportCancelled) "export cancelled" else "export failed: ${t.message ?: t}")
            } finally {
                cleanup?.let { u ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching {
                            if (dest == null) cr.delete(u, null, null) else DocumentsContract.deleteDocument(cr, u)
                        }
                    }
                }
                com.vitromedialab.dtdarkroom.ui.library.Thumbs.paused = thumbsWerePaused
                runCatching { if (wake?.isHeld == true) wake.release() }
                unmark(app)
            }
        }
        return true
    }

    @Volatile private var batchStop = false

    /**
     * Export [images] one after another to Pictures/<app>/<folder>, each from its own engine handle
     * (the darkroom's image stays as it is). Built to run long and unattended: a wake lock keeps
     * the CPU on with the screen off, the engine's memory is trimmed before every image, a failed
     * image is retried once and then skipped, and the rest go on. darktable tiles each export to
     * the phone's memory budget.
     */
    /** [folder] "": straight into Pictures/<EXPORT_DIR>. [dest]: one image into that document
     *  ("save as"). [label]: shown instead of "1 of 1 · name". [claimed]: the caller already set
     *  the state to Running. */
    fun startBatch(ctx: Context, images: List<com.vitromedialab.dtdarkroom.engine.LibImage>, options: ExportOptions, folder: String,
                   dest: Uri? = null, label: String? = null, claimed: Boolean = false): Boolean {
        if ((running && !claimed) || images.isEmpty()) return false
        val app = ctx.applicationContext
        val tiff = options.format == ExportFormat.TIFF16
        val mime = if (tiff) "image/tiff" else "image/jpeg"
        val ext = if (tiff) ".tif" else ".jpg"
        val n = images.size
        val relative = if (folder.isEmpty()) AppInfo.EXPORT_PATH
            else AppInfo.EXPORT_PATH + "/" + folder.replace(Regex("[^A-Za-z0-9._ -]+"), "-").trim().ifEmpty { "export" }
        batchStop = false
        state.value = ExportState.Running(label ?: "1 of $n", 0f, canCancel = true)
        mark(app, if (n == 1) images[0].displayName else "$n photos")
        EngineService.ensure(app)
        job = EngineHolder.scope.launch(Dispatchers.IO) {
            val cr = app.contentResolver
            val wake = runCatching {
                (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "dtdarkroom:batch-export").apply { acquire(6 * 60 * 60 * 1000L) }
            }.getOrNull()
            val thumbsWerePaused = com.vitromedialab.dtdarkroom.ui.library.Thumbs.paused
            com.vitromedialab.dtdarkroom.ui.library.Thumbs.paused = true
            val failed = ArrayList<String>()
            var lastWhy = ""
            var done = 0
            var last: Uri? = null
            val t0 = android.os.SystemClock.elapsedRealtime()
            val tmp = java.io.File(app.cacheDir, "batch-export$ext")
            try {
                runCatching { EngineHolder.engine?.flushEdits() }   // the darkroom's pending edits belong in the export
                for ((i, im) in images.withIndex()) {
                    if (batchStop) break
                    val base = im.displayName.substringBeforeLast('.')
                    state.value = ExportState.Running(label ?: "${i + 1} of $n  ·  $base", i.toFloat() / n, canCancel = true, cancelling = batchStop)
                    var ok = false
                    var why = ""
                    for (attempt in 1..2) {
                        if (batchStop) break
                        runCatching { com.vitromedialab.dtdarkroom.engine.NativeBridge.nativeTrimMemory(80) }
                        val h = com.vitromedialab.dtdarkroom.engine.LibraryNative.nativeOpenId(im.id)
                        if (h == 0L) { why = "cannot open"; continue }
                        val poll = launch {
                            while (true) {
                                kotlinx.coroutines.delay(400)
                                val p = com.vitromedialab.dtdarkroom.engine.NativeBridge.nativeExportProgress()
                                if (p >= 0) state.update { s -> if (s is ExportState.Running) s.copy(progress = (i + p.toFloat().coerceIn(0f, 1f)) / n) else s }
                            }
                        }
                        val r = try {
                            com.vitromedialab.dtdarkroom.engine.NativeBridge.nativeExport2(h, tmp.absolutePath,
                                if (tiff) com.vitromedialab.dtdarkroom.engine.NativeBridge.FORMAT_TIFF16 else com.vitromedialab.dtdarkroom.engine.NativeBridge.FORMAT_JPEG,
                                options.quality, options.maxLongEdge.coerceAtLeast(0), options.highQualityResampling)
                        } catch (t: Throwable) { why = t.message ?: "$t"; -1 } finally {
                            poll.cancel()
                            runCatching { com.vitromedialab.dtdarkroom.engine.NativeBridge.nativeClose(h) }
                        }
                        if (r == com.vitromedialab.dtdarkroom.engine.NativeBridge.DTE_ECANCELED) { batchStop = true; break }
                        if (r != com.vitromedialab.dtdarkroom.engine.NativeBridge.DTE_OK || !tmp.isFile || tmp.length() == 0L) {
                            if (r >= 0 || why.isEmpty()) why = runCatching { com.vitromedialab.dtdarkroom.engine.NativeBridge.nativeLastError() }.getOrNull() ?: "error $r"
                            continue
                        }
                        // publish only complete files: pending until every byte is written
                        var uri: Uri? = null
                        if (dest != null) {
                            // "save as": into the document the user chose
                            try {
                                cr.openOutputStream(dest, "wt")?.use { o -> tmp.inputStream().use { it.copyTo(o, 1 shl 20) } } ?: error("cannot write the file")
                                last = dest; ok = true
                            } catch (t: Throwable) { why = t.message ?: "$t" }
                            break
                        }
                        try {
                            uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                                put(MediaStore.Images.Media.DISPLAY_NAME, base + ext)
                                put(MediaStore.Images.Media.MIME_TYPE, mime)
                                put(MediaStore.Images.Media.RELATIVE_PATH, relative)
                                put(MediaStore.Images.Media.IS_PENDING, 1)
                            }) ?: error("the phone refused to create the file")
                            cr.openOutputStream(uri, "w")?.use { o -> tmp.inputStream().use { it.copyTo(o, 1 shl 20) } } ?: error("cannot write the file")
                            cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                            last = uri; ok = true
                        } catch (t: Throwable) {
                            why = t.message ?: "$t"
                            uri?.let { u -> runCatching { cr.delete(u, null, null) } }
                        }
                        if (ok) break
                    }
                    tmp.delete()
                    if (ok) done++ else if (!batchStop) { failed += base; lastWhy = why; android.util.Log.w("dt-export", "batch: $base failed: $why") }
                }
                val secs = (android.os.SystemClock.elapsedRealtime() - t0)
                val summary = if (label != null && done == 1) label + ext else buildString {
                    append("$done of $n exported")
                    if (batchStop) append(" (stopped)")
                    if (failed.isNotEmpty()) append(", ${failed.size} failed: ${failed.take(4).joinToString()}${if (failed.size > 4) "…" else ""}")
                }
                val u = last
                state.value = if (u != null) ExportState.Done(summary, u, mime, relative, 0, 0, secs)
                    else ExportState.Failed(label ?: "batch export", if (batchStop) "export stopped" else "export failed: " +
                        (lastWhy.ifEmpty { failed.take(4).joinToString() }))
            } catch (ce: CancellationException) {
                state.value = ExportState.Failed("batch export", "export stopped after $done of $n")
                throw ce
            } catch (t: Throwable) {
                state.value = ExportState.Failed("batch export", "stopped after $done of $n: ${t.message ?: t}")
            } finally {
                tmp.delete()
                com.vitromedialab.dtdarkroom.ui.library.Thumbs.paused = thumbsWerePaused
                runCatching { if (wake?.isHeld == true) wake.release() }
                unmark(app)
            }
        }
        return true
    }

    /** True when the engine took the request (dte_cancel_export present). */
    fun cancel(): Boolean {
        batchStop = true
        val s = state.value as? ExportState.Running ?: return false
        val ok = EngineHolder.engine?.cancelExport() == true
        if (ok) state.value = s.copy(cancelling = true)
        return ok
    }
}
