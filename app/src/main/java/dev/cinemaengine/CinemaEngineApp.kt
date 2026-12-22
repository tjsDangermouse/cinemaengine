package dev.cinemaengine

import android.app.Application
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.ui.PlexImages

class CinemaEngineApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagnosticsLog.init(this)
        PlexImages.init(this)
    }
}
