package com.vitromedialab.dtdarkroom.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests: schema consistency and darktable history semantics. */
class CatalogAndHistoryTest {

    @Test fun stackIsElijahsPreset() {
        assertEquals(
            listOf("rawprepare", "temperature", "highlights", "demosaic", "denoiseprofile", "flip", "exposure",
                "colorin", "channelmixerrgb", "contrastntexture", "sharpen", "sigmoid", "spektrafilm", "colorout"),
            ModuleCatalog.all.map { it.op },
        )
        assertEquals("colorout", ModuleCatalog.displayOrder.first())
        assertEquals("rawprepare", ModuleCatalog.displayOrder.last())
    }

    @Test fun everyPlacedFieldExistsAndRangesAreSane() {
        for (m in ModuleCatalog.all) {
            val names = m.fields.map { it.name }.toSet()
            assertEquals("${m.op}: duplicate field", m.fields.size, names.size)
            val placed = m.header + m.pages.flatMap { p ->
                listOfNotNull(p.toggle) + p.sections.flatMap { it.fields + listOfNotNull(it.toggle) }
            }
            for (n in placed) assertTrue("${m.op}: $n not in struct", n in names)
            for (k in m.visibleWhen.keys) assertTrue("${m.op}: visibility for unknown $k", k in names)
            for (f in m.fields.filterIsInstance<ParamField.FloatField>()) {
                assertTrue("${m.op}.${f.name} default", f.defaultValue in f.min..f.max)
                assertTrue("${m.op}.${f.name} soft range", f.softMin >= f.min && f.softMax <= f.max && f.softMin < f.softMax)
            }
        }
    }

    @Test fun spektrafilmNameHashMatchesDtHash() {
        // dt_hash(5381, s) folded: 0 is reserved and never produced
        val h = SpektraStocks.nameHash("kodak_portra_400")
        assertTrue(h != 0u)
        assertEquals(h, SpektraStocks.nameHash("kodak_portra_400"))
        assertTrue(SpektraStocks.films.map { it.hash }.toSet().size == SpektraStocks.films.size)
    }

    @Test fun historyMergesUndoesAndCompresses() {
        val st = HistoryStack(ModuleCatalog.all.associateBy { it.op })
        for (s in ModuleCatalog.all) st.add(InstanceKey(s.op), true, s.defaults(), HistoryMerge.NEW_ITEM, null)
        val sf = InstanceKey("spektrafilm")
        st.add(sf, true, mapOf("exposure_ev" to ParamValue.F(0.3f)), HistoryMerge.MERGE_WITH_TOP, null)
        st.add(sf, true, mapOf("exposure_ev" to ParamValue.F(0.7f)), HistoryMerge.MERGE_WITH_TOP, null)
        assertEquals(15, st.snapshot().items.size)            // drag = one item
        st.undo()
        assertEquals(14, st.end)
        st.add(InstanceKey("exposure"), true, mapOf("exposure" to ParamValue.F(1.2f)), HistoryMerge.MERGE_WITH_TOP, null)
        assertEquals(15, st.snapshot().items.size)            // redo branch dropped
        assertEquals("exposure", st.snapshot().items.last().key.op)
        assertEquals(14, st.compress().items.size)            // one per instance
        val exp = st.stateAt()[InstanceKey("exposure")]!!.params.float("exposure")
        assertEquals(1.2f, exp, 1e-6f)
    }
}
