package com.vitromedialab.dtdarkroom.ui.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.vitromedialab.dtdarkroom.engine.LibImage
import com.vitromedialab.dtdarkroom.engine.LibraryEngine
import com.vitromedialab.dtdarkroom.engine.LibraryNative
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Thumbnails for the lighttable, the loupe and the darkroom filmstrip.
 *
 *  - disk: cacheDir/thumbs/<ThumbKey.fileName>, written by dte_lib_thumbnail; a new history of
 *    an image replaces its older files of the same size
 *  - memory: an LRU of decoded bitmaps, by file name
 *  - generation: one engine thread; the request that came on screen last goes first (a fling
 *    leaves a long queue: what the user looks at now wins), requests whose tiles scrolled away
 *    are dropped (their coroutine is cancelled), and a roll's remaining thumbnails are filled in
 *    behind them while nothing else waits ([prefetch]; paused while the darkroom renders)
 *  - without dte_lib_thumbnail: MediaStore's thumbnail of the file (the unedited look)
 */
object Thumbs {
    private const val TAG = "dt-thumbs"
    /** grid tile thumbnails (long edge) */
    const val GRID_EDGE = 400
    /** every size the grid asks for (3+, 2 and 1 columns) */
    private val EDGES = intArrayOf(400, 640, 1024)
    private const val DISK_LIMIT = 600L shl 20
    private const val FULL_KEEP = 6
    /** loupe zoom: a quick first source, then the sharp one (long edge) */
    const val ZOOM_QUICK = 1600
    const val ZOOM_SHARP = 3072

    private lateinit var app: Context
    lateinit var stamps: EditStamps
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val decodeIo = Dispatchers.IO.limitedParallelism(3)

    private val mem: LruCache<String, Bitmap> by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024 / 8).coerceAtMost(112L * 1024).toInt()
        object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount / 1024
        }
    }

    @Synchronized
    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        stamps = EditStamps(File(app.filesDir, "library/stamps.txt"))
        scope.launch { worker() }
        scope.launch {
            // after an export: the tiles on screen ask again for the thumbnails they did not get
            var was = false
            com.vitromedialab.dtdarkroom.session.ExportManager.state.collect { s ->
                val now = s is com.vitromedialab.dtdarkroom.session.ExportState.Running
                if (was && !now) refresh.value++
                was = now
            }
        }
        scope.launch(Dispatchers.IO) { trimDisk() }
    }

    private fun dir() = File(app.cacheDir, "thumbs")
    private fun fullDir() = File(app.cacheDir, "thumbs-full")

    /** the key of [img]'s thumbnail at [edge] with its current history stamp */
    fun key(img: LibImage, edge: Int, stamp: Long = stamps[img.id]) = ThumbKey.of(img, stamp, edge)

    fun peek(key: ThumbKey): Bitmap? = mem.get(key.fileName)

    /** paused: background filling waits (the darkroom is rendering) */
    @Volatile var paused = false
        set(v) { field = v; if (!v) wake.trySend(Unit) }

    // ------------------------------------------------------------------ loading

    /** Bitmap of [key] for [img], decoded to about [edge] px. Suspends while it is generated;
     *  cancelling the caller (tile scrolled away) drops the request if it has not started.
     *  [generate] false: only what is cached already (no engine work, e.g. for the darkroom). */
    suspend fun load(img: LibImage, key: ThumbKey, generate: Boolean = true): Bitmap? {
        mem.get(key.fileName)?.let { return it }
        // unedited: Android's own thumbnail (what every gallery shows; cached by the system, fast).
        // Only edited images need darktable to render one.
        val f = File(dir(), key.fileName)
        if (!img.altered) {
            // drives outside the phone's own storage (USB, card reader): Android makes these slowly or
            // not at all, so the first result is kept on the phone and read from there afterwards
            val away = !img.path.startsWith("/storage/emulated/")
            if (away && withContext(decodeIo) { f.isFile && f.length() > 0 })
                withContext(decodeIo) { decode(f, key.edge) }?.let { mem.put(key.fileName, it); return it }
            withContext(decodeIo) { MediaScan.thumbnailByPath(app, img.path, key.edge) }?.let { b ->
                mem.put(key.fileName, b)
                if (away) scope.launch(decodeIo) { save(b, f) }
                return b
            }
        }
        val file = if (withContext(decodeIo) { f.isFile && f.length() > 0 }) f
            else if (!generate) return null
            else if (LibraryEngine.has(LibraryNative.CAP_THUMBNAIL)) generate(img, key, f) else null
        val bmp = if (file != null) withContext(decodeIo) { decode(file, key.edge) }
            else withContext(decodeIo) { MediaScan.thumbnailByPath(app, img.path, key.edge) }
        bmp?.let { mem.put(key.fileName, it) }
        return bmp
    }

    /** goes up when thumbnails that were held back (an export was running) can be made again */
    val refresh = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** decoded thumbnails out of memory; they are read from disk again when shown */
    fun dropMemory() {
        mem.evictAll()
        standIns.evictAll()
    }

    private fun save(b: Bitmap, f: File) {
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            if (!tmp.renameTo(f)) tmp.delete()
        }
    }

    /** stand-ins by image id, shown while the real thumbnail is made */
    private val standIns = object : LruCache<Int, Bitmap>(24 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.allocationByteCount / 1024
    }

    /**
     * Something to show at once while [key] is still being made, never engine work: the same
     * picture at another size, the image's previous edit, Android's thumbnail of the file, or the
     * small preview stored inside the file. An edited photo may show its unedited look for a moment.
     */
    suspend fun standIn(img: LibImage, key: ThumbKey): Bitmap? {
        for (e in EDGES) if (e != key.edge) mem.get(key.copy(edge = e).fileName)?.let { return it }
        // an unedited photo on the phone's own storage gets its real thumbnail just as fast
        if (!img.altered && img.path.startsWith("/storage/emulated/")) return null
        standIns.get(img.id)?.let { return it }
        val b = withContext(decodeIo) {
            val older = dir().listFiles { _, n -> n.startsWith(key.prefix) && n.endsWith(".jpg") }
                ?.maxByOrNull { it.lastModified() }
            older?.let { decode(it, minOf(key.edge, GRID_EDGE)) }
                ?: (if (img.altered) MediaScan.thumbnailByPath(app, img.path, GRID_EDGE) else null)
                ?: embedded(img.path)
        }
        b?.let { standIns.put(img.id, it) }
        return b
    }

    /** the small JPEG inside the file's EXIF data (reads only the header: quick even over USB) */
    private fun embedded(path: String): Bitmap? = runCatching {
        val ex = android.media.ExifInterface(path)
        val t = ex.thumbnailBitmap ?: return@runCatching null
        val deg = when (ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg == 0f) t
        else Bitmap.createBitmap(t, 0, 0, t.width, t.height, android.graphics.Matrix().apply { postRotate(deg) }, true)
    }.getOrNull()

    /** a decoded thumbnail file, sampled down to about [edge] px on its long side */
    private fun decode(f: File, edge: Int): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, o)
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= edge) sample *= 2
        BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /** drop memory and disk copies of [ids] (removed images) */
    fun forget(ids: Collection<Int>) {
        val pre = ids.map { "${it}_" }
        mem.snapshot().keys.filter { k -> pre.any { k.startsWith(it) } }.forEach { mem.remove(it) }
        ids.forEach { stamps.remove(it); standIns.remove(it) }
        scope.launch(Dispatchers.IO) {
            dir().listFiles()?.filter { f -> pre.any { f.name.startsWith(it) } }?.forEach { it.delete() }
        }
    }

    // ------------------------------------------------------------------ 100% source for the loupe

    /**
     * A file to read pixels at 100% from: the original for an unedited JPEG/PNG/TIFF (no engine
     * work), else a full size engine render (embedded preview for unedited raws), cached for the
     * last few images.
     */
    /** [quick]: the fastest source worth zooming into (a raw's embedded preview, a small render of
     *  an edit); else the sharp one. The sharp one is returned for [quick] too once it exists. */
    suspend fun fullSource(img: LibImage, quick: Boolean = false): File? {
        if (img.isLdr && !img.altered && img.path.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "webp")) {
            val f = File(img.path)
            // the region decoder ignores EXIF orientation: only upright originals are read directly
            val upright = withContext(Dispatchers.IO) {
                f.canRead() && runCatching {
                    android.media.ExifInterface(f.absolutePath).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL) in setOf(android.media.ExifInterface.ORIENTATION_NORMAL,
                        android.media.ExifInterface.ORIENTATION_UNDEFINED)
                }.getOrDefault(false)
            }
            if (upright) return f
        }
        if (!LibraryEngine.has(LibraryNative.CAP_THUMBNAIL)) return null
        // edits and raws are darktable renders: capped (a 61 MP render takes minutes and over 1 GB).
        // An unedited raw at ZOOM_QUICK is its embedded preview, no render at all.
        val whole = maxOf(img.width, img.height).takeIf { it > 0 } ?: 8192
        val sharp = if (img.altered || !img.isLdr) minOf(whole, ZOOM_SHARP) else whole
        val sharpKey = key(img, sharp)
        val sharpFile = File(fullDir(), sharpKey.fileName)
        if (withContext(Dispatchers.IO) { sharpFile.isFile && sharpFile.length() > 0 }) return sharpFile
        val edge = if (quick) minOf(sharp, ZOOM_QUICK) else sharp
        val key = key(img, edge)
        val f = File(fullDir(), key.fileName)
        if (withContext(Dispatchers.IO) { f.isFile && f.length() > 0 }) return f
        val out = generate(img, key, f) ?: return null
        withContext(Dispatchers.IO) {
            fullDir().listFiles()?.sortedByDescending { it.lastModified() }?.drop(FULL_KEEP)?.forEach { it.delete() }
        }
        return out
    }

    // ------------------------------------------------------------------ generation queue

    private class Job(val name: String, val img: LibImage, val key: ThumbKey, val out: File) {
        val done = CompletableDeferred<File?>()
        var waiters = 0
        var prefetch = false
        var started = false
    }

    private val lock = Any()
    /** insertion order = request order; re-requests move to the end */
    private val pending = LinkedHashMap<String, Job>()
    private val running = HashMap<String, Job>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** files the engine could not make this session: not asked again (the fallback shows) */
    private val failed = HashSet<String>()

    private suspend fun generate(img: LibImage, key: ThumbKey, out: File): File? {
        val name = out.absolutePath
        if (synchronized(lock) { name in failed }) return null
        // an export has the engine: no renders for thumbnails meanwhile (they would stall it and
        // need its memory twice). The tile keeps its stand-in and gets the real one afterwards.
        if (com.vitromedialab.dtdarkroom.session.ExportManager.running) return null
        val job = synchronized(lock) {
            running[name] ?: (pending.remove(name) ?: Job(name, img, key, out)).also { pending[name] = it }
        }.also { synchronized(lock) { it.waiters++ } }
        wake.trySend(Unit)
        try {
            return job.done.await()
        } finally {
            synchronized(lock) {
                job.waiters--
                if (job.waiters <= 0 && !job.started && !job.prefetch) pending.remove(name)
            }
        }
    }

    /** queue thumbnails of [images] at [edge] behind everything on screen; replaces the last prefetch */
    fun prefetch(images: List<LibImage>, edge: Int = GRID_EDGE) {
        if (!LibraryEngine.has(LibraryNative.CAP_THUMBNAIL)) return
        // only edited images get engine thumbnails; the rest come from Android when shown
        val keys = images.filter { it.altered }.map { it to key(it, edge) }
        scope.launch(Dispatchers.IO) {
            val missing = keys.filter { (_, k) -> !File(dir(), k.fileName).isFile }
            synchronized(lock) {
                pending.values.removeAll { it.prefetch && it.waiters <= 0 && !it.started }
                for ((img, k) in missing) {
                    val out = File(dir(), k.fileName)
                    if (out.absolutePath in failed) continue
                    val j = pending[out.absolutePath] ?: Job(out.absolutePath, img, k, out).also { pending[out.absolutePath] = it }
                    j.prefetch = true
                }
            }
            wake.trySend(Unit)
        }
    }

    fun cancelPrefetch() = synchronized(lock) { pending.values.removeAll { it.prefetch && it.waiters <= 0 && !it.started } }

    private fun next(): Job? = synchronized(lock) {
        val pick = pending.values.lastOrNull { it.waiters > 0 }
            ?: if (!paused) pending.values.firstOrNull { it.prefetch } else null
        if (pick != null) { pending.remove(pick.name); pick.started = true; running[pick.name] = pick }
        pick
    }

    private suspend fun worker() {
        while (true) {
            wake.receive()
            while (true) {
                // An export has the engine to itself: nothing here may render through it (each
                // render would make the export stand aside, and need its memory a second time).
                // Whoever waits gets "not now" and keeps its stand-in; refresh() brings them back.
                if (com.vitromedialab.dtdarkroom.session.ExportManager.running) {
                    val waiting = synchronized(lock) { pending.values.toList().also { pending.clear() } }
                    waiting.forEach { it.done.complete(null) }
                    break
                }
                val job = next() ?: break
                val ok = runCatching {
                    job.out.isFile && job.out.length() > 0 ||
                        LibraryEngine.thumbnail(job.img.id, job.key.edge, job.out)
                }.getOrElse { Log.w(TAG, "thumbnail ${job.img.id}: ${it.message}"); false }
                if (ok && job.out.parentFile == dir()) withContext(Dispatchers.IO) {
                    // the same image and size with an older history: stale now
                    dir().listFiles { _, n -> n.startsWith(job.key.prefix) && job.key.isOlderVersion(n) }?.forEach { it.delete() }
                }
                synchronized(lock) { running.remove(job.name); if (!ok) failed += job.name }
                job.done.complete(if (ok) job.out else null)
            }
        }
    }

    private fun trimDisk() {
        val files = dir().listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= DISK_LIMIT) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= DISK_LIMIT * 3 / 4) break
            total -= f.length(); f.delete()
        }
    }
}

/**
 * The thumbnail of [img] at [edge] as Compose state: the cached bitmap at once, else the last
 * one shown for this image (an older history) until the new one is ready. Leaving composition
 * cancels the request.
 */
@Composable
fun rememberThumb(img: LibImage, stamp: Long, edge: Int = Thumbs.GRID_EDGE): MutableState<Bitmap?> {
    val key = ThumbKey.of(img, stamp, edge)
    // keyed by the image only: after a pinch to another column count the old size stays up until
    // the new one is ready
    val state = remember(img.id) { mutableStateOf(Thumbs.peek(key)) }
    val again by Thumbs.refresh.collectAsState()
    LaunchedEffect(key, again) {
        var now = Thumbs.peek(key)
        if (now == null) {
            // never an empty tile while the real one is made (edited photos, slow drives)
            if (state.value == null) Thumbs.standIn(img, key)?.let { if (state.value == null) state.value = it }
            now = Thumbs.load(img, key)
        }
        if (now != null) state.value = now
    }
    return state
}
