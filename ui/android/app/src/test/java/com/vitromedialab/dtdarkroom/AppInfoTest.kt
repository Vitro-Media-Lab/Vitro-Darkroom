package com.vitromedialab.dtdarkroom

import com.vitromedialab.dtdarkroom.ui.BUNDLED_COMPONENTS
import com.vitromedialab.dtdarkroom.ui.sourceOfferText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Release metadata stays consistent: one app name, every license text packaged, no network permission. */
class AppInfoTest {

    @Test
    fun appNameResourceMatchesConstant() {
        val xml = File("src/main/res/values/strings.xml").readText()
        val name = Regex("<string name=\"app_name\">([^<]*)</string>").find(xml)?.groupValues?.get(1)
        assertEquals("res/values/strings.xml app_name must equal AppInfo.NAME", AppInfo.NAME, name)
    }

    @Test
    fun exportFolderKeepsItsName() {
        // the folder existing users already have; renaming the app would start a new one
        assertEquals("dt-darkroom", AppInfo.EXPORT_DIR)
        assertEquals("Pictures/dt-darkroom", AppInfo.EXPORT_PATH)
    }

    @Test
    fun everyLicenseTextIsPackaged() {
        assertTrue(BUNDLED_COMPONENTS.size >= 20)
        for (c in BUNDLED_COMPONENTS) for (f in c.files) {
            val file = File("src/main/assets/licenses/$f")
            assertTrue("${c.name}: missing $file", file.isFile && file.length() > 200)
        }
    }

    @Test
    fun sourceOfferNamesSourceAndContact() {
        val t = sourceOfferText("9.9.9")
        assertTrue(t.contains(AppInfo.SOURCE_URL))
        assertTrue(t.contains(AppInfo.CONTACT))
        assertTrue(t.contains("9.9.9"))
    }

    @Test
    fun manifestHasNoNetworkPermission() {
        val m = File("src/main/AndroidManifest.xml").readText()
        for (p in listOf("android.permission.INTERNET", "ACCESS_NETWORK_STATE", "ACCESS_WIFI_STATE", "FOREGROUND_SERVICE_SPECIAL_USE"))
            assertTrue("manifest must not request $p", !m.contains("\"$p\"") && !m.contains("permission.$p\""))
    }
}
