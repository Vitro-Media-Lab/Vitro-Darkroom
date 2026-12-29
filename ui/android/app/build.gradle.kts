import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    id("com.android.compose.screenshot") version "0.0.1-alpha11"
}

android {
    namespace = "com.vitromedialab.dtdarkroom"
    compileSdk = 36
    // the NDK the android-native agent built darktable with; Studio installs it on demand
    ndkVersion = (findProperty("dt.ndkVersion") as String?) ?: "30.0.16248370"

    // The Play release has its own, permanent application id (owner's choice, 2026-12-17):
    //   -Pdt.applicationId=com.vitromedialab.vitrodarkroom   (see dtandroid/RELEASE.md)
    // Without it every build is the sideload app as before (same id, same key, updates in place).
    // The code's package (namespace, JNI symbol names) stays com.vitromedialab.dtdarkroom either way.
    val appId = (findProperty("dt.applicationId") as String?) ?: "com.vitromedialab.dtdarkroom"
    val playBuild = appId != "com.vitromedialab.dtdarkroom"

    defaultConfig {
        applicationId = appId
        // exports: the sideload app keeps Pictures/dt-darkroom (its users' folder), Play starts clean
        buildConfigField("String", "EXPORT_DIR", if (playBuild) "\"Vitro Darkroom\"" else "\"dt-darkroom\"")
        minSdk = 29
        targetSdk = 36
        versionCode = 46
        versionName = "0.6.3"
        ndk {
            // libdarktable will only be built for arm64; keep the APK honest now.
            abiFilters += listOf("arm64-v8a")
        }
    }

    // the app's one signing key (SHA-256 5ba9807a...), kept with the project so every build can
    // update the installed app; losing it means uninstalling to change keys.
    // It is a debug certificate (CN=Android Debug): fine for sideloading, but Google Play refuses
    // uploads signed with it. For Play, pass an upload key with -Pdt.release.storeFile=...
    // -Pdt.release.storePassword=... -Pdt.release.keyAlias=... -Pdt.release.keyPassword=...
    // (or DT_RELEASE_* environment variables); see dtandroid/RELEASE.md. Without those, release
    // builds use this key as before. The keystore is not for the public repo (.gitignore).
    signingConfigs {
        create("dtdarkroom") {
            // not in the public repository: without the file, builds are signed with the
            // machine's own Android debug key
            val own = rootProject.file("keystore/dtdarkroom.keystore")
            if (own.isFile) {
                storeFile = own
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            } else initWith(getByName("debug"))
        }
        val upload = (findProperty("dt.release.storeFile") as String?) ?: System.getenv("DT_RELEASE_STORE_FILE")
        if (upload != null) create("upload") {
            storeFile = file(upload)
            storePassword = (findProperty("dt.release.storePassword") as String?) ?: System.getenv("DT_RELEASE_STORE_PASSWORD")
            keyAlias = (findProperty("dt.release.keyAlias") as String?) ?: System.getenv("DT_RELEASE_KEY_ALIAS")
            keyPassword = (findProperty("dt.release.keyPassword") as String?) ?: System.getenv("DT_RELEASE_KEY_PASSWORD")
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // StoreShotsTest writes its PNGs only in record mode
                it.systemProperty("roborazzi.test.record", "true")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("dtdarkroom")
        }
        // Play release: bundleRelease -> app/build/outputs/bundle/release/app-release.aab.
        // Signed with the same key for now (upload key); the Play App Signing choice is the owner's
        // (dtandroid/RELEASE.md). Not debuggable; R8 shrinks and optimizes but does not rename
        // (GPL app, readable local crash reports); JNI keep rules in proguard-rules.pro.
        release {
            signingConfig = signingConfigs.findByName("upload") ?: signingConfigs.getByName("dtdarkroom")
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    bundle {
        // one language (English UI); ABI split stays on (arm64 only anyway)
        language { enableSplit = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }
    packaging {
        // Extract native libs to nativeLibraryDir: darktable dlopens its plugins from a
        // directory (symlinked from there by DataInstaller), which needs real files.
        jniLibs { useLegacyPackaging = true }
    }
    androidResources {
        noCompress += "zip"   // the datadir zip is already deflated
    }
    experimentalProperties["android.experimental.enableScreenshotTest"] = true
    sourceSets {
        getByName("main") {
            jniLibs.srcDir(layout.buildDirectory.dir("dtdist/jniLibs"))
            assets.srcDir(layout.buildDirectory.dir("dtdist/assets"))
        }
    }
}

// ---------------------------------------------------------------------------
// darktable engine packaging (see dtandroid/apk/README.md)
//
// Inputs, each overridable with -Pdt.<name>=... or an environment variable:
//   dt.dist         DT_DIST         cross-built prefix: lib/*.so, lib/darktable/plugins/**.so, share/
//   dt.kernels      DT_KERNELS      SPIR-V kernels, used when dist/share/darktable lacks kernels-spv
//   dt.spektraPack  DT_SPEKTRA_PACK spektrafilm data pack, used when dist lacks share/darktable/spektrafilm
//   dt.preset       DT_PRESET       XMP applied to images that have no spektrafilm in their history
//   dt.testImage    DT_TEST_IMAGE   small raw for the diagnostics GPU/CPU comparison
// When dist is missing the APK builds UI-only and the app shows the fake engine.
// ---------------------------------------------------------------------------
fun dtInput(prop: String, env: String, def: String): String =
    (findProperty(prop) as String?) ?: System.getenv(env) ?: def

val dtDist = dtInput("dt.dist", "DT_DIST", "/home/claude/work/android-prefix/dist")
val dtKernels = dtInput("dt.kernels", "DT_KERNELS", "/home/claude/dtandroid/kernels/spv")
val dtSpektraPack = dtInput("dt.spektraPack", "DT_SPEKTRA_PACK", "/home/claude/work/src/darktable-spektrafilm/packs/0.3.3")
val dtPreset = dtInput("dt.preset", "DT_PRESET", "/home/claude/work/samples/preset14.xmp")
val dtTestImage = dtInput("dt.testImage", "DT_TEST_IMAGE", "/home/claude/work/samples/test-small.dng")
// module catalog (modules agent): display labels, enum descriptions, sections for generated panels
val dtCatalog = dtInput("dt.catalog", "DT_CATALOG", "/home/claude/dtandroid/engine/catalog/modules.json")

val stageDtDist by tasks.registering {
    val out = layout.buildDirectory.dir("dtdist").get().asFile
    val dist = File(dtDist)
    inputs.property("dist", dtDist)
    inputs.files(fileTree(dist) { exclude("**/*.a", "**/pkgconfig/**", "**/cmake/**", "include/**") }).optional()
    inputs.files(listOf(dtPreset, dtTestImage, dtCatalog).map(::File).filter { it.isFile })
    outputs.dir(out)
    doLast {
        out.deleteRecursively()
        val jni = File(out, "jniLibs/arm64-v8a").apply { mkdirs() }
        val assets = File(out, "assets/dt").apply { mkdirs() }
        val lib = File(dist, "lib")
        if (!lib.isDirectory) {
            logger.warn("dt: no $lib, building a UI-only APK (fake engine)")
            return@doLast
        }
        // 1. libraries: top-level lib/*.so as-is; darktable plugins renamed, mapped in plugins.txt
        val map = StringBuilder("# <path under moduledir> <file in nativeLibraryDir>\n")
        var libs = 0; var plugins = 0
        // new layout: plugins already flat and prefixed in lib/ (libdtiop_*.so); then lib/darktable is ignored
        val flatPlugins = lib.listFiles()?.any { it.name.startsWith("libdtiop_") } == true
        lib.walkTopDown().filter { it.isFile && it.name.endsWith(".so") }.forEach { f ->
            val rel = f.relativeTo(lib).invariantSeparatorsPath
            when {
                !rel.contains('/') -> { f.copyTo(File(jni, f.name), true); libs++ }
                !flatPlugins && rel.startsWith("darktable/plugins/") -> {
                    val sub = rel.removePrefix("darktable/")
                    val base = f.name.removePrefix("lib").removeSuffix(".so")
                    val kind = when {
                        sub.startsWith("plugins/imageio/format/") -> "dtfmt"
                        sub.startsWith("plugins/imageio/storage/") -> "dtsto"
                        sub.count { it == '/' } == 1 -> "dtiop"
                        else -> null          // lighttable libs, views: GUI only
                    }
                    if (kind != null) {
                        val name = "lib${kind}_$base.so"
                        f.copyTo(File(jni, name), true)
                        map.append(sub).append(' ').append(name).append('\n'); plugins++
                    }
                }
            }
        }
        val libcxx = File(android.ndkDirectory, "toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so")
        if (!File(jni, "libc++_shared.so").exists() && libcxx.isFile) libcxx.copyTo(File(jni, "libc++_shared.so"))
        File(assets, "plugins.txt").writeText(map.toString())

        // 2. datadir: dist/share (darktable/, lensfun/) as one zip, plus fallbacks
        val share = File(dist, "share")
        val zip = File(assets, "darktable-data.zip")
        var files = 0
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            fun add(src: File, prefix: String) {
                src.walkTopDown().filter { it.isFile }.forEach { f ->
                    z.putNextEntry(ZipEntry(prefix + f.relativeTo(src).invariantSeparatorsPath))
                    f.inputStream().use { it.copyTo(z) }
                    z.closeEntry(); files++
                }
            }
            for (d in listOf("darktable", "lensfun")) File(share, d).takeIf { it.isDirectory }?.let { add(it, "$d/") }
            if (!File(share, "darktable/kernels-spv").isDirectory && File(dtKernels).isDirectory)
                add(File(dtKernels), "darktable/kernels-spv/")
            if (!File(share, "darktable/spektrafilm").isDirectory && File(dtSpektraPack).isDirectory)
                add(File(dtSpektraPack), "darktable/spektrafilm/packs/565f4ec4/")
        }
        val props = StringBuilder()
        props.append("data.version=").append(zip.length()).append('-').append(files).append('\n')
        File(dtCatalog).takeIf { it.isFile }?.copyTo(File(assets, "modules.json"), true)
        File(dtPreset).takeIf { it.isFile }?.let { it.copyTo(File(assets, "preset.xmp"), true); props.append("preset=preset.xmp\n") }
        File(dtTestImage).takeIf { it.isFile }?.let {
            val n = "test-image." + it.extension.lowercase()
            it.copyTo(File(assets, n), true); props.append("testImage=$n\n")
        }
        File(assets, "manifest.properties").writeText(props.toString())
        logger.lifecycle("dt: staged $libs libs, $plugins plugins, $files data files (${zip.length() shr 20} MB zip)")
    }
}
tasks.named("preBuild") { dependsOn(stageDtDist) }

kotlin {
    // No jvmToolchain: Android Studio's bundled JBR (21) builds this fine and a
    // toolchain pin would demand a separate JDK 17 install.
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // store listing screens rendered on the JVM with real frames (app/src/test/.../StoreShotsTest.kt)
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.82.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.82.0")
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    // screen renders on the JVM (app/src/screenshotTest): every screen as a PNG, to look at
    // layouts without a device. ./gradlew updateDebugScreenshotTest -> app/src/screenshotTestDebug/reference
    "screenshotTestImplementation"("com.android.tools.screenshot:screenshot-validation-api:0.0.1-alpha11")
    "screenshotTestImplementation"(libs.androidx.compose.ui.tooling)
}
