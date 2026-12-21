package com.vitromedialab.dtdarkroom.engine

import java.util.Locale

/*
 * darktable-style history, pure Kotlin. Used by FakeEngine; the native engine
 * keeps history inside libdarktable (dev->history / dev->history_end) and only
 * reports HistoryState snapshots, so this class is not on that path.
 *
 * Semantics copied from src/develop/develop.c:
 *  - an item is (op, multi_priority, module version, enabled, params)
 *  - adding while history_end < size drops the items above history_end
 *  - a change to the same instance as the top item replaces the top item
 *    instead of adding one (dt_dev_add_history_item merging), unless the
 *    caller forces a new item
 *  - compress keeps one item per instance (the last active one) and drops
 *    everything above history_end
 *  - the pipe state at history_end N is: module defaults, then items 0..N-1
 *    applied in order
 */
class HistoryStack(private val schemas: Map<String, ModuleSchema>) {

    private val items = ArrayList<HistoryItem>()
    var end: Int = 0
        private set

    fun snapshot() = HistoryState(items.toList(), end)

    fun clear() { items.clear(); end = 0 }

    fun replaceAll(newItems: List<HistoryItem>, newEnd: Int = newItems.size) {
        items.clear()
        items.addAll(newItems.mapIndexed { i, it -> it.copy(num = i) })
        end = newEnd.coerceIn(0, items.size)
    }

    fun add(key: InstanceKey, enabled: Boolean, params: ParamValues, merge: HistoryMerge,
            previous: ParamValues?): HistoryState {
        // editing after an undo discards the redo branch, as darktable does
        while (items.size > end) items.removeAt(items.size - 1)
        val schema = schemas[key.op] ?: error("unknown module ${key.op}")
        val top = items.lastOrNull()
        val label = describe(schema, enabled, params, previous ?: schema.defaults())
        val item = HistoryItem(items.size, key, schema.version, enabled, params, label)
        if (merge == HistoryMerge.MERGE_WITH_TOP && top != null && top.key == key) {
            // keep the label relative to the state before the merged run began
            val before = stateAt(items.size - 1)[key]?.params ?: schema.defaults()
            items[items.size - 1] = item.copy(num = top.num, label = describe(schema, enabled, params, before))
        } else {
            items.add(item)
        }
        end = items.size
        return snapshot()
    }

    fun undo(): HistoryState { if (end > 0) end--; return snapshot() }
    fun redo(): HistoryState { if (end < items.size) end++; return snapshot() }
    fun jumpTo(n: Int): HistoryState { end = n.coerceIn(0, items.size); return snapshot() }

    fun compress(): HistoryState {
        val active = items.subList(0, end)
        val lastPerInstance = LinkedHashMap<InstanceKey, HistoryItem>()
        for (it in active) { lastPerInstance.remove(it.key); lastPerInstance[it.key] = it }
        replaceAll(lastPerInstance.values.toList())
        return snapshot()
    }

    /** Pipe state after applying items 0 until [n]. Instances that never got
     *  a history item are absent; callers fill them with defaults. */
    fun stateAt(n: Int = end): Map<InstanceKey, ModuleState> {
        val out = LinkedHashMap<InstanceKey, ModuleState>()
        for (i in 0 until n.coerceIn(0, items.size)) {
            val it = items[i]
            val base = out[it.key]?.params ?: schemas.getValue(it.key.op).defaults()
            out[it.key] = ModuleState(it.key, it.moduleVersion, it.enabled, base + it.params)
        }
        return out
    }

    companion object {
        /** Short label like darktable's history tooltip: the fields that changed. */
        fun describe(schema: ModuleSchema, enabled: Boolean, now: ParamValues, before: ParamValues): String {
            if (!enabled) return "${schema.name}: off"
            val changed = now.filter { (k, v) -> before[k] != v }.keys
            if (changed.isEmpty()) return schema.name
            val parts = changed.take(2).map { k ->
                val field = schema.field(k)
                val v = now.getValue(k)
                when {
                    field is ParamField.FloatField && v is ParamValue.F ->
                        "${field.label} ${fmt(field, v.v)}"
                    field is ParamField.EnumField && v is ParamValue.E ->
                        "${field.label} ${field.choices.firstOrNull { it.value == v.v }?.label ?: v.v}"
                    field is ParamField.BoolField && v is ParamValue.B ->
                        "${field.label} ${if (v.v) "on" else "off"}"
                    field != null -> "${field.label} $v"
                    else -> "$k $v"
                }
            }
            val more = if (changed.size > 2) " +${changed.size - 2}" else ""
            return "${schema.name}: ${parts.joinToString(", ")}$more"
        }

        fun fmt(field: ParamField.FloatField, stored: Float): String {
            val d = field.toDisplay(stored)
            val sign = if (field.min < 0f && d > 0f) "+" else ""
            return sign + String.format(Locale.US, "%.${field.digits}f", d) + field.unit
        }
    }
}
