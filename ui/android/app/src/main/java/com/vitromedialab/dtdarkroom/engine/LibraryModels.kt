package com.vitromedialab.dtdarkroom.engine

/*
 * Library data, as dte_lib_*_json returns it (LIBRARY_API.md). Plain Kotlin: no Android types,
 * so the ordering and cache-key logic built on it is unit tested on the JVM.
 */

/** A darktable film roll: one folder. */
/** EXIF shooting settings as photographers write them */
object ExifText {
    fun shutter(s: Float): String = when {
        s <= 0f -> ""
        s >= 1f -> (if (s == s.toInt().toFloat()) "${s.toInt()}" else "%.1f".format(s)) + " s"
        else -> {
            val d = 1f / s
            // 1/125, 1/8000; long fractions like 0.3 s read better as 1/3
            "1/" + (if (d >= 10f) Math.round(d).toString() else "%.1f".format(d).removeSuffix(".0")) + " s"
        }
    }

    // files without EXIF (PNG, scans) carry placeholder values like -FLT_MAX: only sane values show
    fun settings(iso: Float, exposure: Float, aperture: Float, focal: Float, bias: Float): String = listOfNotNull(
        iso.takeIf { it > 0f && it < 1e7f }?.let { "ISO ${Math.round(it)}" },
        shutter(exposure.takeIf { it < 1e5f } ?: 0f).takeIf { it.isNotEmpty() },
        aperture.takeIf { it > 0f && it < 200f }?.let { "f/" + "%.1f".format(it).removeSuffix(".0") },
        focal.takeIf { it > 0f && it < 1e5f }?.let { "${Math.round(it)} mm" },
        bias.takeIf { kotlin.math.abs(it) >= 0.05f && kotlin.math.abs(it) < 20f }?.let { "%+.1f EV".format(it) },
    ).joinToString("  ·  ")
}

data class FilmRoll(
    val id: Int,
    /** absolute folder path */
    val folder: String,
    /** last path component */
    val name: String,
    val count: Int,
    /** darktable's access_timestamp (most recent first in the library list) */
    val accessTimestamp: Long,
)

/** One library image (one version: duplicates share [path] and have their own id). */
data class LibImage(
    val id: Int,
    val path: String,
    val filename: String,
    /** 0 = original, 1.. = duplicates */
    val version: Int,
    val groupId: Int,
    /** 0..5 */
    val stars: Int,
    val rejected: Boolean,
    /** history_end > 0 */
    val altered: Boolean,
    val historyEnd: Int,
    val width: Int,
    val height: Int,
    /** EXIF date, ISO 8601 or "" */
    val datetime: String,
    val isRaw: Boolean,
    val isLdr: Boolean,
    /** darktable's history hash when the engine reports one ("history_hash"), else null */
    val historyHash: String? = null,
    /** shooting settings from EXIF (0 / "" when unknown) */
    val iso: Float = 0f,
    /** seconds */
    val exposure: Float = 0f,
    val exposureBias: Float = 0f,
    val aperture: Float = 0f,
    val focalLength: Float = 0f,
    val camera: String = "",
    val lens: String = "",
) {
    /** "ISO 800 · 1/125 s · f/2.8 · 35 mm · +0.3 EV": the parts that are known */
    val shootingSettings: String
        get() = ExifText.settings(iso, exposure, aperture, focalLength, exposureBias)
    /** "ILCE-7RM4 · FE 35mm F1.8" (an unknown or "----" lens is left out) */
    val gear: String
        get() = listOf(camera, lens.takeIf { it.isNotBlank() && it.trim('-', ' ').isNotEmpty() } ?: "")
            .filter { it.isNotBlank() }.joinToString("  ·  ")

    /** shown in the darkroom title and used as the export base name; duplicates get their version */
    val displayName: String
        get() {
            if (version <= 0) return filename
            val dot = filename.lastIndexOf('.')
            return if (dot < 0) "$filename (v$version)" else filename.substring(0, dot) + " (v$version)" + filename.substring(dot)
        }
}

object LibraryOrder {
    /** lighttable order: filename (case-insensitive, then exact), versions right after their original */
    val comparator: Comparator<LibImage> = compareBy<LibImage>({ it.filename.lowercase() }, { it.filename }, { it.version }, { it.id })

    fun sort(images: List<LibImage>): List<LibImage> = images.sortedWith(comparator)
}
