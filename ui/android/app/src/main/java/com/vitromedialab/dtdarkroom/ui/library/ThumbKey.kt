package com.vitromedialab.dtdarkroom.ui.library

import com.vitromedialab.dtdarkroom.engine.LibImage
import java.io.File

/**
 * Identity of one thumbnail file: the image version, what its history looks like, and the size.
 *
 * history_end alone is not enough: a slider drag merges into the top history item, so the end
 * stays the same while the look changes. [hash] covers that: darktable's own history hash when
 * the engine reports one, combined with the app's [EditStamps] (a hash of the darkroom history
 * when the darkroom closes the image, a fresh value after a paste, discard or style).
 * Pure Kotlin, unit tested.
 */
data class ThumbKey(val imgid: Int, val historyEnd: Int, val hash: Long, val edge: Int) {

    /** disk cache file name; one image version and size share [prefix] and [suffix] */
    val fileName: String get() = "${imgid}_${historyEnd}_${java.lang.Long.toHexString(hash)}_$edge.jpg"
    val prefix: String get() = "${imgid}_"
    val suffix: String get() = "_$edge.jpg"

    /** a cached file of the same image and size but another history: stale */
    fun isOlderVersion(name: String): Boolean = name != fileName && parse(name)?.let { it.imgid == imgid && it.edge == edge } == true

    companion object {
        fun of(img: LibImage, stamp: Long, edge: Int) = ThumbKey(img.id, img.historyEnd, combine(img.historyHash, stamp), edge)

        fun combine(engineHash: String?, stamp: Long): Long =
            if (engineHash.isNullOrBlank()) stamp else fnv64(engineHash) * 31 + stamp

        fun parse(name: String): ThumbKey? {
            if (!name.endsWith(".jpg")) return null
            val p = name.removeSuffix(".jpg").split('_')
            if (p.size != 4) return null
            return runCatching {
                ThumbKey(p[0].toInt(), p[1].toInt(), java.lang.Long.parseUnsignedLong(p[2], 16), p[3].toInt())
            }.getOrNull()
        }

        /** FNV-1a 64 over UTF-16 code units: stable across runs (String.hashCode is only 32 bits) */
        fun fnv64(s: String): Long {
            var h = -0x340d631b7bdddcdbL   // 0xcbf29ce484222325
            for (c in s) {
                h = h xor c.code.toLong()
                h *= 0x100000001b3L
            }
            return h
        }

        /** hash of a history as the darkroom shows it: one line per item up to [end] */
        fun historyHash(items: List<String>, end: Int): Long =
            fnv64(items.take(end.coerceIn(0, items.size)).joinToString("\n") + "\nend=$end")
    }
}

/**
 * Per-image history stamps (imgid -> hash), kept in a small file so that a thumbnail cached
 * before a restart is only reused when the history is the same. Thread-safe.
 */
class EditStamps(private val file: File?) {
    private val map = HashMap<Int, Long>()
    private var dirty = false

    init { load() }

    @Synchronized operator fun get(imgid: Int): Long = map[imgid] ?: 0L

    @Synchronized operator fun set(imgid: Int, value: Long) {
        if (map.put(imgid, value) != value) dirty = true
    }

    /** a history changed in a way the app cannot hash (paste, discard, style): a new stamp */
    fun bump(imgid: Int, now: Long = System.nanoTime()) { set(imgid, now xor (imgid.toLong() shl 32)) }

    @Synchronized fun remove(imgid: Int) { if (map.remove(imgid) != null) dirty = true }

    @Synchronized fun save() {
        val f = file ?: return
        if (!dirty) return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".part")
            tmp.writeText(map.entries.joinToString("\n") { "${it.key}=${java.lang.Long.toHexString(it.value)}" })
            tmp.renameTo(f)
            dirty = false
        }
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            f.readLines().forEach { line ->
                val k = line.substringBefore('=').trim().toIntOrNull() ?: return@forEach
                val v = runCatching { java.lang.Long.parseUnsignedLong(line.substringAfter('=').trim(), 16) }.getOrNull() ?: return@forEach
                map[k] = v
            }
        }
    }
}
