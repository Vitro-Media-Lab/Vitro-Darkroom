package com.vitromedialab.dtdarkroom.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * spektrafilm stock lists from the pack. REFERENCE was computed on the host by darktable's own
 * code: dt_hash() from src/common/darktable.h and _name_hash() from src/iop/spektrafilm.c,
 * copied verbatim into a C program and run over the 31 profile names of pack 0.3.3.
 */
class SpektraPackTest {

    private val REFERENCE = mapOf(
        "fujifilm_c200" to 3332492511u,
        "fujifilm_crystal_archive_typeii" to 1775387951u,
        "fujifilm_pro_400h" to 2081451280u,
        "fujifilm_provia_100f" to 3327690568u,
        "fujifilm_velvia_100" to 2389588109u,
        "fujifilm_xtra_400" to 4073173558u,
        "kodak_2302" to 3709788541u,
        "kodak_2383" to 3709738612u,
        "kodak_2393" to 3709738517u,
        "kodak_doublex" to 270417667u,
        "kodak_ektachrome_100" to 64004834u,
        "kodak_ektacolor_edge" to 383048564u,
        "kodak_ektar_100" to 1644073115u,
        "kodak_endura_premier" to 830359118u,
        "kodak_gold_200" to 492890692u,
        "kodak_kodachrome_64" to 3941244881u,
        "kodak_portra_160" to 2476064243u,
        "kodak_portra_400" to 2476060976u,
        "kodak_portra_800" to 2476076604u,
        "kodak_portra_800_push1" to 2348839251u,
        "kodak_portra_800_push2" to 2348839248u,
        "kodak_portra_endura" to 322937553u,
        "kodak_supra_endura" to 3304141669u,
        "kodak_trix" to 3724345609u,
        "kodak_ultra_endura" to 322850138u,
        "kodak_ultramax_400" to 261771385u,
        "kodak_verita_200d" to 829174299u,
        "kodak_vision3_200t" to 3960633645u,
        "kodak_vision3_250d" to 3960707000u,
        "kodak_vision3_500t" to 3960671306u,
        "kodak_vision3_50d" to 2725316598u,
    )

    private val packDir = File(System.getProperty("dt.spektraPack")
        ?: "/home/claude/work/src/darktable-spektrafilm/packs/0.3.3")

    @Test fun nameHashMatchesDarktable() {
        assertEquals(31, REFERENCE.size)
        for ((stock, h) in REFERENCE) assertEquals(stock, h, SpektraStocks.nameHash(stock))
    }

    @Test fun packGivesAll31WithDarktableHashesAndSections() {
        assumeTrue("pack not on this machine: $packDir", File(packDir, "profiles").isDirectory)
        val all = SpektraPack.scan(listOf(File(packDir, "profiles")))
        assertEquals(REFERENCE.keys, all.map { it.stock }.toSet())
        for (p in all) assertEquals(p.stock, REFERENCE.getValue(p.stock), p.hash)

        val films = SpektraPack.filmChoices(all)
        val papers = SpektraPack.paperChoices(all)
        assertEquals(31, films.size + papers.size)
        fun group(c: List<Choice>, label: String) = c.first { it.label == label }.group
        assertEquals("negative color", group(films, "Kodak Portra 160"))
        assertEquals("negative color", group(films, "Kodak Vision3 50D"))
        assertEquals("negative monochrome", group(films, "Kodak Double-X 5222"))
        assertEquals("positive color", group(films, "Fujifilm Provia 100F"))
        assertEquals("positive monochrome", group(films, "Kodak Tri-X 7266"))
        assertEquals("monochrome", group(papers, "Kodak Print Film 2302"))
        assertEquals("color", group(papers, "Kodak Portra Endura"))
        for (s in listOf("fujifilm_pro_400h", "fujifilm_provia_100f", "kodak_2302", "kodak_ektachrome_100",
            "kodak_ektacolor_edge", "kodak_ektar_100", "kodak_portra_160", "kodak_portra_800_push1",
            "kodak_portra_800_push2", "kodak_ultramax_400", "kodak_verita_200d", "kodak_vision3_50d"))
            assertTrue(s, (films + papers).any { it.value == REFERENCE.getValue(s).toInt() })
        // natural order inside a section: 50D before 200T
        val cine = films.map { it.label }.filter { it.startsWith("Kodak Vision3") }
        assertEquals(listOf("Kodak Vision3 50D", "Kodak Vision3 200T", "Kodak Vision3 250D", "Kodak Vision3 500T"), cine)
    }
}
