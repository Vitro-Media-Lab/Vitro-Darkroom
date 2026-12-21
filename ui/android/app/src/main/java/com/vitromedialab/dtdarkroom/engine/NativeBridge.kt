package com.vitromedialab.dtdarkroom.engine

import android.graphics.Bitmap

/**
 * JNI surface of libdtjni (app/src/main/cpp/dtjni.c). Thin and stateless on the
 * Kotlin side; RealEngine owns threading. Everything except [nativeCancel] and
 * [nativeVulkanReport] must be called on the engine thread (dte.h contract).
 *
 * Return codes are dte.h's: 0 ok, negative DTE_E*.
 */
object NativeBridge {

    /** Engine library candidates, tried in order. dte may be its own library or
     *  linked into libdarktable; both are looked up in the APK's native lib dir. */
    val ENGINE_CANDIDATES = arrayOf("libdte.so", "libdarktable.so")

    const val DTE_OK = 0
    const val DTE_ECANCELED = -8
    const val FORMAT_JPEG = 0
    const val FORMAT_TIFF16 = 1

    @Volatile var jniError: String? = null
        private set
    @Volatile private var jniLoaded = false

    /** Loads libdtjni itself. False (with [jniError]) if the APK has no native code. */
    @Synchronized
    fun loadJni(): Boolean {
        if (jniLoaded) return true
        return try {
            System.loadLibrary("dtjni"); jniLoaded = true; true
        } catch (t: Throwable) {
            jniError = t.message ?: t.toString(); false
        }
    }

    /** stdout/stderr (darktable's dt_print) to logcat, tag "darktable". Call once, early. */
    @JvmStatic external fun nativeRedirectStdio()
    @JvmStatic external fun nativeLoad(candidates: Array<String>): String
    @JvmStatic external fun nativeLibName(): String
    @JvmStatic external fun nativeHasSetGpu(): Boolean
    @JvmStatic external fun nativeInit(datadir: String, configdir: String, cachedir: String, useGpu: Boolean): Int
    @JvmStatic external fun nativeGpuActive(): Boolean
    @JvmStatic external fun nativeGpuName(): String
    @JvmStatic external fun nativeSetGpu(on: Boolean): Int
    @JvmStatic external fun nativeLastError(): String
    @JvmStatic external fun nativeShutdown()
    @JvmStatic external fun nativeOpen(path: String): Long
    @JvmStatic external fun nativeClose(img: Long)
    @JvmStatic external fun nativeLoadXmp(img: Long, path: String): Int
    @JvmStatic external fun nativeSaveXmp(img: Long, path: String): Int
    @JvmStatic external fun nativeDimensions(img: Long): IntArray?
    @JvmStatic external fun nativeSetParamsJson(img: Long, op: String, json: String): Int
    @JvmStatic external fun nativeGetParamsJson(img: Long, op: String): String?
    @JvmStatic external fun nativeSetEnabled(img: Long, op: String, on: Boolean): Int
    @JvmStatic external fun nativeHistoryJson(img: Long): String?
    @JvmStatic external fun nativeSchemaJson(op: String): String?
    @JvmStatic external fun nativePipeStatsJson(): String?
    /** Renders into an ARGB_8888 bitmap; zoom <= 0 = fit. [slot] picks the cancel flag. */
    @JvmStatic external fun nativeRender(img: Long, bitmap: Bitmap, zoom: Float, cx: Float, cy: Float, slot: Int): Int
    /** Any thread. */
    @JvmStatic external fun nativeCancel(slot: Int)
    @JvmStatic external fun nativeExport(img: Long, path: String, format: Int, quality: Int): Int
    // ---- dte api v2, every symbol optional (dlsym at load) ----
    const val CAP_EXPORT2 = 1
    const val CAP_EXPORT_PROGRESS = 2
    const val CAP_CANCEL_EXPORT = 4
    const val CAP_TRIM_MEMORY = 8
    const val CAP_SET_GPU = 16
    const val CAP_RENDER_PROGRESS = 32
    const val CAP_MODULE_INFO = 64
    const val CAP_PRESETS = 128
    const val CAP_STYLES = 256
    const val CAP_FILM_LIST = 512
    const val CAP_HISTORY = 1024
    /** darktable history_end (like clicking a history item); engine thread */
    @JvmStatic external fun nativeSetHistoryEnd(img: Long, end: Int): Int
    /** the next edit starts a new darktable history item (one undo step per field or gesture) */
    @JvmStatic external fun nativeHistoryBreak(img: Long): Int
    /** renders show the image before the edit, in the edit's geometry (crop, rotation, lens) */
    @JvmStatic external fun nativeSetBefore(img: Long, on: Boolean): Int
    @JvmStatic external fun nativeCompressHistory(img: Long): Int
    // dte_ext.h, engine thread; null / DTE_EINVAL when the engine lacks the symbol
    @JvmStatic external fun nativeModuleInfoJson(op: String): String?
    @JvmStatic external fun nativeModulePresetsJson(img: Long, op: String): String?
    @JvmStatic external fun nativeGetDefaultParamsJson(img: Long, op: String): String?
    @JvmStatic external fun nativeApplyPreset(img: Long, op: String, name: String): Int
    /** style name, or null on failure (nativeLastError) */
    @JvmStatic external fun nativeApplyStyleFile(img: Long, path: String): String?
    @JvmStatic external fun nativeSaveStyleFile(img: Long, path: String, name: String): Int
    @JvmStatic external fun nativeListFilmProfilesJson(): String?
    /** Any thread. 0..1 of the render in flight; -1 without dte_render_progress. */
    @JvmStatic external fun nativeRenderProgress(): Double
    /** Bit set of the optional engine symbols found (CAP_*). 0 before nativeLoad. */
    @JvmStatic external fun nativeCaps(): Int
    /** dte_export2, or dte_export (full size) when the engine is v1. Engine thread. */
    @JvmStatic external fun nativeExport2(img: Long, path: String, format: Int, quality: Int, maxLongEdge: Int, hq: Boolean): Int
    /** Any thread. 0..1 while an export runs; -1 without dte_export_progress. */
    @JvmStatic external fun nativeExportProgress(): Double
    /** Any thread. No-op without dte_cancel_export. */
    @JvmStatic external fun nativeCancelExport()
    /** No-op without dte_trim_memory. */
    @JvmStatic external fun nativeTrimMemory(level: Int)

    /** Any thread; works without the engine library. */
    @JvmStatic external fun nativeVulkanReport(): String
}
