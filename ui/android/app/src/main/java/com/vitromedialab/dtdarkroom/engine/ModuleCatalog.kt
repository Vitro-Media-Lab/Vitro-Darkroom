package com.vitromedialab.dtdarkroom.engine

import com.vitromedialab.dtdarkroom.engine.ParamField.BoolField
import com.vitromedialab.dtdarkroom.engine.ParamField.EnumField
import com.vitromedialab.dtdarkroom.engine.ParamField.FloatField
import com.vitromedialab.dtdarkroom.engine.ParamField.HashChoiceField
import com.vitromedialab.dtdarkroom.engine.ParamField.HiddenField
import com.vitromedialab.dtdarkroom.engine.ParamField.IntField

/*
 * Hand-transcribed schemas from darktable master 022da78 (2026-12-11).
 * Every field name, hard range and default below is copied from the params
 * struct introspection comments in src/iop/<op>.c. Soft ranges, units, display
 * factors, pages and sections are copied from each module's gui_init().
 *
 * Field ORDER matches the C struct. That matters: the native engine serializes
 * ParamValues into the struct by introspection offset, and the order here is
 * also the order the XMP blob decodes in.
 *
 * The native engine will generate this from libdarktable at runtime (see
 * ENGINE_CONTRACT.md). Until then this file is the source of truth for the UI.
 */
object ModuleCatalog {

    private const val RAD_2_DEG = 57.29578f

    private fun f(
        name: String, label: String, min: Float, max: Float, def: Float,
        soft: ClosedFloatingPointRange<Float>? = null, unit: String = "",
        digits: Int = 2, factor: Float = 1f, tip: String? = null,
    ) = FloatField(
        name, label, min, max, def,
        softMin = soft?.start ?: min, softMax = soft?.endInclusive ?: max,
        factor = factor, digits = digits, unit = unit, tooltip = tip,
    )

    private fun pct(name: String, label: String, min: Float, max: Float, def: Float,
                    soft: ClosedFloatingPointRange<Float>? = null, digits: Int = 1) =
        f(name, label, min, max, def, soft, unit = "%", digits = digits, factor = 100f)

    private fun b(name: String, label: String, def: Boolean, tip: String? = null) =
        BoolField(name, label, def, tip)

    private fun e(name: String, label: String, def: Int, vararg c: Pair<Int, String>) =
        EnumField(name, label, c.map { Choice(it.first, it.second) }, def)

    // ------------------------------------------------------------------------
    // spektrafilm  (src/iop/spektrafilm.c, DT_MODULE_INTROSPECTION(3, ...))
    // ------------------------------------------------------------------------

    private val diffusionFamilies = arrayOf(
        0 to "black pro-mist", 1 to "glimmerglass", 2 to "pro-mist", 3 to "cinebloom",
    )

    val spektrafilm = ModuleSchema(
        op = "spektrafilm", version = 3, name = "spektrafilm", group = ModuleGroup.FILM,
        fields = listOf(
            HashChoiceField("film_hash", "film stock", zeroLabel = "first available",
                tooltip = "film emulsion (spektrafilm filming profile)"),
            HiddenField("lut_hash", ParamValue.H(0u)),
            HashChoiceField("paper_hash", "print paper", zeroLabel = "auto (film's target print)",
                tooltip = "print paper. \"none\" views the developed film directly; \"auto\" uses the paper named in the film stock's profile."),
            f("exposure_ev", "film exposure", -12f, 12f, 0f, -4f..4f, " EV"),
            f("print_exposure_ev", "print exposure compensation", -3f, 3f, 0f, unit = " EV"),
            b("print_auto_exposure", "auto print exposure", false),
            f("print_contrast", "print gamma", 0.5f, 2f, 1f),
            f("filter_m", "filtration M", -60f, 60f, 0f, unit = " CC", digits = 1),
            f("filter_y", "filtration Y", -60f, 60f, 0f, unit = " CC", digits = 1),
            f("couplers_amount", "DIR couplers", 0f, 1f, 1f),
            f("couplers_diffusion_um", "inhibitor spread", 0f, 60f, 20f, unit = " µm", digits = 1),
            f("couplers_tail_um", "spread tail", 0f, 400f, 200f, unit = " µm", digits = 0),
            f("couplers_tail_weight", "tail weight", 0f, 1f, 0.03f, digits = 3),
            f("couplers_inhibition_same", "same-layer inhibition", 0f, 3f, 1f),
            f("couplers_inhibition_inter", "interlayer inhibition", 0f, 3f, 1f),
            f("preflash_exposure", "preflash exposure", 0f, 2f, 0f, 0f..0.5f, digits = 3),
            f("preflash_m_shift", "preflash M filter shift", -60f, 60f, 0f, unit = " CC", digits = 1),
            f("preflash_y_shift", "preflash Y filter shift", -60f, 60f, 0f, unit = " CC", digits = 1),
            b("scan_film", "scan the film (skip print)", false),
            b("halation_on", "enable halation and scatter", true),
            f("scatter_amount", "scatter amount", 0f, 1f, 1f),
            f("scatter_scale", "scatter size", 0.2f, 4f, 1f, 0.2f..1.5f),
            f("halation_amount", "halation strength", 0f, 8f, 1f, 0f..2f),
            f("halation_scale", "halation size", 0.2f, 4f, 1f),
            f("boost_ev", "highlight boost", 0f, 10f, 0f, unit = " EV"),
            f("boost_range", "boost range", 0f, 1f, 0.3f),
            f("protect_ev", "boost protect", 0f, 6f, 4f, unit = " EV"),
            b("diffusion_on", "enable diffusion filter", false),
            e("diffusion_filter_family", "diffusion filter type", 0, *diffusionFamilies),
            f("diffusion_strength", "diffusion strength", 0f, 2f, 0.5f),
            f("diffusion_scale", "diffusion size", 0.2f, 4f, 1f),
            f("diffusion_warmth", "diffusion halo warmth", -1.5f, 1.5f, 0f),
            b("print_diffusion_on", "enable print diffusion", false),
            e("print_diffusion_filter_family", "print diffusion filter type", 0, *diffusionFamilies),
            f("print_diffusion_strength", "print diffusion strength", 0f, 2f, 0.5f),
            f("print_diffusion_scale", "print diffusion size", 0.2f, 4f, 1f),
            f("print_diffusion_warmth", "print diffusion halo warmth", -1.5f, 1.5f, 0f),
            b("grain_on", "enable grain", true),
            f("grain_amount", "grain strength", 0f, 8f, 1f, 0f..2f),
            f("grain_blur", "grain blur", 0.2f, 4f, 1f,
                tip = "softens grain without changing the particle population; depends on magnification"),
            f("grain_granularity", "granularity", 0f, 4f, 1f, 0.25f..2.5f,
                tip = "scale on the stock's rms granularity; the control that makes grain coarser"),
            f("grain_uniformity", "uniformity", 0.5f, 1.03f, 1f, 0.9f..1.02f, digits = 3),
            f("grain_sublayer_scale", "sublayer particle scale", 0f, 2f, 1f),
            f("grain_density_min", "density floor", 0f, 4f, 1f, 0.25f..2.5f),
            f("grain_dye_cloud", "dye cloud size", 0f, 4f, 1f),
            f("film_format_mm", "frame long edge", 5f, 250f, 36f, 8f..130f, " mm", digits = 1,
                tip = "long edge of the film frame. a smaller format shows grain, halation and diffusion larger at the same print size."),
            f("output_luminance_boost", "pre-compression boost", 0.5f, 4f, 1f),
            f("output_scale", "post-compression scale", 0.5f, 4f, 1f),
            f("grain_usm_sigma", "recovery radius", 0f, 3f, 0.7f),
            f("grain_usm_amount", "recovery strength", 0f, 2f, 1.5f),
            f("film_gamma_factor", "development gamma", 0.25f, 4f, 1f, 0.25f..2f),
            f("film_gamma_factor_fast", "fast layer gamma", 0.25f, 4f, 1f, 0.25f..2f),
            f("film_gamma_factor_slow", "slow layer gamma", 0.25f, 4f, 1f, 0.25f..2f),
            f("film_developer_exhaustion", "developer exhaustion", 0f, 1f, 0f),
            f("push_pull_stops", "push/pull", -4f, 4f, 0f, unit = " stops"),
            f("scan_blur", "scanner blur", 0f, 4f, 0f),
            f("scan_usm_sigma", "scanner sharpen radius", 0f, 3f, 0.7f),
            f("scan_usm_amount", "scanner sharpen strength", 0f, 2f, 0.7f),
            f("glare_percent", "viewing glare", 0f, 1f, 0f),
            f("development_min", "development time", 0f, 15f, 0f, unit = " min", digits = 1),
            f("print_development_min", "development time", 0f, 15f, 0f, unit = " min", digits = 1),
            b("adaptation_bandwidth", "bandwidth adaptation", true),
            b("adaptation_surface", "surface adaptation", false),
            b("gamut_compress", "gamut compression", true,
                tip = "gates both the chroma knee and the OkLab lightness knee; off also lets highlights run brighter"),
            f("print_gamma_r", "print gamma red", 0.5f, 2f, 1f),
            f("print_gamma_g", "print gamma green", 0.5f, 2f, 1f),
            f("print_gamma_b", "print gamma blue", 0.5f, 2f, 1f),
            HiddenField("grain_blur_base", ParamValue.F(0.89f)),
            HiddenField("upsampling_hash", ParamValue.H(0u)),
            HiddenField("pack_hash", ParamValue.H(0u)),
            b("scan_black_correction", "black point correction", false),
            b("scan_white_correction", "white point correction", false),
            f("scan_black_level", "black level", -0.1f, 1f, 0.01f, -0.1f..0.1f, digits = 3),
            f("scan_white_level", "white level", 0f, 1f, 0.98f, 0.8f..1f, digits = 3),
        ),
        header = listOf("film_hash", "paper_hash", "film_format_mm"),
        pages = listOf(
            Page("film", listOf(
                Section("exposure", listOf("exposure_ev", "push_pull_stops")),
                Section("chemistry", listOf("development_min", "film_gamma_factor",
                    "film_gamma_factor_fast", "film_gamma_factor_slow", "film_developer_exhaustion"),
                    collapsedByDefault = true),
                Section("DIR couplers", listOf("couplers_amount", "couplers_inhibition_same",
                    "couplers_inhibition_inter", "couplers_diffusion_um", "couplers_tail_um",
                    "couplers_tail_weight"), collapsedByDefault = true),
                Section("diffusion", listOf("diffusion_filter_family", "diffusion_strength",
                    "diffusion_scale", "diffusion_warmth"), toggle = "diffusion_on",
                    collapsedByDefault = true),
                Section("advanced", listOf("adaptation_bandwidth", "adaptation_surface",
                    "gamut_compress"), collapsedByDefault = true),
            )),
            Page("print", listOf(
                Section("exposure", listOf("print_exposure_ev", "print_auto_exposure", "print_contrast")),
                Section("filtration", listOf("filter_m", "filter_y")),
                Section("chemistry", listOf("print_development_min", "print_gamma_r",
                    "print_gamma_g", "print_gamma_b"), collapsedByDefault = true),
                Section("preflash", listOf("preflash_exposure", "preflash_m_shift",
                    "preflash_y_shift"), collapsedByDefault = true),
                Section("diffusion", listOf("print_diffusion_filter_family",
                    "print_diffusion_strength", "print_diffusion_scale", "print_diffusion_warmth"),
                    toggle = "print_diffusion_on", collapsedByDefault = true),
            )),
            Page("grain", toggle = "grain_on", sections = listOf(
                Section("emulsion", listOf("grain_granularity", "grain_amount", "grain_uniformity",
                    "grain_sublayer_scale", "grain_density_min")),
                Section("texture", listOf("grain_blur", "grain_dye_cloud", "grain_usm_sigma",
                    "grain_usm_amount"), collapsedByDefault = true),
            )),
            Page("halation", toggle = "halation_on", sections = listOf(
                Section("scatter", listOf("scatter_amount", "scatter_scale")),
                Section("halation", listOf("halation_amount", "halation_scale")),
                Section("highlight boost", listOf("boost_ev", "boost_range", "protect_ev"),
                    collapsedByDefault = true),
            )),
            Page("scanner", listOf(
                Section("output", listOf("output_luminance_boost", "output_scale")),
                Section("sharpness", listOf("scan_blur", "scan_usm_sigma", "scan_usm_amount")),
                Section("glare", listOf("glare_percent"), collapsedByDefault = true),
                Section("black and white point", listOf("scan_black_correction", "scan_black_level",
                    "scan_white_correction", "scan_white_level"), collapsedByDefault = true),
            )),
        ),
        visibleWhen = mapOf(
            // print-stage controls are meaningless when scanning the film directly
            "print_exposure_ev" to { v -> !v.bool("scan_film") },
            "print_auto_exposure" to { v -> !v.bool("scan_film") },
            "print_contrast" to { v -> !v.bool("scan_film") },
            "filter_m" to { v -> !v.bool("scan_film") },
            "filter_y" to { v -> !v.bool("scan_film") },
            "scan_black_level" to { v -> v.bool("scan_black_correction") },
            "scan_white_level" to { v -> v.bool("scan_white_correction") },
        ),
        valuePresets = mapOf(
            // _format_presets[] in spektrafilm.c: gauge name -> frame long edge in mm
            "film_format_mm" to listOf(
                "half-frame" to 24f, "35mm" to 36f, "6x6" to 56f, "6x7" to 69f, "6x9" to 84f,
                "4x5" to 120f, "8x10" to 244f,
                "Super 8" to 5.79f, "16mm" to 10.26f, "Super 16" to 12.52f, "Super 35" to 24.89f,
                "VistaVision" to 37.72f, "65mm 5-perf" to 52.63f, "IMAX 15-perf" to 69.6f,
            ),
        ),
    )

    // ------------------------------------------------------------------------
    // exposure  (v7)
    // ------------------------------------------------------------------------
    val exposure = ModuleSchema(
        op = "exposure", version = 7, name = "exposure", group = ModuleGroup.BASE,
        fields = listOf(
            e("mode", "mode", 0, 0 to "manual", 1 to "automatic"),
            f("black", "black level correction", -1f, 1f, 0f, -0.1f..0.1f, digits = 4),
            f("exposure", "exposure", -18f, 18f, 0f, -3f..4f, " EV", digits = 3),
            f("deflicker_percentile", "percentile", 0f, 100f, 50f, unit = "%", digits = 0),
            f("deflicker_target_level", "target level", -18f, 18f, -4f, unit = " EV"),
            b("compensate_exposure_bias", "compensate exposure bias", false),
            b("compensate_hilite_pres", "compensate highlight preservation", true),
        ),
        pages = listOf(Page("", listOf(
            Section("", listOf("mode", "compensate_exposure_bias", "compensate_hilite_pres",
                "exposure", "deflicker_percentile", "deflicker_target_level", "black")),
        ))),
        defaultEnabled = true,
        visibleWhen = mapOf(
            "exposure" to { v -> v.enumValue("mode") == 0 },
            "compensate_exposure_bias" to { v -> v.enumValue("mode") == 0 },
            "deflicker_percentile" to { v -> v.enumValue("mode") == 1 },
            "deflicker_target_level" to { v -> v.enumValue("mode") == 1 },
        ),
    )

    // ------------------------------------------------------------------------
    // sigmoid  (v4)
    // ------------------------------------------------------------------------
    val sigmoid = ModuleSchema(
        op = "sigmoid", version = 4, name = "sigmoid", group = ModuleGroup.TONE,
        fields = listOf(
            f("middle_grey_contrast", "contrast", 0.1f, 10f, 1.5f, 0.7f..3f, digits = 3),
            f("contrast_skewness", "skew", -1f, 1f, 0f),
            pct("display_white_target", "target white", 20f, 1600f, 100f).copy(factor = 1f, softMin = 50f, softMax = 100f),
            f("display_black_target", "target black", 0f, 15f, 0.0152f, 0f..1f, "%", digits = 4),
            e("color_processing", "color processing", 0, 0 to "per channel", 1 to "RGB ratio"),
            f("hue_preservation", "preserve hue", 0f, 100f, 100f, unit = "%", digits = 0),
            pct("red_inset", "red attenuation", 0f, 0.99f, 0f, 0f..0.5f),
            f("red_rotation", "red rotation", -0.4f, 0.4f, 0f, unit = "°", digits = 1, factor = RAD_2_DEG),
            pct("green_inset", "green attenuation", 0f, 0.99f, 0f, 0f..0.5f),
            f("green_rotation", "green rotation", -0.4f, 0.4f, 0f, unit = "°", digits = 1, factor = RAD_2_DEG),
            pct("blue_inset", "blue attenuation", 0f, 0.99f, 0f, 0f..0.5f),
            f("blue_rotation", "blue rotation", -0.4f, 0.4f, 0f, unit = "°", digits = 1, factor = RAD_2_DEG),
            pct("purity", "recover purity", 0f, 1f, 0f, digits = 0),
            e("base_primaries", "base primaries", 0, 0 to "working profile", 1 to "Rec2020",
                2 to "Display P3", 3 to "Adobe RGB (compatible)", 4 to "sRGB"),
            b("white_target_from_output", "follow output peak", true),
        ),
        pages = listOf(Page("", listOf(
            Section("", listOf("middle_grey_contrast", "contrast_skewness", "color_processing", "hue_preservation")),
            Section("primaries", listOf("base_primaries", "red_inset", "red_rotation", "green_inset",
                "green_rotation", "blue_inset", "blue_rotation", "purity"), collapsedByDefault = true),
            Section("display luminance", listOf("white_target_from_output", "display_white_target",
                "display_black_target"), collapsedByDefault = true),
        ))),
        defaultEnabled = true,
        visibleWhen = mapOf(
            "hue_preservation" to { v -> v.enumValue("color_processing") == 0 },
            "display_white_target" to { v -> !v.bool("white_target_from_output", true) },
        ),
    )

    // ------------------------------------------------------------------------
    // white balance  (temperature v5)
    // The GUI's temperature and tint are derived from these coefficients with
    // the camera matrix; see DarkroomEngine.wbCoeffsToTempTint().
    // ------------------------------------------------------------------------
    val temperature = ModuleSchema(
        op = "temperature", version = 5, name = "white balance", group = ModuleGroup.BASE,
        fields = listOf(
            f("red", "red", 0f, 8f, 1f, unit = "", digits = 3),
            f("green", "green", 0f, 8f, 1f, digits = 3),
            f("blue", "blue", 0f, 8f, 1f, digits = 3),
            f("various", "emerald", 0f, 8f, 1f, digits = 3),
            HiddenField("preset", ParamValue.I(0)),
            b("late_correction", "prepare data for color calibration", false),
        ),
        pages = listOf(Page("", listOf(
            Section("channel coefficients", listOf("red", "green", "blue"), collapsedByDefault = true),
            Section("", listOf("late_correction")),
        ))),
        defaultEnabled = true,
        visibleWhen = mapOf("various" to { _ -> false }), // 4-color sensors only
    )

    // ------------------------------------------------------------------------
    // highlight reconstruction  (v5)
    // ------------------------------------------------------------------------
    private const val HL_CLIP = 0; private const val HL_LCH = 1; private const val HL_INPAINT = 2
    private const val HL_LAPLACIAN = 3; private const val HL_SEGMENTS = 4; private const val HL_OPPOSED = 5

    val highlights = ModuleSchema(
        op = "highlights", version = 5, name = "highlight reconstruction", group = ModuleGroup.BASE,
        fields = listOf(
            e("mode", "method", HL_OPPOSED, HL_OPPOSED to "inpaint opposed", HL_LCH to "reconstruct in LCh",
                HL_CLIP to "clip highlights", HL_SEGMENTS to "segmentation based",
                HL_LAPLACIAN to "guided laplacians", HL_INPAINT to "reconstruct color"),
            f("strength", "strength", 0f, 1f, 0f, unit = "%", factor = 100f, digits = 0),
            f("clip", "clipping threshold", 0f, 2f, 1f, digits = 3),
            f("noise_level", "noise level", 0f, 0.5f, 0f, digits = 3),
            IntField("iterations", "iterations", 1, 256, 30),
            e("scales", "diameter of reconstruction", 6, 0 to "2 px", 1 to "4 px", 2 to "8 px",
                3 to "16 px", 4 to "32 px", 5 to "64 px", 6 to "128 px (slow)", 7 to "256 px (slow)",
                8 to "512 px (very slow)", 9 to "1024 px (very slow)", 10 to "2048 px (insanely slow)",
                11 to "4096 px (insanely slow)"),
            f("candidating", "candidating", 0f, 1f, 0.4f, unit = "%", factor = 100f, digits = 0),
            f("combine", "combine", 0f, 8f, 2f, digits = 0),
            e("recovery", "rebuild", 0, 0 to "off", 5 to "generic", 6 to "flat generic",
                1 to "small segments", 2 to "large segments", 3 to "flat small segments",
                4 to "flat large segments"),
            f("solid_color", "inpaint a flat color", 0f, 1f, 0f, unit = "%", factor = 100f, digits = 0),
        ),
        pages = listOf(Page("", listOf(Section("", listOf("mode", "clip", "combine", "candidating",
            "recovery", "strength", "noise_level", "iterations", "scales", "solid_color"))))),
        defaultEnabled = true,
        visibleWhen = mapOf(
            "combine" to { v -> v.enumValue("mode") == HL_SEGMENTS },
            "candidating" to { v -> v.enumValue("mode") == HL_SEGMENTS },
            "recovery" to { v -> v.enumValue("mode") == HL_SEGMENTS },
            "strength" to { v -> v.enumValue("mode") == HL_SEGMENTS && v.enumValue("recovery") != 0 },
            "noise_level" to { v -> v.enumValue("mode") in setOf(HL_LAPLACIAN, HL_SEGMENTS) },
            "iterations" to { v -> v.enumValue("mode") == HL_LAPLACIAN },
            "scales" to { v -> v.enumValue("mode") == HL_LAPLACIAN },
            "solid_color" to { v -> v.enumValue("mode") == HL_LAPLACIAN },
        ),
    )

    // ------------------------------------------------------------------------
    // demosaic  (v8) -- Bayer methods listed; X-Trans methods get their own
    // list from the engine when the open image is X-Trans.
    // ------------------------------------------------------------------------
    private const val DUAL = 2048
    val demosaic = ModuleSchema(
        op = "demosaic", version = 8, name = "demosaic", group = ModuleGroup.TECHNICAL,
        fields = listOf(
            e("green_eq", "match greens", 0, 0 to "disabled", 1 to "local average",
                2 to "full average", 3 to "full and local average"),
            f("median_thrs", "edge threshold", 0f, 1f, 0f, digits = 3),
            e("color_smoothing", "color smoothing", 0, 0 to "disabled", 1 to "once", 2 to "twice",
                3 to "three times", 4 to "four times", 5 to "five times"),
            e("demosaicing_method", "method", 5, 5 to "RCD", 1 to "AMaZE", 6 to "LMMSE", 0 to "PPG",
                2 to "VNG4", (DUAL or 5) to "RCD (dual)", (DUAL or 1) to "AMaZE (dual)",
                3 to "passthrough (monochrome)", 4 to "photosite color (debug)"),
            e("lmmse_refine", "LMMSE refine", 1, 0 to "basic", 1 to "median", 2 to "3x median",
                3 to "refine & medians", 4 to "2x refine + medians"),
            f("dual_thrs", "dual threshold", 0f, 1f, 0.2f, digits = 3),
            f("cs_radius", "radius", 0f, 1.5f, 0.5f, digits = 2),
            f("cs_thrs", "contrast sensitivity", 0f, 1f, 0.4f, digits = 3),
            f("cs_boost", "corner boost", 0f, 1.5f, 0f),
            IntField("cs_iter", "iterations", 1, 25, 8),
            f("cs_center", "sharp center", 0f, 1f, 0f),
            b("cs_enabled", "enabled", false),
            f("moire_thrs", "moire threshold", 0f, 1f, 0f, digits = 3),
            f("moire_mix", "moire mix", 0f, 1f, 0f, digits = 3),
            b("dng_gainmap", "DNG GainMap", true),
        ),
        pages = listOf(Page("", listOf(
            Section("", listOf("demosaicing_method", "dual_thrs", "lmmse_refine", "median_thrs",
                "green_eq", "color_smoothing")),
            Section("capture sharpening", listOf("cs_radius", "cs_thrs", "cs_boost", "cs_center", "cs_iter"),
                toggle = "cs_enabled", collapsedByDefault = true),
            Section("moire", listOf("moire_thrs", "moire_mix"), collapsedByDefault = true),
            Section("", listOf("dng_gainmap")),
        ))),
        defaultEnabled = true,
        alwaysOn = true,
        visibleWhen = mapOf(
            "dual_thrs" to { v -> (v.enumValue("demosaicing_method", 5) and DUAL) != 0 },
            "lmmse_refine" to { v -> v.enumValue("demosaicing_method", 5) == 6 },
            "median_thrs" to { v -> v.enumValue("demosaicing_method", 5) == 0 },
        ),
    )

    // ------------------------------------------------------------------------
    // raw black/white point  (rawprepare v2). Defaults are per camera
    // (reload_defaults reads rawspeed); the values here are a Sony a7R IV.
    // ------------------------------------------------------------------------
    val rawprepare = ModuleSchema(
        op = "rawprepare", version = 2, name = "raw black/white point", group = ModuleGroup.TECHNICAL,
        fields = listOf(
            IntField("left", "crop left", 0, 65535, 0),
            IntField("top", "crop top", 0, 65535, 0),
            IntField("right", "crop right", 0, 65535, 0),
            IntField("bottom", "crop bottom", 0, 65535, 0),
            IntField("raw_black_level_separate[0]", "black level 0", 0, 65535, 512),
            IntField("raw_black_level_separate[1]", "black level 1", 0, 65535, 512),
            IntField("raw_black_level_separate[2]", "black level 2", 0, 65535, 512),
            IntField("raw_black_level_separate[3]", "black level 3", 0, 65535, 512),
            IntField("raw_white_point", "white point", 0, 65535, 16383),
            e("flat_field", "flat field correction", 0, 0 to "disabled", 1 to "embedded GainMap"),
        ),
        pages = listOf(Page("", listOf(
            Section("", listOf("raw_black_level_separate[0]", "raw_black_level_separate[1]",
                "raw_black_level_separate[2]", "raw_black_level_separate[3]", "raw_white_point",
                "flat_field")),
            Section("crop", listOf("left", "top", "right", "bottom"), collapsedByDefault = true),
        ))),
        defaultEnabled = true, alwaysOn = true,
    )

    // ------------------------------------------------------------------------
    // denoise (profiled)  (v12). a/b/x/y are the noise profile fit and the
    // wavelet curves: engine-owned, never edited here.
    // ------------------------------------------------------------------------
    private const val DN_NLMEANS = 0; private const val DN_WAVELETS = 1; private const val DN_VARIANCE = 2
    private const val DN_NLMEANS_AUTO = 3; private const val DN_WAVELETS_AUTO = 4

    val denoiseprofile = ModuleSchema(
        op = "denoiseprofile", version = 12, name = "denoise (profiled)", group = ModuleGroup.CORRECT,
        fields = listOf(
            f("radius", "patch size", 0f, 12f, 1f, 0f..8f, digits = 0),
            f("nbhood", "search radius", 1f, 30f, 7f, digits = 0),
            f("strength", "strength", 0.001f, 1000f, 1f, 0.001f..4f, digits = 3),
            f("shadows", "preserve shadows", 0f, 1.8f, 1f),
            f("bias", "bias correction", -1000f, 100f, 0f, -10f..10f),
            f("scattering", "scattering", 0f, 20f, 0f, 0f..1f),
            f("central_pixel_weight", "central pixel weight", 0f, 10f, 0.1f, 0f..1f),
            f("overshooting", "adjust autoset parameters", 0.001f, 1000f, 1f, 0.001f..4f),
            HiddenField("a", ParamValue.Raw()),
            HiddenField("b", ParamValue.Raw()),
            e("mode", "mode", DN_WAVELETS, DN_WAVELETS to "wavelets", DN_WAVELETS_AUTO to "wavelets auto",
                DN_NLMEANS to "non-local means", DN_NLMEANS_AUTO to "non-local means auto",
                DN_VARIANCE to "compute variance"),
            HiddenField("x", ParamValue.Raw()),
            HiddenField("y", ParamValue.Raw()),
            b("wb_adaptive_anscombe", "whitebalance-adaptive transform", true),
            HiddenField("fix_anscombe_and_nlmeans_norm", ParamValue.B(true)),
            HiddenField("use_new_vst", ParamValue.B(true)),
            e("wavelet_color_mode", "color mode", 1, 0 to "RGB", 1 to "Y0U0V0"),
            b("compensate_hilite_pres", "compensate highlight preservation", true),
        ),
        pages = listOf(Page("", listOf(
            Section("", listOf("mode", "overshooting", "strength", "shadows", "bias",
                "wavelet_color_mode", "radius", "nbhood", "scattering", "central_pixel_weight")),
            Section("options", listOf("wb_adaptive_anscombe", "compensate_hilite_pres"),
                collapsedByDefault = true),
        ))),
        defaultEnabled = true,
        visibleWhen = mapOf(
            "overshooting" to { v -> v.enumValue("mode", DN_WAVELETS) in setOf(DN_NLMEANS_AUTO, DN_WAVELETS_AUTO) },
            "strength" to { v -> v.enumValue("mode", DN_WAVELETS) in setOf(DN_NLMEANS, DN_WAVELETS) },
            "shadows" to { v -> v.enumValue("mode", DN_WAVELETS) in setOf(DN_NLMEANS, DN_WAVELETS) },
            "bias" to { v -> v.enumValue("mode", DN_WAVELETS) in setOf(DN_NLMEANS, DN_WAVELETS) },
            "wavelet_color_mode" to { v -> v.enumValue("mode", DN_WAVELETS) in setOf(DN_WAVELETS, DN_WAVELETS_AUTO) },
            "radius" to { v -> v.enumValue("mode", DN_WAVELETS) == DN_NLMEANS },
            "nbhood" to { v -> v.enumValue("mode", DN_WAVELETS) == DN_NLMEANS },
            "scattering" to { v -> v.enumValue("mode", DN_WAVELETS) == DN_NLMEANS },
            "central_pixel_weight" to { v -> v.enumValue("mode", DN_WAVELETS) == DN_NLMEANS },
        ),
    )

    // ------------------------------------------------------------------------
    // orientation  (flip v2). -1 = autodetect from EXIF (the auto-applied preset).
    // ------------------------------------------------------------------------
    val flip = ModuleSchema(
        op = "flip", version = 2, name = "orientation", group = ModuleGroup.TECHNICAL,
        fields = listOf(
            e("orientation", "transform", -1, -1 to "autodetect", 0 to "no rotation",
                6 to "rotate 90°", 5 to "rotate -90°", 3 to "rotate 180°",
                2 to "flip horizontally", 1 to "flip vertically", 4 to "transpose", 7 to "transverse"),
        ),
        pages = listOf(Page("", listOf(Section("", listOf("orientation"))))),
        defaultEnabled = true,
    )

    // ------------------------------------------------------------------------
    // input / output color profile  (colorin v8, colorout v5)
    // ------------------------------------------------------------------------
    private val intents = arrayOf(0 to "perceptual", 1 to "relative colorimetric",
        2 to "saturation", 3 to "absolute colorimetric")

    val colorin = ModuleSchema(
        op = "colorin", version = 8, name = "input color profile", group = ModuleGroup.TECHNICAL,
        fields = listOf(
            e("type", "input profile", 12, 12 to "enhanced color matrix", 11 to "standard color matrix",
                10 to "embedded matrix", 9 to "embedded ICC profile", 13 to "vendor color matrix",
                14 to "alternate color matrix", 0 to "ICC file"),
            HiddenField("filename", ParamValue.Raw()),
            e("intent", "rendering intent", 0, *intents),
            e("normalize", "gamut clipping", 0, 0 to "off", 1 to "sRGB", 2 to "Adobe RGB (compatible)",
                3 to "linear Rec709 RGB", 4 to "linear Rec2020 RGB"),
            HiddenField("blue_mapping", ParamValue.B(false)),
            e("type_work", "working profile", 4, 4 to "linear Rec2020 RGB", 3 to "linear Rec709 RGB",
                21 to "linear ProPhoto RGB", 2 to "Adobe RGB (compatible)", 1 to "sRGB", 0 to "ICC file"),
            HiddenField("filename_work", ParamValue.Raw()),
            HiddenField("output_rgb", ParamValue.B(true)),
        ),
        pages = listOf(Page("", listOf(Section("", listOf("type", "type_work", "normalize", "intent"))))),
        defaultEnabled = true, alwaysOn = true,
    )

    val colorout = ModuleSchema(
        op = "colorout", version = 5, name = "output color profile", group = ModuleGroup.TECHNICAL,
        fields = listOf(
            e("type", "export profile", 1, 1 to "sRGB (web-safe)", 26 to "Display P3",
                2 to "Adobe RGB (compatible)", 20 to "Rec709", 4 to "linear Rec2020 RGB",
                3 to "linear Rec709 RGB", 21 to "linear ProPhoto RGB", 0 to "ICC file"),
            HiddenField("filename", ParamValue.Raw()),
            e("intent", "output intent", 0, *intents),
        ),
        pages = listOf(Page("", listOf(Section("", listOf("type", "intent"))))),
        defaultEnabled = true, alwaysOn = true,
    )

    // ------------------------------------------------------------------------
    // color calibration  (channelmixerrgb v4)
    // ------------------------------------------------------------------------
    private const val ILL_F = 4; private const val ILL_LED = 5
    private fun rgbTriplet(v: String, soft: ClosedFloatingPointRange<Float>?, defs: FloatArray) = listOf(
        f("$v[0]", "input R", -2f, 2f, defs[0], soft, digits = 3),
        f("$v[1]", "input G", -2f, 2f, defs[1], soft, digits = 3),
        f("$v[2]", "input B", -2f, 2f, defs[2], soft, digits = 3),
        HiddenField("$v[3]", ParamValue.F(0f)),
    )

    val channelmixerrgb = ModuleSchema(
        op = "channelmixerrgb", version = 4, name = "color calibration", group = ModuleGroup.COLOR,
        fields = rgbTriplet("red", null, floatArrayOf(1f, 0f, 0f)) +
            rgbTriplet("green", null, floatArrayOf(0f, 1f, 0f)) +
            rgbTriplet("blue", null, floatArrayOf(0f, 0f, 1f)) +
            rgbTriplet("saturation", -1f..1f, floatArrayOf(0f, 0f, 0f)) +
            rgbTriplet("lightness", -1f..1f, floatArrayOf(0f, 0f, 0f)) +
            rgbTriplet("grey", 0f..1f, floatArrayOf(0f, 0f, 0f)) + listOf(
            b("normalize_R", "normalize channels", false),
            b("normalize_G", "normalize channels", false),
            b("normalize_B", "normalize channels", false),
            b("normalize_sat", "normalize channels", false),
            b("normalize_light", "normalize channels", false),
            b("normalize_grey", "normalize channels", true),
            e("illuminant", "illuminant", 2, 0 to "same as pipeline (D50)", 1 to "A (incandescent)",
                2 to "D (daylight)", 3 to "E (equi-energy)", 4 to "F (fluorescent)", 5 to "LED (LED light)",
                6 to "Planckian (black body)", 7 to "custom", 10 to "as shot in camera",
                11 to "from the white balance module"),
            e("illum_fluo", "F source", 2, 0 to "F1 (Daylight 6430 K)", 1 to "F2 (Cool White 4230 K)",
                2 to "F3 (White 3450 K)", 3 to "F4 (Warm White 2940 K)", 4 to "F5 (Daylight 6350 K)",
                5 to "F6 (Lite White 4150 K)", 6 to "F7 (D65 simulator 6500 K)",
                7 to "F8 (D50 simulator 5000 K)", 8 to "F9 (Cool White Deluxe 4150 K)",
                9 to "F10 (Tuned RGB 5000 K)", 10 to "F11 (Tuned RGB 4000 K)", 11 to "F12 (Tuned RGB 3000 K)"),
            e("illum_led", "LED source", 4, 0 to "B1 (Blue 2733 K)", 1 to "B2 (Blue 2998 K)",
                2 to "B3 (Blue 4103 K)", 3 to "B4 (Blue 5109 K)", 4 to "B5 (Blue 6598 K)",
                5 to "BH1 (Blue-Red hybrid 2851 K)", 6 to "RGB1 (RGB 2840 K)", 7 to "V1 (Violet 2724 K)"),
            e("adaptation", "adaptation", 1, 0 to "linear Bradford (ICC v4)", 1 to "CAT16 (CIECAM16)",
                2 to "non-linear Bradford", 3 to "XYZ", 4 to "none (bypass)"),
            f("x", "illuminant x", 0f, 1f, 0.333f, digits = 4),
            f("y", "illuminant y", 0f, 1f, 0.333f, digits = 4),
            f("temperature", "temperature", 1667f, 25000f, 5003f, 3000f..7000f, " K", digits = 0),
            f("gamut", "gamut compression", 0f, 12f, 1f),
            b("clip", "clip negative RGB from gamut", true),
            e("version", "saturation algorithm", 2, 0 to "version 1 (2020)", 1 to "version 2 (2021)",
                2 to "version 3 (Apr 2021)"),
            HiddenField("checker_box_set", ParamValue.B(false)),
            HiddenField("checker_box", ParamValue.Raw()),
        ),
        pages = listOf(
            Page("CAT", listOf(Section("", listOf("adaptation", "illuminant", "illum_fluo", "illum_led",
                "temperature", "x", "y", "gamut", "clip")))),
            Page("colorfulness", listOf(Section("", listOf("saturation[0]", "saturation[1]",
                "saturation[2]", "normalize_sat", "version")))),
            Page("brightness", listOf(Section("", listOf("lightness[0]", "lightness[1]",
                "lightness[2]", "normalize_light")))),
            Page("gray", listOf(Section("", listOf("grey[0]", "grey[1]", "grey[2]", "normalize_grey")))),
            Page("R", listOf(Section("", listOf("red[0]", "red[1]", "red[2]", "normalize_R")))),
            Page("G", listOf(Section("", listOf("green[0]", "green[1]", "green[2]", "normalize_G")))),
            Page("B", listOf(Section("", listOf("blue[0]", "blue[1]", "blue[2]", "normalize_B")))),
        ),
        defaultEnabled = true,
        visibleWhen = mapOf(
            "illum_fluo" to { v -> v.enumValue("illuminant", 2) == ILL_F },
            "illum_led" to { v -> v.enumValue("illuminant", 2) == ILL_LED },
            "temperature" to { v -> v.enumValue("illuminant", 2) in setOf(2, 6) },
            "x" to { v -> v.enumValue("illuminant", 2) == 7 },
            "y" to { v -> v.enumValue("illuminant", 2) == 7 },
            "illuminant" to { v -> v.enumValue("adaptation", 1) != 4 },
        ),
    )

    // ------------------------------------------------------------------------
    // contrast & texture  (contrastntexture v3, new in master)
    // ------------------------------------------------------------------------
    val contrastntexture = ModuleSchema(
        op = "contrastntexture", version = 3, name = "contrast & texture", group = ModuleGroup.TONE,
        fields = listOf(
            pct("gain_coarse", "coarse details", -1f, 5f, 0f, -1f..1.5f, 2),
            pct("gain_medium", "medium details", -1f, 5f, 0f, -1f..1.5f, 2),
            pct("gain_fine", "fine details", -1f, 5f, 0f, -1f..1.5f, 2),
            f("base_detail_level", "base detail level", 1f, 15f, 5f),
            pct("halo_control", "halo control", -10f, 10f, 0f, -5f..5f, 2),
            f("noise_bias", "noise bias", 0f, 1f, 0.001f, 0f..0.2f, digits = 4),
            f("gain_shadows", "shadows", -5f, 5f, 0f, -2f..2f),
            f("gain_highlights", "highlights", -5f, 5f, 0f, -2f..2f),
        ),
        pages = listOf(Page("", listOf(
            Section("texture", listOf("gain_coarse", "gain_medium", "gain_fine")),
            Section("contrast", listOf("gain_highlights", "gain_shadows")),
            Section("settings", listOf("base_detail_level", "halo_control", "noise_bias"),
                collapsedByDefault = true),
        ))),
        defaultEnabled = true,
    )

    // ------------------------------------------------------------------------
    // sharpen  (v1)
    // ------------------------------------------------------------------------
    val sharpen = ModuleSchema(
        op = "sharpen", version = 1, name = "sharpen", group = ModuleGroup.CORRECT,
        fields = listOf(
            f("radius", "radius", 0f, 99f, 2f, 0f..8f, digits = 3, tip = "spatial extent of the unblurring"),
            f("amount", "amount", 0f, 2f, 0.5f, digits = 3, tip = "strength of the sharpen"),
            f("threshold", "threshold", 0f, 100f, 0.5f, digits = 3, tip = "threshold to activate sharpen"),
        ),
        pages = listOf(Page("", listOf(Section("", listOf("radius", "amount", "threshold"))))),
        defaultEnabled = true,
    )

    /** Elijah's main preset, in pipeline order (bottom of the pipe first),
     *  module order v5.0 RAW. This is the MVP stack; see NOTES.md. */
    val all: List<ModuleSchema> = listOf(
        rawprepare, temperature, highlights, demosaic, denoiseprofile, flip, exposure, colorin,
        channelmixerrgb, contrastntexture, sharpen, sigmoid, spektrafilm, colorout,
    )

    /** darktable's display order for the active-modules list: top of the list
     *  is the last module in the pipe. */
    val displayOrder: List<String> = all.reversed().map { it.op }

    fun byOp(op: String): ModuleSchema? = all.firstOrNull { it.op == op }
}
