package com.vitromedialab.dtdarkroom.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vitromedialab.dtdarkroom.AppInfo
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One component shipped in the APK, with the license text files in assets/licenses/. */
data class BundledComponent(
    val name: String,
    val version: String,
    val license: String,
    val use: String,
    val files: List<String>,
)

/**
 * What the APK actually contains (checked against android-prefix/dist/lib, the darktable tree
 * and the Gradle dependencies, Dec 2026). zlib is Android's own (not bundled); LibRaw, Lua,
 * OpenJPEG, libwebp, libavif, libheif and libjxl are not built.
 */
val BUNDLED_COMPONENTS: List<BundledComponent> = listOf(
    BundledComponent("darktable", "master f0341c4 (2026) with ${AppInfo.NAME} patches", "GPL-3.0-or-later",
        "processing engine: raw decoding, every module, history, XMP, styles; its OpenCL kernels as SPIR-V",
        listOf("GPL-3.0.txt")),
    BundledComponent("${AppInfo.NAME} app, dte engine API, dtvk Vulkan layer, GTK stub", "", "GPL-3.0-or-later",
        "this app and its glue to darktable", listOf("GPL-3.0.txt")),
    BundledComponent("rawspeed", "darktable's bundled copy", "LGPL-2.1-or-later",
        "raw file decoding (inside libdarktable)", listOf("LGPL-2.1.txt")),
    BundledComponent("whereami", "darktable's bundled copy", "MIT or WTFPL-2", "inside libdarktable", listOf("whereami-MIT.txt")),
    BundledComponent("GLib (glib, gobject, gio, gmodule, gthread)", "2.80.5", "LGPL-2.1-or-later",
        "darktable's base library", listOf("LGPL-2.1.txt")),
    BundledComponent("json-glib", "1.10.8", "LGPL-2.1-or-later", "JSON for the engine API", listOf("LGPL-2.1.txt")),
    BundledComponent("proxy-libintl", "", "LGPL-2.0-or-later", "gettext stub for GLib", listOf("LGPL-2.0.txt")),
    BundledComponent("libffi", "3.8.3", "MIT", "used by GLib", listOf("libffi.txt")),
    BundledComponent("PCRE2", "10.47", "BSD-3-Clause (with the PCRE2 exception)", "used by GLib", listOf("pcre2.txt")),
    BundledComponent("libxml2", "2.13.9", "MIT", "darktable's XML (presets, styles)", listOf("libxml2.txt")),
    BundledComponent("Exiv2", "0.28.7", "GPL-2.0-or-later", "EXIF and XMP metadata", listOf("GPL-2.0.txt")),
    BundledComponent("Expat", "2.7.1", "MIT", "XML parser used by Exiv2", listOf("expat.txt")),
    BundledComponent("Little CMS", "2.17", "MIT", "color management", listOf("lcms2.txt")),
    BundledComponent("libjpeg-turbo", "3.1.2", "IJG, BSD-3-Clause, zlib", "JPEG read and export",
        listOf("libjpeg-turbo.txt")),
    BundledComponent("libpng", "1.6.50", "PNG Reference Library License v2", "PNG read", listOf("libpng.txt")),
    BundledComponent("LibTIFF", "4.7.0", "libtiff (BSD-style)", "TIFF read and export", listOf("libtiff.txt")),
    BundledComponent("pugixml", "1.15", "MIT", "XML for rawspeed's camera data", listOf("pugixml.txt")),
    BundledComponent("SQLite", "3.55.0", "public domain", "darktable's library and data databases", listOf("sqlite.txt")),
    BundledComponent("Lensfun library", "0.3.4", "LGPL-3.0", "lens correction", listOf("LGPL-3.0.txt", "GPL-3.0.txt")),
    BundledComponent("Lensfun lens database", "version 1 data", "CC BY-SA 3.0", "lens correction data",
        listOf("CC-BY-SA-3.0.txt")),
    BundledComponent("spektrafilm profiles and spectral table, by Andrea Volpato", "pack 0.3.3 (565f4ec4), unmodified",
        "CC BY-SA 4.0", "film and paper stocks for the spektrafilm module", listOf("spektrafilm-CC-BY-SA-4.0.txt")),
    BundledComponent("LLVM libc++ and OpenMP runtime (Android NDK r30)", "", "Apache-2.0 WITH LLVM-exception",
        "C++ runtime, parallel processing", listOf("Apache-2.0-with-LLVM-exception.txt")),
    BundledComponent("AndroidX, Jetpack Compose, Material 3 and Material icons", "", "Apache-2.0",
        "user interface", listOf("Apache-2.0.txt")),
    BundledComponent("Kotlin standard library and kotlinx.coroutines", "", "Apache-2.0", "app runtime",
        listOf("Apache-2.0.txt")),
)

/** GPL v3 notice and source offer: the same text in the app, README.md and RELEASE.md. */
fun sourceOfferText(version: String): String =
    "${AppInfo.NAME} is free software: you can redistribute it and/or modify it under the terms of the GNU " +
        "General Public License as published by the Free Software Foundation, either version 3 of the License, " +
        "or (at your option) any later version. It is distributed WITHOUT ANY WARRANTY; without even the implied " +
        "warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.\n\n" +
        "Source code. The complete corresponding source code of this version ($version): the app, the darktable " +
        "tree with every patch, the build scripts and the exact library sources listed below, is published at " +
        "${AppInfo.SOURCE_URL}.\n\n" +
        "Written offer. For at least three years after you received this app, and for as long as ${AppInfo.PUBLISHER} " +
        "offers it or spare parts or support for it, anyone may ask for the complete corresponding source code of " +
        "any version we distributed, on a durable medium or as a download, for no more than the cost of providing " +
        "it: ${AppInfo.CONTACT}."

@Composable
fun LicensesScreen(onClose: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val version = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
    }
    var reading by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    BackHandler(enabled = reading != null) { reading = null }
    val r = reading
    if (r != null) { LicenseText(r.first, r.second) { reading = null }; return }
    val uri = LocalUriHandler.current

    Column(modifier.background(Dt.panel)) {
        PageHeader("open source licenses", onClose)
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            item {
                Text("GPL v3 and source code", color = Dt.text, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
                SelectionContainer {
                    Text(sourceOfferText(version), color = Dt.textDim, fontSize = 12.sp, lineHeight = 17.sp)
                }
                Row(Modifier.padding(vertical = 10.dp)) {
                    SmallButton("read the GPL v3") { reading = "GNU General Public License v3" to listOf("GPL-3.0.txt") }
                    SmallButton("source code") { runCatching { uri.openUri(AppInfo.SOURCE_URL) } }
                }
                // its own row: three buttons do not fit a narrow phone
                Row(Modifier.padding(bottom = 10.dp)) {
                    SmallButton("privacy policy") { runCatching { uri.openUri(AppInfo.PRIVACY_URL) } }
                }
                Text("components in this app", color = Dt.text, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
            }
            items(BUNDLED_COMPONENTS, key = { it.name }) { c ->
                Column(
                    Modifier.fillMaxWidth().clickable { reading = c.name to c.files }.padding(vertical = 9.dp),
                ) {
                    Text(c.name + if (c.version.isNotEmpty()) "  ${c.version}" else "", color = Dt.text, fontSize = 13.sp)
                    Text(c.license, color = Dt.textDim, fontSize = 12.sp)
                    Text(c.use, color = Dt.textFaint, fontSize = 11.sp)
                }
            }
            item {
                Text("Tap a component for its full license text. zlib is Android's own and not bundled.",
                    color = Dt.textFaint, fontSize = 11.sp, modifier = Modifier.padding(vertical = 16.dp))
            }
        }
    }
}

@Composable
private fun LicenseText(title: String, files: List<String>, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var paragraphs by remember(files) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(files) {
        paragraphs = withContext(Dispatchers.IO) {
            files.flatMap { f ->
                val text = runCatching { ctx.assets.open("licenses/$f").bufferedReader().use { it.readText() } }
                    .getOrElse { "(missing: licenses/$f)" }
                listOf("[$f]") + text.split(Regex("\n\\s*\n")).map { it.trimEnd() }.filter { it.isNotBlank() }
            }
        }
    }
    Column(Modifier.fillMaxSize().background(Dt.panel)) {
        PageHeader(title, onBack, closeLabel = "back")
        SelectionContainer {
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                items(paragraphs) { p ->
                    Text(p, color = Dt.textDim, fontSize = 11.sp, lineHeight = 15.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(vertical = 5.dp))
                }
            }
        }
    }
}

@Composable
private fun PageHeader(title: String, onClose: () -> Unit, closeLabel: String = "close") {
    Row(Modifier.fillMaxWidth().height(52.dp).background(Dt.bar).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Dt.text, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1,
            modifier = Modifier.weight(1f))
        Text(closeLabel, color = Dt.textDim, fontSize = 13.sp,
            modifier = Modifier.clickable(onClick = onClose).padding(horizontal = 16.dp, vertical = 14.dp))
    }
}

@Composable
private fun SmallButton(label: String, onClick: () -> Unit) {
    Text(label, color = Dt.on, fontSize = 13.sp,
        modifier = Modifier.padding(end = 8.dp).clip(RoundedCornerShape(6.dp)).background(Dt.fill)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp))
}
