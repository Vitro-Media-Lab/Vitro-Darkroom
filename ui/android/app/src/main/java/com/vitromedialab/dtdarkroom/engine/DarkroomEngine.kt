package com.vitromedialab.dtdarkroom.engine

import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.Closeable

/*
 * The engine contract. The UI talks to this interface only; it never computes
 * pixels and never interprets params beyond what ParamSchema describes.
 *
 * Two implementations are planned:
 *   FakeEngine    (this repo)  : CPU placeholder so every control is clickable.
 *   NativeEngine  (later)      : JNI into a headless libdarktable. See
 *                                ENGINE_CONTRACT.md for the native boundary.
 *
 * Threading: every suspend function is main-safe (implementations move work to
 * their own threads). Non-suspend functions are cheap reads of engine state
 * that is already in memory and may be called from the main thread.
 */
interface DarkroomEngine : Closeable {

    val info: EngineInfo

    // ---- image -------------------------------------------------------------

    /** Load a raw (or any supported image) and build the default pipeline plus
     *  whatever history the sidecar or the database already holds. Replaces the
     *  currently open image. */
    suspend fun open(source: ImageSource): ImageInfo

    // ---- modules and params ------------------------------------------------

    /** Every processing module the engine can run, in pipe order, with schemas.
     *  Stable for the lifetime of the engine. */
    fun modules(): List<ModuleSchema>

    /** Choices that only exist at runtime (spektrafilm film and paper stocks
     *  come from the installed data pack, not from the params struct). */
    suspend fun dynamicChoices(op: String, field: String): List<Choice>

    /** Current state of every module instance in the pipe for the open image,
     *  as of the current history end. */
    fun pipeState(): List<ModuleState>
    /** color calibration's defaults for the open image (camera illuminant x, y), if the engine has them */
    val colorCalDefaults: ParamValues? get() = null

    /**
     * Change params of one module instance. Produces a history item. Like
     * darktable's dt_dev_add_history_item(), consecutive changes to the same
     * instance merge into the top item instead of stacking, so a slider drag
     * is one history entry. Pass [HistoryMerge.NEW_ITEM] to force a new entry.
     * Unknown keys are an error; missing keys keep their current value.
     */
    suspend fun setParams(
        instance: InstanceKey,
        params: ParamValues,
        merge: HistoryMerge = HistoryMerge.MERGE_WITH_TOP,
    ): HistoryState

    suspend fun setEnabled(instance: InstanceKey, enabled: Boolean): HistoryState

    /** Reset one instance to its schema defaults (one history item). */
    suspend fun resetModule(instance: InstanceKey): HistoryState

    // ---- history -----------------------------------------------------------

    fun history(): HistoryState
    suspend fun undo(): HistoryState
    suspend fun redo(): HistoryState
    /** Move history_end, like clicking an item in darktable's history panel. */
    suspend fun jumpTo(historyEnd: Int): HistoryState
    /** darktable "compress history stack": one item per instance, drops
     *  everything above history_end. */
    suspend fun compressHistory(): HistoryState

    // ---- rendering ---------------------------------------------------------

    /**
     * Render a preview. Newer requests supersede older ones: when a new request
     * arrives while one is running, the running one is cancelled and its caller
     * gets a CancellationException. Cancelling the calling coroutine also stops
     * the native pipe (pipe->shutdown in darktable).
     */
    suspend fun renderPreview(request: PreviewRequest): PreviewFrame

    /** Export. Runs on a separate pipe and does not cancel or get cancelled by
     *  previews. onProgress gets 0..1, or a negative value when the engine cannot
     *  report progress (indeterminate). It may be called from any thread. */
    suspend fun export(
        target: ParcelFileDescriptor,
        options: ExportOptions,
        onProgress: (Float) -> Unit = {},
    ): ExportResult

    // ---- sidecars ----------------------------------------------------------

    /** Replace the history with the one in a darktable XMP sidecar. */
    suspend fun importXmp(xmp: ParcelFileDescriptor): HistoryState

    /** Write the current history as a darktable XMP sidecar that desktop
     *  darktable (same or newer version) can read. */
    suspend fun exportXmp(xmp: ParcelFileDescriptor)

    // ---- helpers the GUI needs that only the engine can answer -------------

    /** temperature module: camera coefficients <-> (kelvin, tint). darktable
     *  derives temperature and tint from red/green/blue/g2 using the camera's
     *  matrix, so this needs the open image. */
    fun wbCoeffsToTempTint(coeffs: WbCoeffs): TempTint
    fun tempTintToWbCoeffs(tt: TempTint): WbCoeffs

    // ---- process lifetime (dte v2; defaults for engines without it) --------

    /** Close the open image and free its buffers. The engine itself stays up. */
    suspend fun closeImage() {}
    /** Android onTrimMemory level: drop caches. Main-safe, returns at once. */
    fun trimMemory(level: Int) {}
    /** What [export] can do with this engine build. */
    val exportCaps: ExportCaps get() = ExportCaps()
    /** Ask a running export to stop. False when the engine cannot. Any thread. */
    fun cancelExport(): Boolean = false
    /** 0..1 of the preview render in flight, or negative when the engine cannot tell. Any thread. */
    fun renderProgress(): Float = -1f

    // ---- presets and styles (dte_ext.h; defaults for engines without it) ----

    /** what this engine build can do beyond dte.h */
    val features: EngineFeatures get() = EngineFeatures()
    /** darktable's presets of [op] (built-in first, then user presets) */
    suspend fun presets(op: String): List<ModulePreset> = emptyList()
    /** Apply a preset like darktable's presets menu: one new history item. */
    suspend fun applyPreset(op: String, name: String): HistoryState = throw UnsupportedOperationException("presets need dte_ext")
    /** Apply a desktop .dtstyle (append mode). Returns the style's name and the new history. */
    suspend fun applyStyle(dtstyle: ParcelFileDescriptor): Pair<String, HistoryState> =
        throw UnsupportedOperationException("styles need dte_ext")
    /** Write the current edit as a .dtstyle named [name]. */
    suspend fun saveStyle(target: ParcelFileDescriptor, name: String): Unit =
        throw UnsupportedOperationException("styles need dte_ext")

    // ---- library (LIBRARY_API.md; defaults for engines without it) ----

    /** darktable imgid of the open image, -1 when there is none or the engine cannot tell */
    val openImageId: Int get() = -1
    /** Push edits the engine has not received yet, so darktable's library.db has the current history. */
    suspend fun flushEdits() {}
}

data class EngineFeatures(val presets: Boolean = false, val styles: Boolean = false)

/** One darktable preset: [name] is the key ("|" separates submenu levels), [path] the levels. */
data class ModulePreset(val name: String, val path: List<String>, val builtin: Boolean, val applicable: Boolean)

/** scaled: honors ExportOptions.maxLongEdge; progress: determinate onProgress; cancel: cancelExport works. */
data class ExportCaps(val scaled: Boolean = false, val progress: Boolean = false, val cancel: Boolean = false)

// ---------------------------------------------------------------------------
// Data types
// ---------------------------------------------------------------------------

data class EngineInfo(
    val name: String,
    val darktableVersion: String?,   // e.g. "5.5.0+1234~g022da78" for the native engine
    val isPlaceholder: Boolean,
)

sealed interface ImageSource {
    data class FromUri(val uri: Uri) : ImageSource
    /** Ownership of the fd passes to the engine, which closes it. */
    data class FromFd(val fd: ParcelFileDescriptor, val displayName: String) : ImageSource
}

data class ImageInfo(
    val displayName: String,
    val width: Int,                 // after rawprepare crop, before user crop
    val height: Int,
    val maker: String?,
    val model: String?,
    val lens: String?,
    val iso: Float?,
    val exposureTime: Float?,
    val aperture: Float?,
    val focalLength: Float?,
    val isRaw: Boolean,
)

/** A module instance: op name plus darktable's multi_priority. Instance 0 is
 *  the base instance; duplicates get 1, 2, ... */
data class InstanceKey(val op: String, val multiPriority: Int = 0) {
    override fun toString() = if (multiPriority == 0) op else "$op#$multiPriority"
}

data class ModuleState(
    val key: InstanceKey,
    val version: Int,
    val enabled: Boolean,
    val params: ParamValues,
    val multiName: String = "",
)

enum class HistoryMerge { MERGE_WITH_TOP, NEW_ITEM }

/** One darktable history item: (op, module version, params) plus enabled. */
data class HistoryItem(
    val num: Int,
    val key: InstanceKey,
    val moduleVersion: Int,
    val enabled: Boolean,
    val params: ParamValues,
    val label: String,              // short human summary, e.g. "film exposure +0.70 EV"
)

data class HistoryState(
    val items: List<HistoryItem>,
    /** Number of items applied. items[0 until end] are active. */
    val end: Int,
    /** History end of the image as opened (after auto-applied presets). The
     *  before/after toggle renders at this end. 0 after a compress. */
    val baseline: Int = 0,
) {
    val canUndo get() = end > 0
    val canRedo get() = end < items.size
    companion object { val EMPTY = HistoryState(emptyList(), 0) }
}

/** Region of interest in normalized full-image coordinates, 0..1. */
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    companion object { val FULL = NormRect(0f, 0f, 1f, 1f) }
}

enum class PreviewBufferKind { BITMAP, HARDWARE_BUFFER }

data class PreviewRequest(
    /** Output size in pixels. The engine picks the pipe scale so the ROI fills it. */
    val width: Int,
    val height: Int,
    val roi: NormRect = NormRect.FULL,
    /** null = current history end. 0 = "before" (no user history). */
    val historyEnd: Int? = null,
    val buffer: PreviewBufferKind = PreviewBufferKind.BITMAP,
    /** Only the latest request per channel survives; a full-frame channel and a
     *  zoomed-detail channel can render side by side, as darktable runs its
     *  preview and full pipes. */
    val channel: PreviewChannel = PreviewChannel.FULL_FRAME,
    /** modules rendered as off for this request only (crop editing shows the uncropped image) */
    val disabledOps: Set<String> = emptySet(),
)

enum class PreviewChannel { FULL_FRAME, DETAIL, THUMBNAIL }

/**
 * A rendered frame. Exactly one of [bitmap] / [hardwareBuffer] is set.
 * Ownership passes to the receiver: close() it (or recycle the bitmap) when the
 * UI no longer shows it. sRGB (or Display P3 when the engine says so in
 * [colorSpaceName]); 8 bit for BITMAP, RGBA_FP16 allowed for HARDWARE_BUFFER.
 */
class PreviewFrame(
    val request: PreviewRequest,
    val bitmap: Bitmap?,
    val hardwareBuffer: HardwareBuffer?,
    val colorSpaceName: String,
    /** Hash of the history that produced this frame (darktable's pipe hash). */
    val historyHash: Long,
    val renderMillis: Long,
    /** size of the full resolution processed image this frame shows (0 = unknown) */
    val fullWidth: Int = 0,
    val fullHeight: Int = 0,
) : Closeable {
    override fun close() {
        hardwareBuffer?.close()
        // Bitmaps are not recycled here: Compose may still be drawing the last
        // frame. The ViewModel drops the reference and lets GC handle it.
    }
}

enum class ExportFormat { JPEG, TIFF16, PNG16, AVIF, JXL }

data class ExportOptions(
    val format: ExportFormat = ExportFormat.JPEG,
    val quality: Int = 95,
    /** Long edge of the output in pixels, 0 = full resolution (dte_export2). */
    val maxLongEdge: Int = 0,
    val maxWidth: Int = 0,          // 0 = full resolution
    val maxHeight: Int = 0,
    val outputProfile: String = "sRGB",
    val highQualityResampling: Boolean = true,
)

data class ExportResult(val width: Int, val height: Int, val bytes: Long, val millis: Long)

data class WbCoeffs(val red: Float, val green: Float, val blue: Float, val g2: Float)
data class TempTint(val kelvin: Float, val tint: Float)
