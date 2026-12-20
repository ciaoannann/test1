package com.jj.glasstalk

import android.app.Application
import com.rokid.cxr.link.CXRLink

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
    }

    companion object {
        /** 整個 App 共用的一條 CXR-L 連線（官方文件要求同一進程只用一個）。 */
        @JvmStatic
        @Volatile
        var sharedLink: CXRLink? = null
    }
}
