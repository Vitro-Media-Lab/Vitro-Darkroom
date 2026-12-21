package com.vitromedialab.dtdarkroom.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Kotlin side of the library API (LIBRARY_API.md): film rolls, images, ratings, duplicates,
 * copy/paste of history, styles and thumbnails, all in darktable's own library.db.
 *
 * Threads: database calls run on one "dte-library" thread, thumbnails on one "dte-thumbs"
 * thread (LIBRARY_API.md: dte_lib_thumbnail is safe from a background thread). Every dte
 * function takes the engine lock, so they also serialize with the darkroom's renders.
 *
 * Every call checks its symbol: [caps] is 0 with the fake engine or an engine build without the
 * library, and the UI asks [has] before offering an action.
 */
object LibraryEngine {
    private const val TAG = "dt-library"
    /** images per engine call in batch operations (progress and cancel between batches) */
    private const val BATCH = 8

    @Volatile var caps = 0
        private set

    private val dbExec = Executors.newSingleThreadExecutor { r -> Thread(r, "dte-library") }
    private val db = dbExec.asCoroutineDispatcher()
    private val thumbExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dte-thumbs").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val thumbThread = thumbExec.asCoroutineDispatcher()
    /** library calls queued or running: engine thumbnails wait for them (the engine lock is not
     *  fair, and a long thumbnail queue must never hold up an import, a removal or a rating) */
    private val dbWaiting = java.util.concurrent.atomic.AtomicInteger()

    private suspend fun <T> onDb(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T {
        dbWaiting.incrementAndGet()
        try { return withContext(db, block) } finally { dbWaiting.decrementAndGet() }
    }

    /** RealEngine.start, right after dte_init: reads which library symbols the engine exports. */
    fun probeLoadedEngine() {
        caps = runCatching { LibraryNative.nativeLibCaps() }.getOrElse { Log.w(TAG, "no library glue: $it"); 0 }
        Log.i(TAG, "library symbols: " + LibraryNative.SYMBOLS.filterIndexed { i, _ -> caps and (1 shl i) != 0 }.joinToString())
    }

    /** After engine selection: no library with the placeholder engine. */
    fun probe(selection: EngineSelection?): Int {
        if (selection == null || selection.backend == Backend.FAKE) caps = 0
        return caps
    }

    fun has(cap: Int) = caps and cap == cap
    /** film rolls and their images can be listed: the library screen works */
    val available get() = has(LibraryNative.CAP_FILM_ROLLS or LibraryNative.CAP_IMAGES)
    /** symbols this build lacks, for the "needs engine support" messages */
    fun missing(): List<String> = LibraryNative.SYMBOLS.filterIndexed { i, _ -> caps and (1 shl i) == 0 }

    class LibraryException(message: String) : Exception(message)

    private fun fail(what: String, r: Int): Nothing {
        val e = runCatching { LibraryNative.nativeLastError() }.getOrDefault("")
        throw LibraryException("$what failed ($r)" + if (e.isNotBlank()) ": $e" else "")
    }

    private fun need(cap: Int, what: String) {
        if (!has(cap)) throw LibraryException("$what needs engine support this build does not have yet")
    }

    // ------------------------------------------------------------------ film rolls

    suspend fun filmRolls(): List<FilmRoll> = onDb {
        need(LibraryNative.CAP_FILM_ROLLS, "listing film rolls")
        parseRolls(LibraryNative.nativeFilmRollsJson())
    }

    /** imports [folder] (non-recursive), progress (done, total) from the engine; the film roll id */
    suspend fun importFolder(folder: String, onProgress: (Int, Int) -> Unit): Int = onDb {
        need(LibraryNative.CAP_IMPORT_FOLDER, "importing a folder")
        val r = LibraryNative.nativeImportFolder(folder) { d, t -> onProgress(d, t) }
        if (r <= 0) fail("import of $folder", r)
        r
    }

    /** one file (found if already there); its imgid */
    suspend fun import(path: String): Int = onDb {
        need(LibraryNative.CAP_IMPORT, "importing a file")
        val r = LibraryNative.nativeImport(path)
        if (r <= 0) fail("import of $path", r)
        r
    }

    suspend fun removeFilmRoll(film: Int) = onDb {
        need(LibraryNative.CAP_REMOVE_ROLL, "removing a film roll")
        val r = LibraryNative.nativeRemoveFilmRoll(film)
        if (r < 0) fail("remove film roll", r)
    }

    /**
     * What RealEngine.open should open by imgid, with its display name: a library image
     * (dtlib://image/<id>), or a file in shared storage (system picker, folder, VIEW intent),
     * which is imported first so it gets its film roll. Null: open it the old way (private copy).
     */
    suspend fun openTarget(ctx: Context, source: ImageSource): Pair<Int, String>? {
        if (!has(LibraryNative.CAP_OPEN_ID)) return null
        val uri = (source as? ImageSource.FromUri)?.uri ?: return null
        LibraryUris.imageId(uri)?.let { id -> return id to (image(id)?.displayName ?: "image $id") }
        if (!has(LibraryNative.CAP_IMPORT)) return null
        val path = withContext(Dispatchers.IO) {
            LibraryPaths.resolve(ctx, uri)?.let { LibraryPaths.readableFile(it) ?: it }?.takeIf { LibraryPaths.isImportable(ctx, it) }
        } ?: return null
        val id = runCatching { import(path) }.getOrElse { Log.w(TAG, "open $path outside the library: ${it.message}"); return null }
        return id to (image(id)?.displayName ?: path.substringAfterLast('/'))
    }

    // ------------------------------------------------------------------ images

    /** lighttable order: filename, duplicates after their original */
    suspend fun images(film: Int): List<LibImage> = onDb {
        need(LibraryNative.CAP_IMAGES, "listing images")
        LibraryOrder.sort(parseImages(LibraryNative.nativeImagesJson(film)))
    }

    suspend fun image(imgid: Int): LibImage? = onDb {
        if (!has(LibraryNative.CAP_IMAGE)) return@onDb null
        LibraryNative.nativeImageJson(imgid)?.let { s -> runCatching { parseImage(JSONObject(s)) }.getOrNull() }
    }

    suspend fun setRating(imgid: Int, stars: Int) = onDb {
        need(LibraryNative.CAP_RATING, "rating")
        val r = LibraryNative.nativeSetRating(imgid, stars.coerceIn(0, 5))
        if (r < 0) fail("rating", r)
    }

    suspend fun setRejected(imgid: Int, rejected: Boolean) = onDb {
        need(LibraryNative.CAP_REJECT, "reject")
        val r = LibraryNative.nativeSetRejected(imgid, rejected)
        if (r < 0) fail("reject", r)
    }

    /** darktable's "duplicate" (full history) or "duplicate virgin"; the new imgid */
    suspend fun duplicate(imgid: Int, virgin: Boolean): Int = onDb {
        need(LibraryNative.CAP_DUPLICATE, "duplicate")
        val r = LibraryNative.nativeDuplicate(imgid, virgin)
        if (r <= 0) fail("duplicate", r)
        r
    }

    suspend fun removeImage(imgid: Int) = onDb {
        need(LibraryNative.CAP_REMOVE_IMAGE, "remove duplicate")
        val r = LibraryNative.nativeRemoveImage(imgid)
        if (r < 0) fail("remove duplicate", r)
    }

    // ------------------------------------------------------------------ history

    /**
     * darktable's paste onto [dst] (the source itself is skipped, as darktable does), in batches
     * so progress shows and a cancel stops between batches. [ops]: null = whole history
     * ("copy"), else only those modules ("selective copy"). Returns the images changed.
     */
    suspend fun paste(src: Int, dst: List<Int>, overwrite: Boolean, ops: List<String>?,
                      onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        need(LibraryNative.CAP_PASTE, "paste")
        val targets = dst.filter { it != src }
        val opList = ops?.joinToString(",")
        return batched(targets, onProgress) { chunk ->
            val r = LibraryNative.nativePasteHistory(src, chunk, if (overwrite) LibraryNative.PASTE_OVERWRITE else LibraryNative.PASTE_APPEND, opList)
            if (r < 0) fail("paste", r)
            r
        }
    }

    suspend fun discardHistory(ids: List<Int>, onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        need(LibraryNative.CAP_DISCARD, "discard history")
        return batched(ids, onProgress) { chunk ->
            val r = LibraryNative.nativeDiscardHistory(chunk)
            if (r < 0) fail("discard history", r)
            chunk.size
        }
    }

    suspend fun applyStyle(dtstyle: File, ids: List<Int>, overwrite: Boolean, onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        need(LibraryNative.CAP_APPLY_STYLE, "apply style")
        return batched(ids, onProgress) { chunk ->
            val r = LibraryNative.nativeApplyStyle(dtstyle.absolutePath, chunk,
                if (overwrite) LibraryNative.PASTE_OVERWRITE else LibraryNative.PASTE_APPEND)
            if (r < 0) fail("apply style", r)
            chunk.size
        }
    }

    private suspend fun batched(ids: List<Int>, onProgress: (Int, Int) -> Unit, call: (IntArray) -> Int): Int {
        var done = 0
        var changed = 0
        onProgress(0, ids.size)
        for (chunk in ids.chunked(BATCH)) {
            currentCoroutineContext().ensureActive()
            changed += onDb { call(chunk.toIntArray()) }
            done += chunk.size
            onProgress(done, ids.size)
        }
        return changed
    }

    /** One module of a history, as darktable's selective copy dialog lists it. */
    data class HistoryOp(val op: String, val multiName: String, val enabled: Boolean)

    /**
     * The modules in [imgid]'s history up to history_end (darktable's selective copy list),
     * through a second, temporary image handle. Empty if the engine cannot open by id.
     */
    suspend fun historyOps(imgid: Int): List<HistoryOp> = onDb {
        if (!has(LibraryNative.CAP_OPEN_ID)) return@onDb emptyList()
        val h = LibraryNative.nativeOpenId(imgid)
        if (h == 0L) fail("reading the history", -1)
        try { parseHistoryOps(NativeBridge.nativeHistoryJson(h)) } finally { NativeBridge.nativeClose(h) }
    }

    // ------------------------------------------------------------------ thumbnails

    /** dte_lib_thumbnail into [out] (long edge <= [edge]), on the thumbnail thread. */
    suspend fun thumbnail(imgid: Int, edge: Int, out: File): Boolean = withContext(thumbThread) {
        if (!has(LibraryNative.CAP_THUMBNAIL)) return@withContext false
        while (dbWaiting.get() > 0) kotlinx.coroutines.delay(20)
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, out.name + ".part")
        val r = LibraryNative.nativeThumbnail(imgid, edge, tmp.absolutePath)
        if (r != NativeBridge.DTE_OK || !tmp.isFile || tmp.length() == 0L) {
            tmp.delete()
            Log.w(TAG, "thumbnail $imgid@$edge: $r ${runCatching { LibraryNative.nativeLastError() }.getOrDefault("")}")
            return@withContext false
        }
        tmp.renameTo(out)
    }

    // ------------------------------------------------------------------ JSON

    private fun array(s: String?): JSONArray {
        if (s.isNullOrBlank()) return JSONArray()
        val t = s.trimStart()
        return runCatching {
            if (t.startsWith("[")) JSONArray(t)
            else JSONObject(t).let { o -> o.optJSONArray("film_rolls") ?: o.optJSONArray("images") ?: o.optJSONArray("items") ?: JSONArray() }
        }.getOrElse { Log.w(TAG, "unreadable library JSON: ${it.message}"); JSONArray() }
    }

    private fun parseRolls(s: String?): List<FilmRoll> {
        val a = array(s)
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optInt("id", -1).takeIf { it > 0 } ?: return@mapNotNull null
            val folder = o.optString("folder")
            FilmRoll(id, folder, o.optString("name").ifBlank { folder.trimEnd('/').substringAfterLast('/') },
                o.optInt("count", 0), o.optLong("access_timestamp", 0L))
        }
    }

    private fun parseImages(s: String?): List<LibImage> {
        val a = array(s)
        return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { runCatching { parseImage(it) }.getOrNull() } }
    }

    private fun parseImage(o: JSONObject): LibImage? {
        val id = o.optInt("id", -1).takeIf { it > 0 } ?: return null
        val path = o.optString("path")
        val end = o.optInt("history_end", 0)
        return LibImage(
            id = id, path = path,
            filename = o.optString("filename").ifBlank { path.substringAfterLast('/') },
            version = o.optInt("version", 0), groupId = o.optInt("group_id", id),
            stars = o.optInt("stars", 0).coerceIn(0, 5), rejected = o.optBoolean("rejected", false),
            altered = o.optBoolean("altered", end > 0), historyEnd = end,
            width = o.optInt("width", 0), height = o.optInt("height", 0),
            datetime = o.optString("datetime"), isRaw = o.optBoolean("is_raw", false), isLdr = o.optBoolean("is_ldr", false),
            historyHash = o.opt("history_hash")?.toString()?.takeIf { it.isNotBlank() && it != "null" },
            iso = o.optDouble("exif_iso", 0.0).toFloat(), exposure = o.optDouble("exif_exposure", 0.0).toFloat(),
            exposureBias = o.optDouble("exif_exposure_bias", 0.0).toFloat(), aperture = o.optDouble("exif_aperture", 0.0).toFloat(),
            focalLength = o.optDouble("exif_focal_length", 0.0).toFloat(),
            camera = o.optString("camera", ""), lens = o.optString("lens", ""),
        )
    }

    private fun parseHistoryOps(s: String?): List<HistoryOp> {
        if (s.isNullOrBlank()) return emptyList()
        return runCatching {
            val t = s.trimStart()
            val (items, end) = if (t.startsWith("[")) JSONArray(t).let { it to it.length() }
            else JSONObject(t).let { o ->
                val a = o.optJSONArray("items") ?: JSONArray()
                a to o.optInt("history_end", a.length()).let { e -> if (e < 0) a.length() else e }
            }
            val seen = LinkedHashMap<String, HistoryOp>()
            for (i in 0 until minOf(end, items.length())) {
                val it = items.optJSONObject(i) ?: continue
                val op = it.optString("op").ifBlank { it.optString("operation") }
                if (op.isBlank()) continue
                // the last item of a module decides its state; the list keeps first-seen order
                val prev = seen[op]
                val mn = it.optString("multi_name").removePrefix("_builtin_")
                seen[op] = HistoryOp(op, if (mn.isNotBlank()) mn else prev?.multiName.orEmpty(), it.optBoolean("enabled", true))
            }
            seen.values.toList()
        }.getOrDefault(emptyList())
    }
}
