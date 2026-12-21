package com.vitromedialab.dtdarkroom.engine

/*
 * Param schemas. Pure Kotlin, no Android types, so it can be unit tested and
 * type-checked off-device.
 *
 * A schema has two layers:
 *  1. fields: one entry per params-struct member, with name, type, hard range
 *     and default exactly as darktable's introspection reports them
 *     ($MIN / $MAX / $DEFAULT / $DESCRIPTION in src/iop/<op>.c).
 *  2. presentation: pages, sections, soft ranges, display factor, unit. darktable
 *     keeps these in gui_init() C code (dt_bauhaus_slider_set_soft_range,
 *     _set_factor, _set_format, notebook pages, collapsible sections), which
 *     introspection does not expose. For the native engine they come from a
 *     small hand-maintained JSON overlay per module (see ENGINE_CONTRACT.md).
 */

/** A value of one param field. Kept typed so history labels and XMP encoding
 *  are unambiguous. */
sealed interface ParamValue {
    data class F(val v: Float) : ParamValue { override fun toString() = v.toString() }
    data class I(val v: Int) : ParamValue { override fun toString() = v.toString() }
    data class B(val v: Boolean) : ParamValue { override fun toString() = v.toString() }
    /** enum fields carry darktable's integer enum value, not a list position. */
    data class E(val v: Int) : ParamValue { override fun toString() = "enum($v)" }
    /** uint32 hash fields (spektrafilm film_hash, paper_hash). */
    data class H(val v: UInt) : ParamValue { override fun toString() = "0x" + v.toString(16) }
    /** Engine-owned bytes the UI never edits: char[] profile filenames,
     *  denoiseprofile's noise fit arrays, checker boxes. Round-tripped as-is. */
    data class Raw(val bytes: ByteArray = ByteArray(0)) : ParamValue {
        override fun equals(other: Any?) = other is Raw && bytes.contentEquals(other.bytes)
        override fun hashCode() = bytes.contentHashCode()
        override fun toString() = "raw(${bytes.size})"
    }
}

typealias ParamValues = Map<String, ParamValue>

fun ParamValues.float(name: String, fallback: Float = 0f): Float =
    when (val v = this[name]) {
        is ParamValue.F -> v.v
        is ParamValue.I -> v.v.toFloat()
        else -> fallback
    }

fun ParamValues.bool(name: String, fallback: Boolean = false): Boolean =
    (this[name] as? ParamValue.B)?.v ?: fallback

fun ParamValues.enumValue(name: String, fallback: Int = 0): Int =
    (this[name] as? ParamValue.E)?.v ?: fallback

fun ParamValues.hash(name: String): UInt = (this[name] as? ParamValue.H)?.v ?: 0u

data class Choice(
    val value: Int,                 // enum value, or hash.toInt() for hash choices
    val label: String,
    val group: String? = null,      // e.g. "color negative", "cine", "still"
    val detail: String? = null,     // secondary line in pickers
)

sealed interface ParamField {
    val name: String                // C field name, the key in ParamValues
    val label: String               // $DESCRIPTION, or the field name when absent
    val tooltip: String?
    val default: ParamValue

    /** Array members are flattened as "name[i]", the same path syntax
     *  darktable's introspection uses (dt_bauhaus_slider_from_params(self, "saturation[0]")). */
    data class FloatField(
        override val name: String,
        override val label: String,
        val min: Float,
        val max: Float,
        val defaultValue: Float,
        /** GUI drag range; values outside it stay reachable by typing. */
        val softMin: Float = min,
        val softMax: Float = max,
        /** display = stored * factor (darktable dt_bauhaus_slider_set_factor). */
        val factor: Float = 1f,
        /** display offset, applied after factor (dt_bauhaus_slider_set_offset). */
        val offset: Float = 0f,
        val digits: Int = 2,
        val unit: String = "",
        override val tooltip: String? = null,
    ) : ParamField {
        override val default get() = ParamValue.F(defaultValue)
        fun toDisplay(v: Float) = v * factor + offset
        fun fromDisplay(d: Float) = (d - offset) / factor
    }

    data class IntField(
        override val name: String,
        override val label: String,
        val min: Int,
        val max: Int,
        val defaultValue: Int,
        val unit: String = "",
        override val tooltip: String? = null,
    ) : ParamField {
        override val default get() = ParamValue.I(defaultValue)
    }

    data class BoolField(
        override val name: String,
        override val label: String,
        val defaultValue: Boolean,
        override val tooltip: String? = null,
    ) : ParamField {
        override val default get() = ParamValue.B(defaultValue)
    }

    data class EnumField(
        override val name: String,
        override val label: String,
        val choices: List<Choice>,
        val defaultValue: Int,
        override val tooltip: String? = null,
    ) : ParamField {
        override val default get() = ParamValue.E(defaultValue)
    }

    /** uint32 whose valid values come from DarkroomEngine.dynamicChoices().
     *  0 has a module-defined meaning (spektrafilm: "first stock" / "auto"). */
    data class HashChoiceField(
        override val name: String,
        override val label: String,
        val zeroLabel: String,
        override val tooltip: String? = null,
    ) : ParamField {
        override val default get() = ParamValue.H(0u)
    }

    /** Present in the struct, round-tripped untouched, never shown. */
    data class HiddenField(
        override val name: String,
        override val default: ParamValue,
    ) : ParamField {
        override val label get() = name
        override val tooltip: String? get() = null
    }
}

/** A collapsible group of controls. [toggle] names a bool field that enables
 *  the whole section (spektrafilm diffusion_on, grain_on, ...). */
data class Section(
    val title: String,
    val fields: List<String>,
    val toggle: String? = null,
    val collapsedByDefault: Boolean = false,
)

/** A tab inside a module panel (spektrafilm: film / print / grain / halation / scanner).
 *  [toggle] is a page-level master switch (spektrafilm grain_on, halation_on). */
data class Page(val title: String, val sections: List<Section>, val toggle: String? = null)

enum class ModuleGroup(val label: String) {
    FILM("film"), BASE("base"), TONE("tone"), COLOR("color"), CORRECT("correct"), EFFECT("effect"), TECHNICAL("technical")
}

data class ModuleSchema(
    val op: String,
    val version: Int,               // DT_MODULE_INTROSPECTION version
    val name: String,               // darktable's name() for the module
    val group: ModuleGroup,
    val fields: List<ParamField>,
    /** Controls shown above the tabs (spektrafilm: film stock, paper, format). */
    val header: List<String> = emptyList(),
    val pages: List<Page>,
    val defaultEnabled: Boolean = false,
    /** Modules darktable will not let you switch off (demosaic for raws). */
    val alwaysOn: Boolean = false,
    /** Field visibility that depends on other params (highlights method,
     *  demosaic method). Mirrors gui_changed() logic in the module's C file. */
    val visibleWhen: Map<String, (ParamValues) -> Boolean> = emptyMap(),
    /** Named display presets for a float field, e.g. spektrafilm film formats.
     *  Picking one writes the value; the slider stays for custom values. */
    val valuePresets: Map<String, List<Pair<String, Float>>> = emptyMap(),
) {
    fun isVisible(field: String, values: ParamValues) = visibleWhen[field]?.invoke(values) ?: true
    private val byName = fields.associateBy { it.name }
    fun field(name: String): ParamField? = byName[name]
    fun defaults(): ParamValues = fields.associate { it.name to it.default }
}
