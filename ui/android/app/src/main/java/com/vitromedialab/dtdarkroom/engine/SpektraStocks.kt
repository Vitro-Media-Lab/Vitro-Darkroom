package com.vitromedialab.dtdarkroom.engine

/*
 * spektrafilm stock identities. In the real module the stock list comes from
 * the installed data pack at runtime; these are the stocks the source refers
 * to by name (presets in spektrafilm.c, tests), which is what the published
 * pack carries as of master 022da78. The native engine replaces this list with
 * the pack's own (DarkroomEngine.dynamicChoices("spektrafilm", "film_hash")).
 */
object SpektraStocks {

    /** spektrafilm.c _name_hash(): darktable's dt_hash (djb2, xor variant,
     *  64 bit, seed 5381) folded to 32 bits; 0 is reserved. */
    fun nameHash(stock: String): UInt {
        var h = 5381UL
        for (b in stock.encodeToByteArray()) h = ((h shl 5) + h) xor (b.toUByte().toULong())
        val h32 = (h xor (h shr 32)).toUInt()
        return if (h32 == 0u) 1u else h32
    }

    enum class Kind(val label: String) {
        NEGATIVE("color negative"), CINE("cine negative"), POSITIVE("slide"), BW("black and white")
    }

    data class Stock(
        val id: String,          // profile file base name, hashed into film_hash / paper_hash
        val name: String,
        val kind: Kind,
        val iso: Int,
        /** Placeholder look parameters used ONLY by FakeEngine's CPU preview. */
        val fakeSat: Float = 1f,
        val fakeWarm: Float = 0f,
        val fakeContrast: Float = 1f,
    ) { val hash get() = nameHash(id) }

    data class Paper(val id: String, val name: String, val cine: Boolean = false) {
        val hash get() = nameHash(id)
    }

    val films = listOf(
        Stock("kodak_portra_400", "Kodak Portra 400", Kind.NEGATIVE, 400, 0.92f, 0.04f, 0.95f),
        Stock("kodak_portra_800", "Kodak Portra 800", Kind.NEGATIVE, 800, 0.95f, 0.05f, 1.0f),
        Stock("kodak_gold_200", "Kodak Gold 200", Kind.NEGATIVE, 200, 1.08f, 0.08f, 1.02f),
        Stock("fujifilm_c200", "Fujifilm C200", Kind.NEGATIVE, 200, 1.0f, -0.03f, 1.0f),
        Stock("fujifilm_xtra_400", "Fujifilm Superia X-TRA 400", Kind.NEGATIVE, 400, 1.1f, -0.02f, 1.05f),
        Stock("kodak_vision3_250d", "Kodak Vision3 250D", Kind.CINE, 250, 0.95f, 0.02f, 0.9f),
        Stock("kodak_vision3_200t", "Kodak Vision3 200T", Kind.CINE, 200, 0.95f, -0.06f, 0.9f),
        Stock("kodak_vision3_500t", "Kodak Vision3 500T", Kind.CINE, 500, 0.92f, -0.06f, 0.88f),
        Stock("fujifilm_velvia_100", "Fujifilm Velvia 100", Kind.POSITIVE, 100, 1.35f, 0.0f, 1.25f),
        Stock("kodak_kodachrome_64", "Kodak Kodachrome 64", Kind.POSITIVE, 64, 1.15f, 0.05f, 1.2f),
        Stock("kodak_trix", "Kodak Tri-X 400", Kind.BW, 400, 0f, 0f, 1.1f),
        Stock("kodak_doublex", "Kodak Double-X 5222", Kind.BW, 250, 0f, 0f, 1.05f),
    )

    val papers = listOf(
        Paper("kodak_endura_premier", "Kodak Endura Premier"),
        Paper("kodak_portra_endura", "Kodak Portra Endura"),
        Paper("kodak_supra_endura", "Kodak Supra Endura"),
        Paper("kodak_ultra_endura", "Kodak Ultra Endura"),
        Paper("fujifilm_crystal_archive_typeii", "Fujifilm Crystal Archive Type II"),
        Paper("kodak_2383", "Kodak Vision 2383", cine = true),
        Paper("kodak_2393", "Kodak Vision Premier 2393", cine = true),
    )

    fun film(hash: UInt): Stock = films.firstOrNull { it.hash == hash } ?: films.first()
    fun paper(hash: UInt): Paper? = papers.firstOrNull { it.hash == hash }

    fun filmChoices() = films.map {
        Choice(it.hash.toInt(), it.name, it.kind.label, "ISO ${it.iso}")
    }

    /** paper_hash choices. Value 0 = auto (the film's target print); "none"
     *  is not a paper hash but the scan_film toggle, which the UI shows in the
     *  same picker exactly as the GTK module does (SF_COMBO_SCAN_FILM). */
    fun paperChoices() = papers.map {
        Choice(it.hash.toInt(), it.name, if (it.cine) "cine print" else "photographic paper")
    }
}
