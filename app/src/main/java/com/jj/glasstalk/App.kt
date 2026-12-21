package com.jj.glasstalk

import android.app.Application

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        DiagLog.init(this)
        GlassesBattery.init(this)
        Weather.init(this)
    }
}
