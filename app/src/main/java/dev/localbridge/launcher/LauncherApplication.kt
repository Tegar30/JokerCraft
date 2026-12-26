package dev.localbridge.launcher

import android.app.Application
import dev.localbridge.launcher.data.CrashLogRecorder

class LauncherApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLogRecorder.install(this)
    }
}
