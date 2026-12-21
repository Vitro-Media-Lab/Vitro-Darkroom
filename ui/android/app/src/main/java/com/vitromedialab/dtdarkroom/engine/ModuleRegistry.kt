package com.vitromedialab.dtdarkroom.engine

import android.content.Context
import org.json.JSONObject

/**
 * Every module the app offers beyond the hand-written ModuleCatalog, with panels generated from
 * darktable's own param introspection (dte_module_schema_json: name, type, min, max, default,
 * enum values) and hand-tuned layouts (labels from the params' $DESCRIPTION comments, sections,
 * units) for the important ones. Pipe order is darktable's v5.0 order (src/common/iop_order.c).
 */
object ModuleRegistry {

    /** darktable v5.0 iop order, the default for new raw edits */
    val pipeOrder: List<String> = ("rawprepare invert temperature rasterfile highlights cacorrect hotpixels rawdenoise " +
        "demosaic demosaicscale denoiseprofile bilateral rotatepixels scalepixels lens cacorrectrgb hazeremoval ashift " +
        "flip enlargecanvas overlay clipping liquify spots retouch exposure mask_manager tonemap toneequal crop " +
        "graduatednd profile_gamma equalizer colorin channelmixerrgb contrastntexture diffuse censorize negadoctor " +
        "blurs primaries nlmeans colorchecker neutral defringe atrous lowpass highpass sharpen colortransfer " +
        "colormapping channelmixer basicadj colorharmonizer colorbalance colorequal colorbalancergb satcurvergb " +
        "rgbcurve rgblevels basecurve filmic sigmoid agx filmicrgb spektrafilm lut3d colisa tonecurve levels shadhi " +
        "zonesystem globaltonemap relight bilat colorcorrection colorcontrast velvia vibrance colorzones bloom " +
        "colorize lowlight monochrome grain soften splittoning vignette colorreconstruct finalscale colorout clahe " +
        "overexposed rawoverexposed dither borders watermark gamma").split(' ')
    private val orderIndex = pipeOrder.withIndex().associate { it.value to it.index }
    fun orderOf(op: String) = orderIndex[op] ?: Int.MAX_VALUE

    /** modules offered in the full list besides ModuleCatalog's (op to darktable name and group) */
    val extras: Map<String, Pair<String, ModuleGroup>> = linkedMapOf(
        "hotpixels" to ("hot pixels" to ModuleGroup.CORRECT),
        "cacorrect" to ("raw chromatic aberrations" to ModuleGroup.CORRECT),
        "lens" to ("lens correction" to ModuleGroup.CORRECT),
        "cacorrectrgb" to ("chromatic aberrations" to ModuleGroup.CORRECT),
        "hazeremoval" to ("haze removal" to ModuleGroup.CORRECT),
        "ashift" to ("rotate and perspective" to ModuleGroup.BASE),
        "toneequal" to ("tone equalizer" to ModuleGroup.TONE),
        "crop" to ("crop" to ModuleGroup.BASE),
        "diffuse" to ("diffuse or sharpen" to ModuleGroup.CORRECT),
        "primaries" to ("rgb primaries" to ModuleGroup.COLOR),
        "colorbalancergb" to ("color balance rgb" to ModuleGroup.COLOR),
        "rgbcurve" to ("rgb curve" to ModuleGroup.TONE),
        "rgblevels" to ("rgb levels" to ModuleGroup.TONE),
        "agx" to ("AgX" to ModuleGroup.TONE),
        "filmicrgb" to ("filmic rgb" to ModuleGroup.TONE),
        "bilat" to ("local contrast" to ModuleGroup.EFFECT),
        "colorzones" to ("color zones" to ModuleGroup.COLOR),
        "grain" to ("grain" to ModuleGroup.EFFECT),
        "vignette" to ("vignetting" to ModuleGroup.EFFECT),
        "borders" to ("framing" to ModuleGroup.EFFECT),
    )

    /** engine/catalog/modules.json (modules agent), shipped as assets/dt/modules.json: op -> entry
     *  with darktable's field descriptions ($DESCRIPTION), enum value descriptions and sections */
    @Volatile var catalog: Map<String, JSONObject> = emptyMap()
        private set

    fun loadCatalog(ctx: Context) {
        val root = runCatching {
            ctx.assets.open("dt/modules.json").use { JSONObject(it.reader().readText()) }
        }.getOrNull() ?: return
        val a = root.optJSONArray("modules") ?: return
        catalog = (0 until a.length()).map { a.getJSONObject(it) }.associateBy { it.optString("op") }
    }

    /** the catalog's modules a user can add (not internal, hidden or deprecated) */
    fun catalogOffers(): Map<String, Pair<String, ModuleGroup>> = catalog.filterValues {
        !it.optBoolean("internal") && !it.optBoolean("hidden") && !it.optBoolean("deprecated")
    }.mapValues { (op, m) ->
        val groups = m.optJSONArray("groups")?.let { g -> (0 until g.length()).map { g.getString(it) } }.orEmpty()
        m.optString("name", op) to (extras[op]?.second ?: groupOf(groups))
    }

    /** array data the curve / levels editors own (not shown as sliders) */
    val editorArrays = setOf("curve_nodes", "curve_num_nodes", "curve_type", "curve", "levels")

    /** fields darktable keeps for its GUI or future use: never shown */
    fun isHidden(op: String, n: String) = n.startsWith("last_drawn_") || n.startsWith("last_quad_") ||
        n.startsWith("reserved") || n.startsWith("checker_box") ||
        (op == "ashift" && n in setOf("cl", "cr", "ct", "cb")) || (op == "lens" && n == "has_been_set") ||
        (op == "colorzones" && n == "splines_version")

    /** pipeline plumbing darktable does not offer as a module to the user */
    val plumbing = setOf("gamma", "mask_manager", "finalscale", "demosaicscale", "overexposed", "rawoverexposed",
        "colorout", "colorin", "rasterfile")

    /** darktable's module groups (dte_module_info_json "groups") to the app's */
    fun groupOf(groups: List<String>): ModuleGroup = when {
        groups.any { "tone" in it } -> ModuleGroup.TONE
        groups.any { "color" in it || "grading" in it } -> ModuleGroup.COLOR
        groups.any { "correct" in it } -> ModuleGroup.CORRECT
        groups.any { "effect" in it } -> ModuleGroup.EFFECT
        groups.any { "basic" in it || "base" in it } -> ModuleGroup.BASE
        else -> ModuleGroup.TECHNICAL
    }

    /** geometry modules: a change moves or resizes the processed image */
    val geometry = setOf("rawprepare", "flip", "crop", "ashift", "lens", "borders", "clipping", "finalscale",
        "scalepixels", "rotatepixels", "enlargecanvas", "demosaic")

    /** "detail_level" -> "detail level"; enum "DT_IOP_X_MODE_FAST" (common prefix stripped) -> "fast" */
    fun pretty(name: String) = name.replace('_', ' ').lowercase().trim()

    private fun enumChoices(values: List<Pair<String, Int>>): List<Choice> {
        if (values.isEmpty()) return emptyList()
        var prefix = values.first().first
        for ((n, _) in values) while (!n.startsWith(prefix)) prefix = prefix.dropLast(1)
        prefix = prefix.substring(0, prefix.lastIndexOf('_') + 1)
        return values.map { (n, v) -> Choice(v, pretty(n.removePrefix(prefix)).ifEmpty { pretty(n) }) }
    }

    /** Generic schema from dte_module_schema_json; hand-tuned layout applied when there is one. */
    fun generate(op: String, name: String, group: ModuleGroup, json: String): ModuleSchema? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val arr = o.optJSONArray("fields") ?: return null
        // display labels from the catalog: field description, enum value descriptions
        val cat = catalog[op]?.optJSONObject("schema")?.optJSONArray("fields")
        val desc = HashMap<String, String>(); val enumDesc = HashMap<String, Map<String, String>>()
        if (cat != null) for (i in 0 until cat.length()) {
            val c = cat.getJSONObject(i); val n = c.optString("name")
            c.optString("description").takeIf { it.isNotBlank() }?.let { desc[n] = it }
            c.optJSONArray("values")?.let { v ->
                enumDesc[n] = (0 until v.length()).map { v.getJSONObject(it) }
                    .filter { it.optString("description").isNotBlank() }.associate { it.optString("name") to it.optString("description") }
            }
        }
        // arrays (patch 0013: one field per element, "red[1]", "curve_nodes[0][5].x"): elements of
        // plain arrays become grouped rows; curve/levels data stays hidden (the curve editors own it)
        val groups = LinkedHashMap<String, MutableList<String>>()
        fun elementLabel(n: String): String {
            desc[n]?.let { return it }
            val base = n.substringBefore('[')
            val idx = Regex("""\[(\d+)]""").findAll(n).map { it.groupValues[1].toInt() }.toList()
            val dims = catalog[op]?.optJSONObject("arrays")?.optJSONObject(base)?.optJSONArray("dims")
            val last = idx.lastOrNull() ?: 0
            val n1 = dims?.let { it.optInt(it.length() - 1) } ?: 0
            val tag = if (n1 in 3..4) listOf("red", "green", "blue", "4th")[last] else "${last + 1}"
            return "${pretty(base)} $tag"
        }
        val fields = ArrayList<ParamField>()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val n = f.getString("name")
            val lo = f.optDouble("min", 0.0); val hi = f.optDouble("max", 1.0); val def = f.optDouble("default", 0.0)
            val type = f.getString("type")
            val isElement = n.contains('[')
            if (isHidden(op, n) || (isElement && n.substringBefore('[') in editorArrays)) {
                fields += ParamField.HiddenField(n, when (type) {
                    "float", "double" -> ParamValue.F(def.toFloat())
                    "bool" -> ParamValue.B(def != 0.0)
                    "int", "uint", "short", "ushort", "int8", "uint8" -> ParamValue.I(def.toInt())
                    else -> continue
                })
                continue
            }
            if (isElement) groups.getOrPut(n.substringBefore('[')) { ArrayList() } += n
            fun label(n: String) = if (isElement) elementLabel(n) else desc[n] ?: pretty(n)
            fields += when (type) {
                "float", "double" -> {
                    val wide = hi - lo > 1e6
                    val sl = if (wide) def - maxOf(1.0, kotlin.math.abs(def)) else lo
                    val sh = if (wide) def + maxOf(1.0, kotlin.math.abs(def)) else hi
                    ParamField.FloatField(n, label(n), lo.toFloat(), hi.toFloat(), def.toFloat(),
                        softMin = sl.toFloat(), softMax = sh.toFloat(), digits = if (sh - sl > 50) 1 else 3)
                }
                "int", "uint", "short", "ushort", "int8", "uint8" -> {
                    val l = lo.coerceAtLeast(def - 1000.0); val h = hi.coerceAtMost(def + 1000.0)
                    ParamField.IntField(n, label(n), l.toInt(), h.toInt(), def.toInt())
                }
                "bool" -> ParamField.BoolField(n, label(n), f.optBoolean("default", def != 0.0))
                "enum" -> {
                    val vals = f.optJSONArray("values")?.let { v ->
                        (0 until v.length()).map { j -> v.getJSONObject(j).let { it.getString("name") to it.getInt("value") } }
                    }.orEmpty()
                    val ed = enumDesc[n].orEmpty()
                    val choices = enumChoices(vals).mapIndexed { j, c -> ed[vals[j].first]?.let { c.copy(label = it) } ?: c }
                    if (choices.isEmpty()) continue
                    ParamField.EnumField(n, label(n), choices,
                        if (f.has("default")) f.optInt("default", choices.first().value) else choices.first().value)
                }
                else -> continue
            }
        }
        val inGroups = groups.values.flatten().toSet()
        val plain = fields.filter { it !is ParamField.HiddenField && it.name !in inGroups }.map { it.name }
        val base = ModuleSchema(op, o.optInt("params_version", 1), catalog[op]?.optString("name")?.takeIf { it.isNotBlank() } ?: name,
            group, fields,
            pages = listOf(Page("", listOf(Section("", plain)) + groups.map { (b, els) -> Section(pretty(b), els) })))
        return layouts[op]?.let { tune(base, it) } ?: base
    }

    // ------------------------------------------------------------------ hand-tuned layouts

    /** label, unit, display factor, digits, soft range */
    private data class F(val label: String, val unit: String = "", val factor: Float = 1f, val digits: Int = 2,
                         val soft: ClosedFloatingPointRange<Float>? = null)
    private data class Layout(val pages: List<Pair<String, List<Pair<String, List<Pair<String, F>>>>>>,
                              val hidden: Set<String> = emptySet())

    private fun tune(base: ModuleSchema, l: Layout): ModuleSchema {
        val spec = l.pages.flatMap { p -> p.second.flatMap { s -> s.second } }.toMap()
        val fields = base.fields.map { f ->
            val s = spec[f.name] ?: return@map if (f.name in l.hidden) ParamField.HiddenField(f.name, f.default) else f
            when (f) {
                is ParamField.FloatField -> f.copy(label = s.label, unit = s.unit, factor = s.factor, digits = s.digits,
                    softMin = s.soft?.start ?: f.softMin, softMax = s.soft?.endInclusive ?: f.softMax)
                is ParamField.IntField -> f.copy(label = s.label, unit = s.unit)
                is ParamField.BoolField -> f.copy(label = s.label)
                is ParamField.EnumField -> f.copy(label = s.label)
                else -> f
            }
        }
        val known = fields.map { it.name }.toSet()
        val pages = l.pages.map { (title, secs) ->
            Page(title, secs.map { (st, fs) -> Section(st, fs.map { it.first }.filter { it in known }) })
        }
        // fields the layout does not place stay reachable under "other"
        val placed = spec.keys + l.hidden
        val rest = fields.filter { it.name !in placed && it !is ParamField.HiddenField }.map { it.name }
        val withRest = if (rest.isEmpty()) pages else pages.dropLast(1) +
            pages.last().copy(sections = pages.last().sections + Section("other", rest, collapsedByDefault = true))
        return base.copy(fields = fields, pages = withRest)
    }

    private val layouts: Map<String, Layout> = mapOf(
        "colorbalancergb" to Layout(listOf(
            "master" to listOf(
                "" to listOf("hue_angle" to F("hue shift", "°", digits = 1), "vibrance" to F("global vibrance", "%", 100f, 1),
                    "contrast" to F("contrast", "%", 100f, 1)),
                "linear chroma grading" to listOf("chroma_global" to F("global chroma", "%", 100f, 1),
                    "chroma_shadows" to F("shadows", "%", 100f, 1), "chroma_midtones" to F("mid-tones", "%", 100f, 1),
                    "chroma_highlights" to F("highlights", "%", 100f, 1)),
                "perceptual saturation grading" to listOf("saturation_global" to F("global saturation", "%", 100f, 1),
                    "saturation_shadows" to F("shadows", "%", 100f, 1), "saturation_midtones" to F("mid-tones", "%", 100f, 1),
                    "saturation_highlights" to F("highlights", "%", 100f, 1)),
                "perceptual brilliance grading" to listOf("brilliance_global" to F("global brilliance", "%", 100f, 1),
                    "brilliance_shadows" to F("shadows", "%", 100f, 1), "brilliance_midtones" to F("mid-tones", "%", 100f, 1),
                    "brilliance_highlights" to F("highlights", "%", 100f, 1)),
            ),
            "4 ways" to listOf(
                "global offset" to listOf("global_Y" to F("luminance", "%", 100f, 2, -0.05f..0.05f),
                    "global_H" to F("hue", "°", digits = 1), "global_C" to F("chroma", "%", 100f, 2, 0f..0.05f)),
                "shadows lift" to listOf("shadows_Y" to F("luminance", "%", 100f, 1, -0.5f..0.5f),
                    "shadows_H" to F("hue", "°", digits = 1), "shadows_C" to F("chroma", "%", 100f, 1, 0f..0.5f)),
                "highlights gain" to listOf("highlights_Y" to F("luminance", "%", 100f, 1, -0.5f..0.5f),
                    "highlights_H" to F("hue", "°", digits = 1), "highlights_C" to F("chroma", "%", 100f, 1, 0f..0.5f)),
                "power" to listOf("midtones_Y" to F("luminance", "%", 100f, 1, -0.5f..0.5f),
                    "midtones_H" to F("hue", "°", digits = 1), "midtones_C" to F("chroma", "%", 100f, 1, 0f..0.5f)),
            ),
            "masks" to listOf(
                "" to listOf("saturation_formula" to F("saturation formula"),
                    "white_fulcrum" to F("white fulcrum", " EV", digits = 2, soft = -2f..2f),
                    "shadows_weight" to F("shadows fall-off", "%", 100f, 1), "highlights_weight" to F("highlights fall-off", "%", 100f, 1),
                    "mask_grey_fulcrum" to F("mask middle-gray fulcrum", "%", 100f, 1),
                    "grey_fulcrum" to F("contrast gray fulcrum", "%", 100f, 1)),
            ),
        )),
        "toneequal" to Layout(listOf(
            "simple" to listOf(
                "" to listOf("noise" to F("-8 EV (blacks)", " EV"), "ultra_deep_blacks" to F("-7 EV (deep shadows)", " EV"),
                    "deep_blacks" to F("-6 EV (shadows)", " EV"), "blacks" to F("-5 EV (light shadows)", " EV"),
                    "shadows" to F("-4 EV (mid-tones)", " EV"), "midtones" to F("-3 EV (dark highlights)", " EV"),
                    "highlights" to F("-2 EV (highlights)", " EV"), "whites" to F("-1 EV (whites)", " EV"),
                    "speculars" to F("+0 EV (speculars)", " EV")),
            ),
            "masking" to listOf(
                "" to listOf("method" to F("luminance estimator"), "details" to F("preserve details"),
                    "iterations" to F("filter diffusion"), "blending" to F("smoothing diameter", "%", digits = 1, soft = 1f..25f),
                    "feathering" to F("edges refinement/feathering", digits = 2, soft = 0.1f..50f),
                    "quantization" to F("mask quantization", " EV"),
                    "exposure_boost" to F("mask exposure compensation", " EV", soft = -4f..4f),
                    "contrast_boost" to F("mask contrast compensation", " EV", soft = -4f..4f)),
            ),
        ), hidden = setOf("smoothing")),
        "filmicrgb" to Layout(listOf(
            "scene" to listOf("" to listOf(
                "white_point_source" to F("white relative exposure", " EV", digits = 2, soft = 2f..8f),
                "black_point_source" to F("black relative exposure", " EV", digits = 2, soft = -14f..-3f),
                "security_factor" to F("dynamic range scaling", "%", digits = 1, soft = -50f..50f),
                "grey_point_source" to F("middle gray luminance", "%", digits = 2, soft = 1f..50f))),
            "reconstruct" to listOf("" to listOf(
                "enable_highlight_reconstruction" to F("enable highlight reconstruction"),
                "reconstruct_threshold" to F("threshold", " EV"), "reconstruct_feather" to F("transition", " EV"),
                "reconstruct_bloom_vs_details" to F("bloom / reconstruct", "%", digits = 1),
                "reconstruct_grey_vs_color" to F("gray / colorful details", "%", digits = 1),
                "reconstruct_structure_vs_texture" to F("structure / texture", "%", digits = 1),
                "high_quality_reconstruction" to F("iterations of high-quality reconstruction"))),
            "look" to listOf("" to listOf(
                "contrast" to F("contrast", digits = 3, soft = 0.5f..3f),
                "latitude" to F("latitude", "%", digits = 1, soft = 0.01f..50f),
                "balance" to F("shadows / highlights balance", "%", digits = 1),
                "saturation" to F("extreme luminance saturation", "%", digits = 1, soft = -50f..50f))),
            "display" to listOf("" to listOf(
                "black_point_target" to F("target black luminance", "%", digits = 4, soft = 0f..2f),
                "grey_point_target" to F("target middle gray", "%", digits = 2),
                "white_point_target" to F("target white luminance", "%", digits = 1, soft = 50f..150f))),
            "options" to listOf("" to listOf(
                "version" to F("color science"), "preserve_color" to F("preserve chrominance"),
                "auto_hardness" to F("auto adjust hardness"), "output_power" to F("hardness", digits = 2),
                "shadows" to F("contrast in shadows"), "highlights" to F("contrast in highlights"),
                "compensate_icc_black" to F("compensate output ICC profile black point"),
                "custom_grey" to F("use custom middle-gray values"),
                "noise_level" to F("add noise in highlights"), "noise_distribution" to F("type of noise"),
                "spline_version" to F("spline handling"))),
        )),
        "ashift" to Layout(listOf(
            "manual" to listOf(
                "rotation" to listOf("rotation" to F("rotation", "°", digits = 2, soft = -10f..10f)),
                "perspective" to listOf("lensshift_v" to F("vertical keystone", digits = 3, soft = -1f..1f),
                    "lensshift_h" to F("horizontal keystone", digits = 3, soft = -1f..1f),
                    "shear" to F("shear", digits = 3)),
                "options" to listOf("cropmode" to F("automatic cropping"), "mode" to F("lens model"),
                    "f_length" to F("focal length", " mm", digits = 0, soft = 10f..300f),
                    "crop_factor" to F("crop factor", digits = 2, soft = 1f..2f),
                    "orthocorr" to F("lens dependence", "%", digits = 0), "aspect" to F("aspect adjust", digits = 3)),
            ),
        ), hidden = setOf("cl", "cr", "ct", "cb", "last_drawn_lines_count")),
        "crop" to Layout(listOf(
            "crop" to listOf("" to listOf("cx" to F("left", "%", 100f, 1), "cy" to F("top", "%", 100f, 1),
                "cw" to F("right", "%", 100f, 1), "ch" to F("bottom", "%", 100f, 1))),
        ), hidden = setOf("ratio_n", "ratio_d")),
    )
}
