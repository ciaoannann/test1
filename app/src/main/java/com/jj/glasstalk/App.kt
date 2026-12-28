package com.jj.glasstalk

import android.app.Application

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        // 0.99.22：第二個模型跑在自己的程序，那邊不需要下面這些
        if (getProcessName().endsWith(":ear2")) return
        Prefs.init(this)
        DiagLog.init(this)
        GlassesBattery.init(this)
        Weather.init(this)
    }
}
