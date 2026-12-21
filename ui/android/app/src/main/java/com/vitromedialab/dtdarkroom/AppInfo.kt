package com.vitromedialab.dtdarkroom

/**
 * The app's public identity, in one place. The name is a working name: to rename the app,
 * change [NAME] here and app_name in res/values/strings.xml (a unit test keeps them equal).
 * The applicationId (com.vitromedialab.dtdarkroom) and the signing key never change.
 */
object AppInfo {
    /** shown in About, notifications, the launcher (via app_name) */
    const val NAME = "Vitro Darkroom"

    /** exports go to Pictures/<EXPORT_DIR> through MediaStore */
    /** per build (app/build.gradle.kts): dt-darkroom for the sideload app, Vitro Darkroom for Play */
    val EXPORT_DIR: String = BuildConfig.EXPORT_DIR
    val EXPORT_PATH: String = "Pictures/$EXPORT_DIR"

    /** GPL v3 section 6: where the complete corresponding source is published. Set before release. */
    const val SOURCE_URL = "https://github.com/Vitro-Media-Lab/Vitro-Darkroom"

    /** the privacy policy, as linked from the store listing */
    const val PRIVACY_URL = "https://github.com/Vitro-Media-Lab/Vitro-Darkroom/blob/main/PRIVACY.md"

    /** contact for the written source offer and the privacy policy */
    const val CONTACT = "elijah@vitromedialab.com"

    const val PUBLISHER = "Vitro Media Lab, LLC"
}
