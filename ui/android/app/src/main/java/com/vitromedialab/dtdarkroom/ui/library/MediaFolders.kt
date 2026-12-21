package com.vitromedialab.dtdarkroom.ui.library

/*
 * Folder grouping for "Add folder": MediaStore rows -> one entry per directory, the way
 * darktable's import treats a folder as a film roll. Pure Kotlin (unit tested); MediaScan.kt
 * runs the query.
 */

/** One MediaStore.Files row, reduced to what the folder list needs. */
data class MediaRow(
    val id: Long,
    /** _data (absolute path), when MediaStore reports it */
    val data: String?,
    /** RELATIVE_PATH, e.g. "DCIM/Camera/" */
    val relativePath: String?,
    /** VOLUME_NAME, e.g. "external_primary" or "1234-abcd" */
    val volume: String?,
    val name: String,
    /** DATE_MODIFIED, seconds */
    val modified: Long,
    /** media_type = image (MediaStore can thumbnail it) */
    val isImage: Boolean,
)

data class MediaFolder(
    /** absolute directory, what dte_lib_import_folder gets */
    val path: String,
    /** last path component */
    val name: String,
    /** path below the storage root, e.g. "DCIM/Camera" ("" for the root) */
    val relative: String,
    val count: Int,
    val raws: Int,
    /** newest DATE_MODIFIED in the folder, seconds */
    val newest: Long,
    /** MediaStore id of the cover image (the newest one MediaStore can thumbnail, else the newest) */
    val coverId: Long,
    val coverIsImage: Boolean,
    val coverVolume: String?,
)

object MediaFolders {
    const val PRIMARY_ROOT = "/storage/emulated/0"

    /** raw extensions darktable (rawspeed / libraw) reads; some are not "images" to MediaStore */
    val RAW_EXTENSIONS = setOf(
        "3fr", "ari", "arw", "bay", "cap", "cr2", "cr3", "crw", "dcr", "dcs", "dng", "erf", "fff", "gpr",
        "iiq", "k25", "kdc", "mdc", "mef", "mos", "mrw", "nef", "nrw", "orf", "ori", "pef", "raf", "raw",
        "rw2", "rwl", "sr2", "srf", "srw", "x3f",
    )
    /** non-raw formats darktable imports */
    val LDR_EXTENSIONS = setOf("jpg", "jpeg", "png", "tif", "tiff", "webp", "heic", "heif", "avif", "jxl", "exr", "pfm", "hdr", "j2k", "jp2")

    fun extension(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isRaw(name: String) = extension(name) in RAW_EXTENSIONS
    fun isSupported(name: String) = extension(name).let { it in RAW_EXTENSIONS || it in LDR_EXTENSIONS }

    /**
     * SQL for MediaStore.Files: every image, plus files with a raw extension that MediaStore may
     * not classify as images (media_type 0). [imageType] is MEDIA_TYPE_IMAGE.
     */
    fun selection(imageType: Int): Pair<String, Array<String>> {
        val exts = RAW_EXTENSIONS.sorted()
        val sql = "media_type = $imageType OR " + exts.joinToString(" OR ", "(", ")") { "_display_name LIKE ?" }
        return sql to exts.map { "%.$it" }.toTypedArray()
    }

    /** storage root of a MediaStore volume name */
    fun volumeRoot(volume: String?): String = when (volume) {
        null, "", "external", "external_primary" -> PRIMARY_ROOT
        else -> "/storage/" + volume.uppercase()
    }

    /** directory of a row: from _data when present, else volume root + RELATIVE_PATH */
    fun dirOf(data: String?, relativePath: String?, volume: String?): String? {
        if (!data.isNullOrBlank() && data.contains('/')) return data.substringBeforeLast('/').ifEmpty { "/" }
        if (relativePath == null) return null
        val rel = relativePath.trim('/')
        val root = volumeRoot(volume)
        return if (rel.isEmpty()) root else "$root/$rel"
    }

    /** path below its storage root ("DCIM/Camera"), for telling same-named folders apart */
    fun relativeOf(path: String): String {
        val p = path.trimEnd('/')
        if (p == PRIMARY_ROOT) return ""
        if (p.startsWith("$PRIMARY_ROOT/")) return p.removePrefix("$PRIMARY_ROOT/")
        if (p.startsWith("/storage/")) {
            val rest = p.removePrefix("/storage/")
            return rest.substringAfter('/', "")
        }
        return p.trimStart('/')
    }

    /** Folders with at least one supported file, newest first (then by path). */
    fun group(rows: List<MediaRow>): List<MediaFolder> {
        val byDir = LinkedHashMap<String, MutableList<MediaRow>>()
        for (r in rows) {
            if (!isSupported(r.name)) continue
            val dir = dirOf(r.data, r.relativePath, r.volume)?.trimEnd('/')?.ifEmpty { "/" } ?: continue
            byDir.getOrPut(dir) { ArrayList() } += r
        }
        return byDir.map { (dir, list) ->
            val newest = list.maxOf { it.modified }
            val cover = list.filter { it.isImage }.maxWithOrNull(compareBy<MediaRow>({ it.modified }, { it.id }))
                ?: list.maxWith(compareBy({ it.modified }, { it.id }))
            MediaFolder(
                path = dir, name = dir.substringAfterLast('/').ifEmpty { dir }, relative = relativeOf(dir),
                count = list.size, raws = list.count { isRaw(it.name) }, newest = newest,
                coverId = cover.id, coverIsImage = cover.isImage, coverVolume = cover.volume,
            )
        }.sortedWith(compareByDescending<MediaFolder> { it.newest }.thenBy { it.path })
    }
}
