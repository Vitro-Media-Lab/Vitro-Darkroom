# R8 rules for the release build (minify + resource shrink).
#
# No renaming: the app is GPL and open source, so obfuscation buys nothing, and readable names keep
# the local crash reports (Diagnostics > last crash) usable without a mapping file. R8 still
# removes unused code and optimizes.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# ---- JNI -----------------------------------------------------------------------------------------
# libdtjni binds by symbol name (Java_com_vitromedialab_dtdarkroom_<pkg>_<Class>_<method>), so every
# class with native methods must keep its name, and its native methods their names and signatures.
# C otherwise only creates Strings and int arrays and locks android.graphics.Bitmap.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
# C -> Java callbacks (GetMethodID by name). Every new one needs a rule here; grep the cpp/ dir for
# GetMethodID / GetStaticMethodID / GetFieldID.
#  - dtjni_lib.c nativeImportFolder: ImportProgress.onProgress(II)V, on any implementation (lambdas)
-keep interface com.vitromedialab.dtdarkroom.engine.ImportProgress { *; }
-keepclassmembers class * implements com.vitromedialab.dtdarkroom.engine.ImportProgress {
    void onProgress(int, int);
}
# explicit, so a refactor cannot silently drop them: the JNI holders, whole
-keep class com.vitromedialab.dtdarkroom.engine.NativeBridge { *; }
-keep class com.vitromedialab.dtdarkroom.crash.NativeCrash { *; }
# any other JNI holder in the engine package (the library agent's LibraryNative and later ones)
-keep class com.vitromedialab.dtdarkroom.engine.*Native* { *; }
# Kotlin objects with @JvmStatic natives: keep the INSTANCE field and the static bridges
-keepclassmembers class com.vitromedialab.dtdarkroom.** {
    public static ** INSTANCE;
}

# ---- entry points the system instantiates by name are kept by AAPT's generated rules
# (Activity, Application, Services from the manifest). Nothing is loaded by reflection.
