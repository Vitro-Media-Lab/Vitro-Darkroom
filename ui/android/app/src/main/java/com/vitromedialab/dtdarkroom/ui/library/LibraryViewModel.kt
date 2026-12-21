package com.vitromedialab.dtdarkroom.ui.library

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import com.vitromedialab.dtdarkroom.engine.Backend
import com.vitromedialab.dtdarkroom.engine.FilmRoll
import com.vitromedialab.dtdarkroom.engine.HistoryState
import com.vitromedialab.dtdarkroom.engine.LibImage
import com.vitromedialab.dtdarkroom.engine.LibraryEngine
import com.vitromedialab.dtdarkroom.engine.LibraryNative
import com.vitromedialab.dtdarkroom.engine.LibraryPaths
import com.vitromedialab.dtdarkroom.engine.LibraryUris
import com.vitromedialab.dtdarkroom.session.EngineHolder
import com.vitromedialab.dtdarkroom.session.SessionStore
import com.vitromedialab.dtdarkroom.ui.FilmItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class Screen { LIBRARY, LOUPE, DARKROOM }

enum class LibStatus { STARTING, READY, UNAVAILABLE }

/** lighttable rating filter (darktable's top bar "rating" filter, simplified) */
enum class RatingFilter(val label: String) {
    ALL("all"), NOT_REJECTED("all except rejected"), STAR1("★ 1 or more"), STAR2("★ 2 or more"),
    STAR3("★ 3 or more"), STAR4("★ 4 or more"), STAR5("★ 5"), REJECTED("rejected only");

    fun accepts(i: LibImage): Boolean = when (this) {
        ALL -> true
        NOT_REJECTED -> !i.rejected
        REJECTED -> i.rejected
        else -> !i.rejected && i.stars >= ordinal - 1
    }
}

/** copied history: [ops] null = everything ("copy"), else the modules picked ("selective copy") */
data class Clipboard(val src: Int, val name: String, val ops: List<String>?)

data class LibJob(val title: String, val done: Int, val total: Int, val cancellable: Boolean)

sealed interface LibDialog {
    data class SelectiveCopy(val src: Int, val name: String, val ops: List<LibraryEngine.HistoryOp>) : LibDialog
    data class StyleMode(val file: File, val name: String, val targets: List<Int>) : LibDialog
    data class RemoveRoll(val roll: FilmRoll) : LibDialog
    /** export the selection: pick a size and format */
    data class BatchExport(val targets: List<Int>) : LibDialog
    /** a folder on a USB drive needs "all files access"; [tree] is tried again once it is granted */
    data class AllFilesAccess(val tree: Uri) : LibDialog
    data class Discard(val targets: List<Int>) : LibDialog
    /** paste with nothing selected: onto the whole roll, after a confirm */
    data class PasteAll(val overwrite: Boolean, val count: Int) : LibDialog
}

/** things only the darkroom side (AppRoot) can do */
sealed interface LibEvent {
    data class OpenDarkroom(val uri: Uri) : LibEvent
    data object CloseDarkroomImage : LibEvent
}

data class LibraryUi(
    val status: LibStatus = LibStatus.STARTING,
    val unavailable: String? = null,
    val screen: Screen = Screen.LIBRARY,
    val rolls: List<FilmRoll> = emptyList(),
    /** first image per roll id (the cover) */
    val covers: Map<Int, LibImage> = emptyMap(),
    val roll: FilmRoll? = null,
    val loadingRoll: Boolean = false,
    /** the roll's images in lighttable order (unfiltered) */
    val images: List<LibImage> = emptyList(),
    /** history stamps of the roll's images (ThumbKey), so tiles recompose when one changes */
    val stamps: Map<Int, Long> = emptyMap(),
    val filter: RatingFilter = RatingFilter.ALL,
    val selection: Selection = Selection.EMPTY,
    /** the loupe pages (a snapshot of the filtered ids when it opened) and the one shown */
    val loupeIds: List<Int> = emptyList(),
    val loupeId: Int? = null,
    /** cull mode: rating in the loupe goes to the next image */
    val cull: Boolean = false,
    /** last image looked at (loupe, darkroom): the grid shows it when it comes back */
    val focusId: Int? = null,
    val focusEpoch: Int = 0,
    val clipboard: Clipboard? = null,
    val job: LibJob? = null,
    val message: String? = null,
    val dialog: LibDialog? = null,
    val access: MediaAccess = MediaAccess.NONE,
    /** "Add folder" sheet: null = closed */
    val folders: List<MediaFolder>? = null,
    val foldersLoading: Boolean = false,
) {
    val visible: List<LibImage> get() = if (filter == RatingFilter.ALL) images else images.filter { filter.accepts(it) }
    val byId: Map<Int, LibImage> get() = images.associateBy { it.id }
}

/** Process-wide library state: survives Activity / ViewModel recreation, like EngineHolder.ui. */
object LibraryStore {
    val ui = MutableStateFlow(LibraryUi())
    val events = MutableSharedFlow<LibEvent>(extraBufferCapacity = 16)
    @Volatile var started = false
    @Volatile var gridIndex = 0
    @Volatile var gridOffset = 0
    var job: Job? = null
}

/**
 * The library (darktable's lighttable): film rolls, the grid of one roll, the loupe for culling,
 * and the library operations (ratings, duplicates, copy/paste of history, styles). Everything
 * lives in darktable's library.db through LibraryEngine; this keeps the screen state and
 * coordinates with the darkroom (open by imgid, refresh after edits).
 */
class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val _ui = LibraryStore.ui
    val ui: StateFlow<LibraryUi> = _ui.asStateFlow()
    val events: SharedFlow<LibEvent> = LibraryStore.events
    private val scope get() = EngineHolder.scope
    private val prefs = app.getSharedPreferences("dt-library", 0)

    init {
        Thumbs.init(app)
        scope.launch(Dispatchers.IO) {
            com.vitromedialab.dtdarkroom.session.ExportManager.takeInterrupted(app)?.let { what ->
                message("The last export ($what) did not finish: the app was closed before it was done. Run it again; a smaller size needs less memory.")
            }
        }
        if (!LibraryStore.started) {
            LibraryStore.started = true
            // a darkroom session that will be restored: start there, as before the library existed
            val saved = runCatching { Screen.valueOf(prefs.getString("screen", "") ?: "") }.getOrNull()
            if (!EngineHolder.freshStart && saved == Screen.DARKROOM && SessionStore.load(app) != null) {
                _ui.update { it.copy(screen = Screen.DARKROOM) }
                Thumbs.paused = true
            }
            _ui.update { it.copy(access = MediaScan.access(app)) }
            scope.launch { start() }
        }
    }

    private suspend fun start() {
        val app = getApplication<Application>()
        val sel = EngineHolder.start(app).await()
        LibraryEngine.probe(sel)
        when {
            sel.backend == Backend.FAKE -> {
                _ui.update { it.copy(status = LibStatus.UNAVAILABLE,
                    // say what actually went wrong (the engine's own reason), not just that it did
                    unavailable = "The darktable engine did not start, so the library and editing are unavailable. " +
                        "Your library and edits are not affected. Close the app and open it again; if this stays, " +
                        "restart the phone.\n\n" + (sel.banner ?: "No reason was reported.")) }
                return
            }
            !LibraryEngine.available -> {
                _ui.update { it.copy(status = LibStatus.UNAVAILABLE,
                    unavailable = "This engine build has no library support yet (missing ${LibraryEngine.missing().joinToString()}). " +
                        "You can still open single photos.") }
                return
            }
        }
        val filter = runCatching { RatingFilter.valueOf(prefs.getString("filter", "") ?: "") }.getOrDefault(RatingFilter.ALL)
        _ui.update { it.copy(status = LibStatus.READY, filter = filter, cull = prefs.getBoolean("cull", false)) }
        loadRolls()
        onResume()
        val rollId = prefs.getInt("roll", -1)
        val roll = _ui.value.rolls.firstOrNull { it.id == rollId } ?: return
        LibraryStore.gridIndex = prefs.getInt("gridIndex", 0)
        LibraryStore.gridOffset = prefs.getInt("gridOffset", 0)
        openRoll(roll, keepPosition = true)
        val focus = prefs.getInt("focus", -1).takeIf { it > 0 }
        val loupe = prefs.getInt("loupe", -1).takeIf { it > 0 }
        _ui.update { u ->
            val wasLoupe = prefs.getString("screen", "") == Screen.LOUPE.name && u.screen == Screen.LIBRARY
            val ids = u.visible.map { it.id }
            if (wasLoupe && loupe != null && loupe in ids) u.copy(screen = Screen.LOUPE, loupeIds = ids, loupeId = loupe, focusId = loupe)
            else u.copy(focusId = focus)
        }
    }

    // ---------------------------------------------------------------- persistence

    /** Activity ON_STOP: where the user is, for a restart after process death */
    fun onStop() {
        val u = _ui.value
        prefs.edit()
            .putString("screen", u.screen.name).putInt("roll", u.roll?.id ?: -1)
            .putInt("gridIndex", LibraryStore.gridIndex).putInt("gridOffset", LibraryStore.gridOffset)
            .putInt("loupe", u.loupeId ?: -1).putInt("focus", u.focusId ?: -1)
            .putBoolean("cull", u.cull).putString("filter", u.filter.name)
            .apply()
        scope.launch(Dispatchers.IO) { Thumbs.stamps.save() }
    }

    fun setGridPosition(index: Int, offset: Int) { LibraryStore.gridIndex = index; LibraryStore.gridOffset = offset }

    fun message(m: String) = _ui.update { it.copy(message = m) }
    fun consumeMessage() = _ui.update { it.copy(message = null) }
    fun dismissDialog() = _ui.update { it.copy(dialog = null) }

    private fun fail(t: Throwable) {
        if (t is CancellationException) throw t
        _ui.update { it.copy(message = t.message ?: t.toString(), job = null) }
    }

    // ---------------------------------------------------------------- film rolls

    fun refreshAccess() = _ui.update { it.copy(access = MediaScan.access(getApplication())) }

    private suspend fun loadRolls() {
        val app = getApplication<Application>()
        val rolls = runCatching { LibraryEngine.filmRolls() }.getOrElse { fail(it); return }
            .filter { !LibraryPaths.isPrivate(app, it.folder) }
            .sortedByDescending { it.accessTimestamp }
        _ui.update { it.copy(rolls = rolls) }
        // covers: the first image of each roll, filled in one by one
        scope.launch {
            for (r in rolls) {
                if (_ui.value.covers.containsKey(r.id)) continue
                val first = runCatching { LibraryEngine.images(r.id).firstOrNull() }.getOrNull() ?: continue
                _ui.update { it.copy(covers = it.covers + (r.id to first)) }
            }
        }
    }

    fun openRoll(roll: FilmRoll) = scope.launch { openRoll(roll, keepPosition = false) }

    private suspend fun openRoll(roll: FilmRoll, keepPosition: Boolean) {
        if (!keepPosition) { LibraryStore.gridIndex = 0; LibraryStore.gridOffset = 0 }
        Thumbs.cancelPrefetch()
        _ui.update { it.copy(roll = roll, images = emptyList(), loadingRoll = true, selection = Selection.EMPTY, focusId = null) }
        val images = runCatching { LibraryEngine.images(roll.id) }.getOrElse { fail(it); _ui.update { u -> u.copy(loadingRoll = false) }; return }
        _ui.update { it.copy(images = images, loadingRoll = false, stamps = stampsOf(images),
            covers = it.covers + (images.firstOrNull()?.let { f -> mapOf(roll.id to f) } ?: emptyMap())) }
        Thumbs.prefetch(images)
    }

    fun closeRoll() {
        Thumbs.cancelPrefetch()
        _ui.update { it.copy(roll = null, images = emptyList(), selection = Selection.EMPTY, focusId = null) }
        scope.launch { loadRolls() }
    }

    private fun stampsOf(images: List<LibImage>): Map<Int, Long> = images.associate { it.id to Thumbs.stamps[it.id] }

    /** the current roll's images again (after an operation), keeping selection and position */
    private suspend fun reloadImages() {
        val roll = _ui.value.roll ?: return
        val images = runCatching { LibraryEngine.images(roll.id) }.getOrElse { fail(it); return }
        _ui.update { u -> u.copy(images = images, stamps = stampsOf(images), selection = u.selection.retain(images.map { it.id })) }
    }

    /** "Add folder": the MediaStore folders (the UI asked for the permission first) */
    fun showFolders() {
        refreshAccess()
        _ui.update { it.copy(folders = emptyList(), foldersLoading = true) }
        scope.launch {
            val f = withContext(Dispatchers.IO) { MediaScan.folders(getApplication()) }
            _ui.update { if (it.folders != null) it.copy(folders = f, foldersLoading = false) else it }
        }
    }

    fun hideFolders() = _ui.update { it.copy(folders = null, foldersLoading = false) }

    /** a folder from the system folder picker */
    /**
     * A folder picked in the system picker. Folders with a real path are used in place (nothing is
     * copied): internal storage, an SD card in the phone, a card reader or USB drive. A camera
     * plugged in directly (MTP/PTP) has no files to open in place, and nothing is copied for it.
     */
    fun importTree(tree: Uri) = scope.launch {
        val path = withContext(Dispatchers.IO) {
            val p = LibraryPaths.resolve(getApplication(), tree) ?: return@withContext null
            LibraryPaths.readableVariant(p)
        }
        when {
            path != null -> importFolder(path)
            LibraryPaths.isOnDeviceStorage(tree) ->
                if (!LibraryPaths.hasAllFilesAccess()) {
                    prefs.edit().putString("pendingTree", tree.toString()).remove("retriedTree").apply()
                    _ui.update { it.copy(dialog = LibDialog.AllFilesAccess(tree)) }
                } else if (prefs.getString("retriedTree", null) != tree.toString()) {
                    // access is granted, but Android only gives a process the drive when it starts:
                    // restart once and add the folder then
                    prefs.edit().putString("pendingTree", tree.toString()).putString("retriedTree", tree.toString()).commit()
                    restartApp()
                } else {
                    prefs.edit().remove("pendingTree").remove("retriedTree").apply()
                    message("Android will not let this app read that drive, even with all files access and a restart.")
                }
            else -> message("That is a camera or cloud folder without files to edit in place (MTP). " +
                "Put the card in the phone or a card reader to edit straight from it.")
        }
    }

    /** back from the settings screen, or a fresh start: add the USB folder that was waiting for access */
    fun onResume() {
        if (_ui.value.status != LibStatus.READY || !LibraryPaths.hasAllFilesAccess()) return
        val t = prefs.getString("pendingTree", null) ?: return
        prefs.edit().remove("pendingTree").apply()
        importTree(Uri.parse(t))
    }

    private fun restartApp() {
        val app = getApplication<Application>()
        app.packageManager.getLaunchIntentForPackage(app.packageName)?.let {
            it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
            app.startActivity(it)
        }
        Runtime.getRuntime().exit(0)
    }

    fun importFolder(path: String) {
        if (LibraryStore.job?.isActive == true) { message("wait for the running job to finish"); return }
        val name = path.trimEnd('/').substringAfterLast('/')
        hideFolders()
        LibraryStore.job = scope.launch {
            try { runImport(path, name) } catch (t: Throwable) { _ui.update { it.copy(job = null) }; fail(t) }
        }
    }

    /** import [path] as a film roll and open it (inside the caller's job) */
    private suspend fun runImport(path: String, name: String) {
        _ui.update { it.copy(job = LibJob("importing $name", 0, 0, cancellable = false)) }
        val film = LibraryEngine.importFolder(path) { d, t ->
            _ui.update { u -> u.copy(job = u.job?.copy(done = d, total = t)) }
        }
        _ui.update { it.copy(job = null) }
        loadRolls()
        val roll = _ui.value.rolls.firstOrNull { it.id == film }
        if (roll == null) message("nothing imported from $name (no images this app may read there)")
        else openRoll(roll, keepPosition = false)
    }

    /** imports the roll's folder again: files added since show up */
    fun rescanRoll() { _ui.value.roll?.folder?.let { importFolder(it) } }

    fun askRemoveRoll(roll: FilmRoll) = _ui.update { it.copy(dialog = LibDialog.RemoveRoll(roll)) }

    /** Close the darkroom's image (darktable refuses to remove an open one), and wait for it. */
    private suspend fun closeDarkroomImage() {
        val eng = EngineHolder.engine ?: return
        if (eng.openImageId <= 0) return
        if (com.vitromedialab.dtdarkroom.session.ExportManager.running)
            com.vitromedialab.dtdarkroom.session.ExportManager.state.first { it !is com.vitromedialab.dtdarkroom.session.ExportState.Running }
        runCatching { eng.closeImage() }
        SessionStore.clear(getApplication())
        EngineHolder.ui.update {
            it.copy(image = null, preview = null, detail = null, detailRoi = null, history = HistoryState.EMPTY,
                pipe = emptyMap(), currentUri = null, showBefore = false)
        }
    }

    fun removeRoll(roll: FilmRoll) = scope.launch {
        dismissDialog()
        // the darkroom may still hold an image of this roll
        val open = EngineHolder.engine?.openImageId ?: -1
        if (open > 0) {
            val p = runCatching { LibraryEngine.image(open)?.path }.getOrNull()
            if (p == null || p.substringBeforeLast('/') == roll.folder.trimEnd('/')) closeDarkroomImage()
        }
        runCatching { LibraryEngine.removeFilmRoll(roll.id) }.onFailure { fail(it) }.onSuccess {
            if (_ui.value.roll?.id == roll.id) closeRoll()
            _ui.update { it.copy(covers = it.covers - roll.id) }
            loadRolls()
            message("${roll.name} removed from the library (files untouched)")
        }
    }

    fun setFilter(f: RatingFilter) = _ui.update { it.copy(filter = f, selection = it.selection.retain(it.images.filter(f::accepts).map { i -> i.id })) }

    // ---------------------------------------------------------------- selection

    private fun order() = _ui.value.visible.map { it.id }

    fun tap(id: Int) {
        val u = _ui.value
        if (u.selection.active) _ui.update { it.copy(selection = it.selection.toggle(id)) } else openLoupe(id)
    }

    fun longPress(id: Int) = _ui.update { it.copy(selection = it.selection.longPress(id, order())) }
    fun selectAll() = _ui.update { it.copy(selection = it.selection.selectAll(order())) }
    fun invertSelection() = _ui.update { it.copy(selection = it.selection.invert(order())) }
    fun clearSelection() = _ui.update { it.copy(selection = Selection.EMPTY) }

    /** what actions work on: the loupe's image; in the grid the selection, else the focused image */
    fun askExport() {
        val t = targets()
        if (t.isEmpty()) { message("select the photos to export first"); return }
        _ui.update { it.copy(dialog = LibDialog.BatchExport(t)) }
    }

    /** [longEdge] 0 = full size */
    fun exportSelection(d: LibDialog.BatchExport, tiff: Boolean, longEdge: Int) {
        dismissDialog()
        val u = _ui.value
        val imgs = d.targets.mapNotNull { u.byId[it] }
        val opts = com.vitromedialab.dtdarkroom.engine.ExportOptions(
            format = if (tiff) com.vitromedialab.dtdarkroom.engine.ExportFormat.TIFF16 else com.vitromedialab.dtdarkroom.engine.ExportFormat.JPEG,
            quality = 95, maxLongEdge = longEdge, highQualityResampling = longEdge == 0)
        val started = com.vitromedialab.dtdarkroom.session.ExportManager.startBatch(getApplication(), imgs, opts, u.roll?.name ?: "export")
        message(if (started) "exporting ${imgs.size} photo${if (imgs.size == 1) "" else "s"} in the background: progress is in the notification"
            else "an export is already running")
    }

    private fun targets(): List<Int> = _ui.value.let { u ->
        if (u.screen == Screen.LOUPE) listOfNotNull(u.loupeId) else Selection.targets(u.visible.map { it.id }, u.selection, u.focusId)
    }

    // ---------------------------------------------------------------- loupe

    fun openLoupe(id: Int) = _ui.update { u ->
        u.copy(screen = Screen.LOUPE, loupeIds = u.visible.map { it.id }, loupeId = id, focusId = id)
    }

    fun loupeAt(id: Int) = _ui.update { if (it.loupeId == id) it else it.copy(loupeId = id, focusId = id) }

    fun closeLoupe() = _ui.update { it.copy(screen = Screen.LIBRARY, focusEpoch = it.focusEpoch + 1) }

    fun setCull(on: Boolean) = _ui.update { it.copy(cull = on) }

    /** loupe stars (0..5): in cull mode, on to the next image */
    fun rateLoupe(stars: Int) {
        val id = _ui.value.loupeId ?: return
        val cur = _ui.value.byId[id] ?: return
        rate(listOf(id), if (cur.stars == stars && !cur.rejected && stars > 0) 0 else stars)
        if (_ui.value.cull) advance()
    }

    fun rejectLoupe() {
        val id = _ui.value.loupeId ?: return
        toggleReject(listOf(id))
        if (_ui.value.cull && _ui.value.byId[id]?.rejected == true) advance()
    }

    private fun advance() = _ui.update { u ->
        val i = u.loupeIds.indexOf(u.loupeId)
        val next = u.loupeIds.getOrNull(i + 1) ?: return@update u.copy(message = "last image")
        u.copy(loupeId = next, focusId = next)
    }

    // ---------------------------------------------------------------- ratings

    fun rateSelection(stars: Int) = rate(targets(), stars)
    fun rejectSelection() = toggleReject(targets())

    /** darktable: a star rating clears the reject flag */
    private fun rate(ids: List<Int>, stars: Int) {
        if (ids.isEmpty()) return
        if (!LibraryEngine.has(LibraryNative.CAP_RATING)) { message("this engine build cannot rate yet"); return }
        val was = _ui.value.byId
        _ui.update { u -> u.copy(images = u.images.map { if (it.id in ids) it.copy(stars = stars, rejected = false) else it }) }
        scope.launch {
            try {
                for (id in ids) {
                    LibraryEngine.setRating(id, stars)
                    if (was[id]?.rejected == true && LibraryEngine.has(LibraryNative.CAP_REJECT)) LibraryEngine.setRejected(id, false)
                }
            } catch (t: Throwable) { fail(t); reloadImages() }
        }
    }

    private fun toggleReject(ids: List<Int>) {
        if (ids.isEmpty()) return
        if (!LibraryEngine.has(LibraryNative.CAP_REJECT)) { message("this engine build cannot reject yet"); return }
        val on = !ids.all { _ui.value.byId[it]?.rejected == true }
        _ui.update { u -> u.copy(images = u.images.map { if (it.id in ids) it.copy(rejected = on) else it }) }
        scope.launch {
            try { for (id in ids) LibraryEngine.setRejected(id, on) } catch (t: Throwable) { fail(t); reloadImages() }
        }
    }

    // ---------------------------------------------------------------- duplicates

    fun duplicateSelection(virgin: Boolean) = scope.launch {
        val ids = targets()
        if (ids.isEmpty()) { message("select images first"); return@launch }
        try {
            val made = ids.map { LibraryEngine.duplicate(it, virgin) }
            reloadImages()
            _ui.update { it.copy(selection = Selection(made.toSet(), made.lastOrNull()),
                message = "${made.size} ${if (virgin) "virgin " else ""}duplicate${if (made.size == 1) "" else "s"}") }
        } catch (t: Throwable) { fail(t) }
    }

    fun removeDuplicates() = scope.launch {
        val u = _ui.value
        val ids = targets()
        // darktable keeps the last version of a file: only versions that have a sibling go
        val left = u.images.groupingBy { it.path }.eachCount().toMutableMap()
        val removable = ids.mapNotNull { u.byId[it] }.sortedByDescending { it.version }.filter { img ->
            val n = left[img.path] ?: 0
            (n > 1).also { ok -> if (ok) left[img.path] = n - 1 }
        }.map { it.id }
        if (removable.isEmpty()) { message("only duplicates can be removed (an image keeps its last version)"); return@launch }
        val openId = EngineHolder.engine?.openImageId ?: -1
        try {
            if (openId in removable) closeDarkroomImage()
            var n = 0
            for (id in removable) { LibraryEngine.removeImage(id); n++ }
            Thumbs.forget(removable)
            reloadImages()
            message("$n duplicate${if (n == 1) "" else "s"} removed")
        } catch (t: Throwable) { fail(t); reloadImages() }
    }

    // ---------------------------------------------------------------- copy / paste

    private fun nameOf(id: Int) = _ui.value.byId[id]?.displayName ?: "image $id"

    fun copy(selective: Boolean) = scope.launch {
        val ids = targets()
        if (ids.size != 1) { message(if (ids.isEmpty()) "select the image to copy from" else "select one image to copy from"); return@launch }
        copyFrom(ids[0], nameOf(ids[0]), selective)
    }

    private suspend fun copyFrom(src: Int, name: String, selective: Boolean) {
        if (!selective) {
            _ui.update { it.copy(clipboard = Clipboard(src, name, null), message = "copied the history of $name") }
            return
        }
        val eng = EngineHolder.engine
        val ops = if (eng != null && eng.openImageId == src) {
            eng.flushEdits()
            darkroomOps(eng.history())
        } else runCatching { LibraryEngine.historyOps(src) }.getOrElse { fail(it); return }
        if (ops.isEmpty()) { message("$name has no history to copy"); return }
        _ui.update { it.copy(dialog = LibDialog.SelectiveCopy(src, name, ops)) }
    }

    private fun darkroomOps(h: HistoryState): List<LibraryEngine.HistoryOp> {
        val seen = LinkedHashMap<String, LibraryEngine.HistoryOp>()
        for (it in h.items.take(h.end)) seen[it.key.op] = LibraryEngine.HistoryOp(it.key.op, "", it.enabled)
        return seen.values.toList()
    }

    fun confirmSelectiveCopy(d: LibDialog.SelectiveCopy, ops: List<String>) {
        if (ops.isEmpty()) { dismissDialog(); return }
        _ui.update { it.copy(dialog = null, clipboard = Clipboard(d.src, d.name, ops),
            message = "copied ${ops.size} module${if (ops.size == 1) "" else "s"} of ${d.name}") }
    }

    /** onto the selection; with nothing selected, onto the whole roll after a confirm */
    fun paste(overwrite: Boolean) {
        val u = _ui.value
        val clip = u.clipboard ?: run { message("copy a history first"); return }
        if (u.screen == Screen.LOUPE) { runPaste(listOfNotNull(u.loupeId).filter { it != clip.src }, overwrite); return }
        if (!u.selection.active) {
            val n = u.visible.count { it.id != clip.src }
            _ui.update { it.copy(dialog = LibDialog.PasteAll(overwrite, n)) }
            return
        }
        runPaste(Selection.pasteTargets(u.visible.map { it.id }, u.selection, false, clip.src), overwrite)
    }

    fun pasteAll(overwrite: Boolean) {
        dismissDialog()
        val u = _ui.value
        val clip = u.clipboard ?: return
        runPaste(Selection.pasteTargets(u.visible.map { it.id }, u.selection, true, clip.src), overwrite)
    }

    private fun runPaste(targets: List<Int>, overwrite: Boolean) {
        val clip = _ui.value.clipboard ?: return
        if (targets.isEmpty()) { message("nothing to paste onto"); return }
        batch(if (overwrite) "pasting (overwrite)" else "pasting", targets) { onP ->
            LibraryEngine.paste(clip.src, targets, overwrite, clip.ops, onP)
            "pasted onto ${targets.size} image${if (targets.size == 1) "" else "s"}"
        }
    }

    fun askDiscard() {
        val ids = targets()
        if (ids.isEmpty()) { message("select images first"); return }
        _ui.update { it.copy(dialog = LibDialog.Discard(ids)) }
    }

    fun discard(ids: List<Int>) {
        dismissDialog()
        batch("discarding history", ids) { onP ->
            LibraryEngine.discardHistory(ids, onP)
            "history discarded on ${ids.size} image${if (ids.size == 1) "" else "s"}"
        }
    }

    /** a .dtstyle picked in the system file picker: ask append / overwrite, then apply */
    fun styleChosen(uri: Uri) = scope.launch {
        val ids = targets()
        if (ids.isEmpty()) { message("select images first"); return@launch }
        val app = getApplication<Application>()
        val f = File(app.cacheDir, "library.dtstyle")
        val ok = withContext(Dispatchers.IO) {
            runCatching { app.contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { i.copyTo(it) } } != null }.getOrDefault(false)
        }
        if (!ok) { message("cannot read that style file"); return@launch }
        val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.removeSuffix(".dtstyle") ?: "style"
        _ui.update { it.copy(dialog = LibDialog.StyleMode(f, name, ids)) }
    }

    fun applyStyle(d: LibDialog.StyleMode, overwrite: Boolean) {
        dismissDialog()
        batch("applying ${d.name}", d.targets) { onP ->
            LibraryEngine.applyStyle(d.file, d.targets, overwrite, onP)
            "${d.name} applied to ${d.targets.size} image${if (d.targets.size == 1) "" else "s"}"
        }
    }

    /** a history operation on [ids] with progress, then new thumbnails (and a darkroom reload) */
    private fun batch(title: String, ids: List<Int>, work: suspend ((Int, Int) -> Unit) -> String) {
        if (LibraryStore.job?.isActive == true) { message("wait for the running job to finish"); return }
        LibraryStore.job = scope.launch {
            _ui.update { it.copy(job = LibJob(title, 0, ids.size, cancellable = true)) }
            var msg: String? = null
            try {
                msg = work { d, t -> _ui.update { u -> u.copy(job = u.job?.copy(done = d, total = t)) } }
            } catch (ce: CancellationException) {
                msg = "$title: stopped"
            } catch (t: Throwable) {
                msg = t.message ?: t.toString()
            } finally {
                historiesChanged(ids)
                _ui.update { it.copy(job = null, message = msg) }
            }
        }
    }

    fun cancelJob() { LibraryStore.job?.takeIf { _ui.value.job?.cancellable == true }?.cancel() }

    /** histories of [ids] changed behind the darkroom's back: new thumbnails, darkroom reloads its image */
    private suspend fun historiesChanged(ids: Collection<Int>) {
        ids.forEach { Thumbs.stamps.bump(it) }
        withContext(kotlinx.coroutines.NonCancellable) {
            reloadImages()
            val open = EngineHolder.engine?.openImageId ?: -1
            if (open in ids && EngineHolder.ui.value.image != null) LibraryStore.events.emit(LibEvent.OpenDarkroom(LibraryUris.image(open)))
        }
    }

    // ---------------------------------------------------------------- darkroom

    /** "Open photo" from the system picker: the darkroom opens (and imports) it */
    fun openPhoto(uri: Uri) {
        _ui.update { it.copy(screen = Screen.DARKROOM) }
        Thumbs.paused = true
        LibraryStore.events.tryEmit(LibEvent.OpenDarkroom(uri))
    }

    /** a VIEW intent: the darkroom shows it (DarkroomViewModel opens it) */
    fun showDarkroom() { _ui.update { it.copy(screen = Screen.DARKROOM) }; Thumbs.paused = true }

    /** the exact version [id] in the darkroom, with its roll as the filmstrip */
    fun openInDarkroom(id: Int) {
        val eng = EngineHolder.engine
        if (!LibraryEngine.has(LibraryNative.CAP_OPEN_ID)) { message("this engine build cannot open library images yet"); return }
        _ui.update { it.copy(screen = Screen.DARKROOM, focusId = id) }
        Thumbs.paused = true
        darkroomFilm(id)
        // already open there and nothing changed it since: no reload
        if (eng?.openImageId == id && EngineHolder.ui.value.image != null && EngineHolder.ui.value.currentUri == LibraryUris.image(id)) return
        LibraryStore.events.tryEmit(LibEvent.OpenDarkroom(LibraryUris.image(id)))
    }

    /** the darkroom filmstrip: the roll around [id] (a window, so bitmaps stay few) */
    private fun darkroomFilm(id: Int) {
        val vis = _ui.value.visible
        val i = vis.indexOfFirst { it.id == id }.coerceAtLeast(0)
        val window = vis.subList((i - 40).coerceAtLeast(0), (i + 41).coerceAtMost(vis.size))
        val stamps = _ui.value.stamps
        fun item(img: LibImage) = FilmItem(LibraryUris.image(img.id), img.displayName, Thumbs.peek(ThumbKey.of(img, stamps[img.id] ?: 0L, Thumbs.GRID_EDGE)))
        EngineHolder.ui.update { it.copy(film = window.map(::item), folder = null) }
        scope.launch {
            for (img in window) {
                val key = ThumbKey.of(img, stamps[img.id] ?: 0L, Thumbs.GRID_EDGE)
                if (Thumbs.peek(key) != null) continue
                // cached files only: generating would compete with the darkroom's renders
                val b = Thumbs.load(img, key, generate = false) ?: continue
                val uri = LibraryUris.image(img.id)
                EngineHolder.ui.update { u -> u.copy(film = u.film.map { f -> if (f.uri == uri) f.copy(thumb = b) else f }) }
            }
        }
    }

    /** darkroom "back": to the grid, at the image edited, with its new thumbnail */
    fun backFromDarkroom() {
        Thumbs.paused = false
        _ui.update { it.copy(screen = Screen.LIBRARY, focusEpoch = it.focusEpoch + 1) }
        scope.launch {
            val eng = EngineHolder.engine ?: return@launch
            runCatching { eng.flushEdits() }
            val id = eng.openImageId.takeIf { it > 0 && EngineHolder.ui.value.image != null } ?: return@launch
            Thumbs.stamps[id] = historyStamp(eng.history())
            val u = _ui.value
            if (u.status != LibStatus.READY) return@launch
            if (u.images.any { it.id == id }) {
                reloadImages()
                _ui.update { it.copy(focusId = id, focusEpoch = it.focusEpoch + 1) }
            } else {
                // opened from the picker or another roll: show its roll
                val img = LibraryEngine.image(id) ?: return@launch
                loadRolls()
                val folder = img.path.substringBeforeLast('/')
                val roll = _ui.value.rolls.firstOrNull { it.folder.trimEnd('/') == folder } ?: return@launch
                openRoll(roll, keepPosition = false)
                _ui.update { it.copy(focusId = id, focusEpoch = it.focusEpoch + 1) }
            }
        }
    }

    private fun historyStamp(h: HistoryState): Long = ThumbKey.historyHash(
        h.items.map { "${it.key}|${it.enabled}|${it.params.toSortedMap()}" }, h.end)

    /** darkroom menu: copy the open image's history */
    fun darkroomCopy(selective: Boolean) = scope.launch {
        val eng = EngineHolder.engine ?: return@launch
        val id = eng.openImageId
        if (id <= 0) { message("this image is not in the library"); return@launch }
        eng.flushEdits()
        copyFrom(id, EngineHolder.ui.value.image?.displayName ?: nameOf(id), selective)
    }

    /** darkroom menu: paste onto the open image, which then reloads */
    fun darkroomPaste(overwrite: Boolean) = scope.launch {
        val eng = EngineHolder.engine ?: return@launch
        val clip = _ui.value.clipboard ?: run { message("copy a history first"); return@launch }
        val id = eng.openImageId
        if (id <= 0) { message("this image is not in the library"); return@launch }
        if (id == clip.src) { message("that is the image the history came from"); return@launch }
        try {
            eng.flushEdits()
            LibraryEngine.paste(clip.src, listOf(id), overwrite, clip.ops)
            message("pasted from ${clip.name}")
        } catch (t: Throwable) { fail(t) }
        historiesChanged(listOf(id))
    }

    /** darkroom menu: duplicate the open image and edit the duplicate */
    fun darkroomDuplicate(virgin: Boolean) = scope.launch {
        val eng = EngineHolder.engine ?: return@launch
        val id = eng.openImageId
        if (id <= 0) { message("this image is not in the library"); return@launch }
        try {
            eng.flushEdits()
            val dup = LibraryEngine.duplicate(id, virgin)
            reloadImages()
            _ui.update { it.copy(focusId = dup) }
            if (_ui.value.images.any { it.id == dup }) darkroomFilm(dup)
            LibraryStore.events.emit(LibEvent.OpenDarkroom(LibraryUris.image(dup)))
            message("editing the ${if (virgin) "virgin " else ""}duplicate")
        } catch (t: Throwable) { fail(t) }
    }

    /** loupe "edit": the image shown */
    fun editFocused() { (_ui.value.loupeId ?: targets().firstOrNull())?.let(::openInDarkroom) }

    /** grid selection bar "edit" (one image selected) */
    fun editFocusedSelection() {
        val u = _ui.value
        val id = u.selection.ordered(u.visible.map { it.id }).singleOrNull() ?: return
        clearSelection()
        openInDarkroom(id)
    }

    override fun onCleared() {}
}
