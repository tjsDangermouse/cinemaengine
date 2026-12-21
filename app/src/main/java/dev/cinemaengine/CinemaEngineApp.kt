package dev.cinemaengine

import android.app.Application
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog

class CinemaEngineApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagnosticsLog.init(this)
    }
}
