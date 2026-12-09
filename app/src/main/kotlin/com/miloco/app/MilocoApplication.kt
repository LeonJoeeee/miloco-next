package com.miloco.app

import android.app.Application
import android.util.Log

class MilocoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val procName = getProcessName()
        if (procName.endsWith(":inference")) {
            // Mandatory multi-process guard: never initialize single-process SQLite, DataStore,
            // or Ktor `:1830` inside the isolated `:inference` worker process!
            Log.i("MilocoApp", "Short-circuiting Application.onCreate in isolated process: $procName")
            return
        }
        HostRuntime.initAppContext(this)
    }
}
