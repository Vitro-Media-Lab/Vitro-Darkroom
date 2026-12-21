package com.vitromedialab.dtdarkroom

import android.app.Application
import com.vitromedialab.dtdarkroom.crash.CrashReporter

/** Runs in every process (the app and :cpudiag): local crash reports first, before anything can fail. */
class DtApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
    }
}
