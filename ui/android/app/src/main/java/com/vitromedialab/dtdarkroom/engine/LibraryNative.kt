package com.vitromedialab.dtdarkroom.engine

/**
 * JNI surface of the library API (engine/LIBRARY_API.md, dte_ext.h), in libdtjni
 * (app/src/main/cpp/dtjni_lib.c). Every symbol is optional: [nativeLibCaps] says which ones the
 * engine build exports, and a call to a missing one returns DTE_EINVAL / null / 0.
 *
 * Only call these after the real engine is loaded (EngineHolder.selection with a non-fake
 * backend): before that libdtjni may not even be in the APK. The dte functions take the engine
 * lock themselves; LibraryEngine calls them from its own library and thumbnail threads.
 */
object LibraryNative {
    const val CAP_IMPORT = 1
    const val CAP_IMPORT_FOLDER = 2
    const val CAP_FILM_ROLLS = 4
    const val CAP_IMAGES = 8
    const val CAP_IMAGE = 16
    const val CAP_REMOVE_ROLL = 32
    const val CAP_OPEN_ID = 64
    const val CAP_IMAGE_ID = 128
    const val CAP_RATING = 256
    const val CAP_REJECT = 512
    const val CAP_DUPLICATE = 1024
    const val CAP_REMOVE_IMAGE = 2048
    const val CAP_PASTE = 4096
    const val CAP_DISCARD = 8192
    const val CAP_APPLY_STYLE = 16384
    const val CAP_THUMBNAIL = 32768

    /** symbol names by CAP bit, for diagnostics */
    val SYMBOLS = listOf(
        "dte_lib_import", "dte_lib_import_folder", "dte_lib_film_rolls_json", "dte_lib_images_json",
        "dte_lib_image_json", "dte_lib_remove_film_roll", "dte_open_id", "dte_image_id",
        "dte_lib_set_rating", "dte_lib_set_rejected", "dte_lib_duplicate", "dte_lib_remove_image",
        "dte_lib_paste_history", "dte_lib_discard_history", "dte_lib_apply_style", "dte_lib_thumbnail",
    )

    const val PASTE_APPEND = 0
    const val PASTE_OVERWRITE = 1

    /** Bit set of the library symbols found (CAP_*). 0 before the engine is loaded. */
    @JvmStatic external fun nativeLibCaps(): Int
    @JvmStatic external fun nativeLastError(): String
    /** imgid (> 0) or DTE_E* */
    @JvmStatic external fun nativeImport(path: String): Int
    /** film roll id (> 0) or DTE_E*; [progress] may be called from any thread */
    @JvmStatic external fun nativeImportFolder(folder: String, progress: ImportProgress?): Int
    @JvmStatic external fun nativeFilmRollsJson(): String?
    @JvmStatic external fun nativeImagesJson(film: Int): String?
    @JvmStatic external fun nativeImageJson(imgid: Int): String?
    @JvmStatic external fun nativeRemoveFilmRoll(film: Int): Int
    /** a dte_image handle (NativeBridge functions take it), 0 on failure */
    @JvmStatic external fun nativeOpenId(imgid: Int): Long
    /** imgid of an open dte_image, -1 without dte_image_id */
    @JvmStatic external fun nativeImageId(img: Long): Int
    @JvmStatic external fun nativeSetRating(imgid: Int, stars: Int): Int
    @JvmStatic external fun nativeSetRejected(imgid: Int, rejected: Boolean): Int
    /** new imgid or DTE_E* */
    @JvmStatic external fun nativeDuplicate(imgid: Int, virgin: Boolean): Int
    @JvmStatic external fun nativeRemoveImage(imgid: Int): Int
    /** darktable's sidecar next to the file: 0 written, 1 skipped (folder not writable), <0 error */
    @JvmStatic external fun nativeWriteSidecar(imgid: Int): Int
    /** number of images changed or DTE_E*; [ops] null = everything, else comma separated op names */
    @JvmStatic external fun nativePasteHistory(src: Int, dst: IntArray, mode: Int, ops: String?): Int
    @JvmStatic external fun nativeDiscardHistory(imgs: IntArray): Int
    @JvmStatic external fun nativeApplyStyle(dtstylePath: String, imgs: IntArray, mode: Int): Int
    /** JPEG, long edge <= maxEdge, at [outPath]; DTE_OK or DTE_E* */
    @JvmStatic external fun nativeThumbnail(imgid: Int, maxEdge: Int, outPath: String): Int
}

/** dte_lib_import_folder progress; the engine may call it from any thread. */
fun interface ImportProgress {
    fun onProgress(done: Int, total: Int)
}
