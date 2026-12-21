package com.vitromedialab.dtdarkroom.ui.library

/**
 * Lighttable selection: a set of imgids plus the anchor of the last single pick (for ranges).
 * Immutable; every operation returns a new selection. Pure Kotlin, unit tested.
 *
 * Grid gestures: long-press starts a selection (or, with one already active, selects the range
 * from the anchor); a tap while a selection is active toggles; "select all" takes the roll.
 */
data class Selection(val ids: Set<Int> = emptySet(), val anchor: Int? = null) {
    val active: Boolean get() = ids.isNotEmpty()
    val size: Int get() = ids.size
    operator fun contains(id: Int) = id in ids

    fun toggle(id: Int): Selection =
        if (id in ids) Selection(ids - id, anchor.takeIf { it != id && ids.size > 1 })
        else Selection(ids + id, id)

    /** long-press: starts with [id], or adds the range anchor..[id] (in [order]) to an active selection */
    fun longPress(id: Int, order: List<Int>): Selection = if (!active) Selection(setOf(id), id) else range(id, order)

    /** adds everything between the anchor and [to] (inclusive) in grid [order] */
    fun range(to: Int, order: List<Int>): Selection {
        val a = anchor?.let { order.indexOf(it) } ?: -1
        val b = order.indexOf(to)
        if (b < 0) return this
        if (a < 0) return Selection(ids + to, to)
        val (lo, hi) = if (a <= b) a to b else b to a
        return Selection(ids + order.subList(lo, hi + 1), to)
    }

    fun selectAll(order: List<Int>): Selection = Selection(order.toSet(), anchor ?: order.firstOrNull())

    fun invert(order: List<Int>): Selection = Selection(order.filter { it !in ids }.toSet(), null)

    fun clear(): Selection = EMPTY

    /** after the roll changed (removed duplicates, a new roll): only ids still there */
    fun retain(present: Collection<Int>): Selection {
        val keep = ids.filter { it in present }.toSet()
        return if (keep.size == ids.size) this else Selection(keep, anchor?.takeIf { it in keep })
    }

    /** the selected ids in grid order */
    fun ordered(order: List<Int>): List<Int> = order.filter { it in ids }

    companion object {
        val EMPTY = Selection()

        /**
         * The images an action works on: the selection, or the one [current] image when nothing
         * is selected (darktable's "act on hover / selection").
         */
        fun targets(order: List<Int>, selection: Selection, current: Int?): List<Int> = when {
            selection.active -> selection.ordered(order)
            current != null && current in order -> listOf(current)
            else -> emptyList()
        }

        /** paste targets: the selection or the whole roll, never the copy source itself */
        fun pasteTargets(order: List<Int>, selection: Selection, wholeRoll: Boolean, source: Int): List<Int> =
            (if (wholeRoll || !selection.active) order else selection.ordered(order)).filter { it != source }
    }
}
