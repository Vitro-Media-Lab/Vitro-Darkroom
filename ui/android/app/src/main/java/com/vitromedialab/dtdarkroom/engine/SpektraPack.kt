package com.vitromedialab.dtdarkroom.engine

import java.io.File

/**
 * spektrafilm film and paper lists read at runtime from the installed profile packs, the way
 * darktable's spektrafilm.c builds its comboboxes (_scan_profiles, _shorten_name, _nat_cmp and
 * the film/paper sections in gui_update):
 *  - every <pack>/profiles/[*].json; only the "info" header is read
 *  - stock = info.stock, else the file name without .json; hash = _name_hash(stock)
 *    (SpektraStocks.nameHash: dt_hash djb2-xor from 5381, folded to 32 bits, 0 -> 1)
 *  - info.stage == "printing" -> paper, else film
 *  - film sections: positive = info.type == "positive", bw = info.channel_model == "bw":
 *    "negative color", "negative monochrome", "positive color", "positive monochrome"
 *  - paper sections: "color", "monochrome"
 *  - display name: info.name minus " Professional", " Negative Film", " Reversal Film";
 *    natural order (numbers compared numerically, ASCII case-insensitive)
 * Plain JVM (no org.json) so the unit tests run it against the real pack.
 */
object SpektraPack {

    data class Profile(
        val stock: String, val name: String, val printing: Boolean, val positive: Boolean, val bw: Boolean,
        val targetPrint: String?,
    ) {
        val hash: UInt get() = SpektraStocks.nameHash(stock)
        val group: String get() = if (printing) (if (bw) "monochrome" else "color")
            else (if (positive) "positive " else "negative ") + (if (bw) "monochrome" else "color")
    }

    /** Profile directories under darktable's datadir: packs/[*]/profiles, then the hand-install dir. */
    fun profileDirs(datadir: File): List<File> {
        val sf = File(datadir, "spektrafilm")
        val packs = File(sf, "packs").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
        return (packs.map { File(it, "profiles") } + File(sf, "profiles")).filter { it.isDirectory }
    }

    /** All profiles in [dirs], one per stock (first directory wins), in darktable's display order. */
    fun scan(dirs: List<File>): List<Profile> {
        val seen = LinkedHashMap<String, Profile>()
        for (d in dirs) {
            for (f in d.listFiles()?.sortedBy { it.name }.orEmpty()) {
                if (!f.name.endsWith(".json")) continue
                val p = runCatching { read(f) }.getOrNull() ?: continue
                seen.putIfAbsent(p.stock, p)
            }
        }
        return seen.values.sortedWith { a, b -> natCmp(a.name, b.name) }
    }

    private val sectionsFilm = listOf("negative color", "negative monochrome", "positive color", "positive monochrome")
    private val sectionsPaper = listOf("color", "monochrome")

    fun filmChoices(all: List<Profile>): List<Choice> {
        val names = all.associate { it.stock to it.name }
        return sectionsFilm.flatMap { s ->
            all.filter { !it.printing && it.group == s }.map { p ->
                Choice(p.hash.toInt(), p.name, s, p.targetPrint?.let { t -> "prints on ${names[t] ?: t}" })
            }
        }
    }

    fun paperChoices(all: List<Profile>): List<Choice> = sectionsPaper.flatMap { s ->
        all.filter { it.printing && it.group == s }.map { p -> Choice(p.hash.toInt(), p.name, s) }
    }

    /** Choices from dte_list_film_profiles_json (darktable's own scan): default pack first, one per stock. */
    fun choicesFromEngine(json: String, paper: Boolean): List<Choice> {
        val o = org.json.JSONObject(json)
        val packs = o.optJSONArray("packs") ?: return emptyList()
        val def = o.optString("default_pack")
        val order = (0 until packs.length()).map { packs.getJSONObject(it) }.sortedBy { if (it.optString("dir") == def) 0 else 1 }
        val seen = LinkedHashMap<String, org.json.JSONObject>()
        for (p in order) {
            val a = p.optJSONArray("profiles") ?: continue
            for (i in 0 until a.length()) a.getJSONObject(i).let { seen.putIfAbsent(it.optString("stock"), it) }
        }
        val names = seen.mapValues { it.value.optString("name", it.key) }
        // darktable's list order is kept; sections in darktable's order
        val sections = if (paper) sectionsPaper else sectionsFilm
        val want = if (paper) "paper" else "film"
        return sections.flatMap { sec ->
            seen.values.filter { it.optString("kind") == want && it.optString("group") == sec }.map { p ->
                val cls = p.optString("class")
                val tp = p.optString("target_print").takeIf { it.isNotEmpty() }?.let { names[it] ?: it }
                Choice(p.optLong("hash").toInt(), p.optString("name"), sec,
                    listOfNotNull(cls.takeIf { it.isNotEmpty() && !paper }, tp?.let { "prints on $it" }).joinToString(", ").ifEmpty { null })
            }
        }
    }

    fun read(f: File): Profile? {
        val head = f.inputStream().use { i -> val b = ByteArray(65536); val n = i.read(b); if (n <= 0) "" else String(b, 0, n, Charsets.UTF_8) }
        val text = if ("\"info\"" in head) head else f.readText()
        val k = text.indexOf("\"info\"")
        if (k < 0) return null
        val start = text.indexOf('{', k)
        if (start < 0) return null
        @Suppress("UNCHECKED_CAST")
        val info = (Json(text, start).value() as? Map<String, Any?>) ?: return null
        val stock = (info["stock"] as? String)?.takeIf { it.isNotEmpty() } ?: f.name.removeSuffix(".json")
        val name = shorten((info["name"] as? String)?.takeIf { it.isNotEmpty() } ?: stock)
        return Profile(stock, name, info["stage"] == "printing", info["type"] == "positive",
            info["channel_model"] == "bw", info["target_print"] as? String)
    }

    fun shorten(s: String): String {
        var r = s
        for (filler in listOf(" Professional", " Negative Film", " Reversal Film")) {
            val at = r.indexOf(filler)
            if (at >= 0) r = r.removeRange(at, at + filler.length)
        }
        return r
    }

    /** spektrafilm.c _nat_cmp */
    fun natCmp(a: String, b: String): Int {
        var i = 0; var j = 0
        while (true) {
            if (i >= a.length) return if (j >= b.length) 0 else -1
            if (j >= b.length) return 1
            val da = a[i] in '0'..'9'; val db = b[j] in '0'..'9'
            if (da && db) {
                var va = 0L; var vb = 0L
                while (i < a.length && a[i] in '0'..'9') { va = va * 10 + (a[i] - '0'); i++ }
                while (j < b.length && b[j] in '0'..'9') { vb = vb * 10 + (b[j] - '0'); j++ }
                if (va != vb) return if (va < vb) -1 else 1
            } else if (da != db) {
                return if (da) -1 else 1
            } else {
                val ca = a[i].lowercaseChar(); val cb = b[j].lowercaseChar()
                if (ca != cb) return if (ca < cb) -1 else 1
                i++; j++
            }
        }
    }

    /** Minimal JSON reader for the info object (strings, numbers, literals, nesting). */
    private class Json(val s: String, var p: Int) {
        fun value(): Any? {
            ws()
            return when (s[p]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> { p += 4; true }; 'f' -> { p += 5; false }; 'n' -> { p += 4; null }
                else -> num()
            }
        }
        private fun ws() { while (p < s.length && s[p].isWhitespace()) p++ }
        private fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>(); p++; ws()
            if (s[p] == '}') { p++; return m }
            while (true) {
                ws(); val k = str(); ws(); p++ /* : */
                m[k] = value(); ws()
                if (s[p++] == '}') return m
            }
        }
        private fun arr(): List<Any?> {
            val l = ArrayList<Any?>(); p++; ws()
            if (s[p] == ']') { p++; return l }
            while (true) { l += value(); ws(); if (s[p++] == ']') return l }
        }
        private fun str(): String {
            val b = StringBuilder(); p++
            while (true) {
                val c = s[p++]
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> when (val e = s[p++]) {
                        'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r')
                        'b' -> b.append('\b'); 'f' -> b.append('\u000c')
                        'u' -> { b.append(s.substring(p, p + 4).toInt(16).toChar()); p += 4 }
                        else -> b.append(e)
                    }
                    else -> b.append(c)
                }
            }
        }
        private fun num(): Double {
            val st = p
            while (p < s.length && (s[p].isDigit() || s[p] in "+-.eE")) p++
            return s.substring(st, p).toDouble()
        }
    }
}
