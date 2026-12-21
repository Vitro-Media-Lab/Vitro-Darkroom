package com.vitromedialab.dtdarkroom.ui.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lighttable selection: long-press starts / extends, tap toggles, actions take selection or current. */
class SelectionTest {
    private val order = listOf(10, 11, 12, 13, 14, 15)

    @Test fun longPressStartsThenExtendsARange() {
        var s = Selection.EMPTY.longPress(11, order)
        assertEquals(setOf(11), s.ids); assertEquals(11, s.anchor)
        s = s.longPress(14, order)
        assertEquals(setOf(11, 12, 13, 14), s.ids)
        // backwards from the new anchor
        s = s.toggle(15).longPress(13, order)
        assertEquals(setOf(11, 12, 13, 14, 15), s.ids)
    }

    @Test fun tapToggles() {
        var s = Selection.EMPTY.toggle(12).toggle(13)
        assertEquals(setOf(12, 13), s.ids)
        s = s.toggle(12)
        assertEquals(setOf(13), s.ids)
        s = s.toggle(13)
        assertFalse(s.active)
        assertEquals(null, s.anchor)
    }

    @Test fun allInvertClearRetain() {
        val all = Selection.EMPTY.selectAll(order)
        assertEquals(order.toSet(), all.ids)
        val inv = Selection(setOf(10, 15)).invert(order)
        assertEquals(setOf(11, 12, 13, 14), inv.ids)
        assertFalse(all.clear().active)
        // a removed duplicate leaves the selection
        val r = Selection(setOf(11, 12), anchor = 12).retain(listOf(10, 11, 13))
        assertEquals(setOf(11), r.ids); assertEquals(null, r.anchor)
        val same = Selection(setOf(11)); assertTrue(same.retain(order) === same)
    }

    @Test fun orderedFollowsTheGrid() {
        assertEquals(listOf(11, 14), Selection(setOf(14, 11)).ordered(order))
    }

    @Test fun targetsAreSelectionElseCurrent() {
        assertEquals(listOf(12, 13), Selection.targets(order, Selection(setOf(13, 12)), current = 10))
        assertEquals(listOf(10), Selection.targets(order, Selection.EMPTY, current = 10))
        assertEquals(emptyList<Int>(), Selection.targets(order, Selection.EMPTY, current = 99))
        assertEquals(emptyList<Int>(), Selection.targets(order, Selection.EMPTY, current = null))
    }

    @Test fun pasteNeverTargetsTheSource() {
        assertEquals(listOf(12, 14), Selection.pasteTargets(order, Selection(setOf(11, 12, 14)), wholeRoll = false, source = 11))
        assertEquals(listOf(10, 12, 13, 14, 15), Selection.pasteTargets(order, Selection(setOf(12)), wholeRoll = true, source = 11))
        assertEquals(listOf(10, 12, 13, 14, 15), Selection.pasteTargets(order, Selection.EMPTY, wholeRoll = false, source = 11))
    }

    @Test fun rangeWithoutAnchorJustAdds() {
        val s = Selection(setOf(10), anchor = null).range(13, order)
        assertEquals(setOf(10, 13), s.ids)
        assertEquals(s, s.range(99, order))   // not in the grid: unchanged
    }
}
