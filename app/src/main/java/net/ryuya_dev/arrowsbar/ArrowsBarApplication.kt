package net.ryuya_dev.arrowsbar

import android.app.Application

class ArrowsBarApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        FrameworkServiceConnection.register(this)
    }
}
