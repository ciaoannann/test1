package com.jj.glasstalk

import android.app.Activity
import android.os.Bundle

/**
 * 桌面上的兩顆按鈕（12-27 19:27 JJ：「叫出 Smart Lock 的按鍵，還有藍牙的方法，還是幫我留著。這樣是要有兩個鍵，對不對？」）
 * 「Smart Lock」→ 信任代理那一頁（總開關）；「藍牙解鎖」→ 延長解鎖那一頁（人體感測、信任的裝置）。
 * 小米把這兩頁藏起來，要用 root 才叫得出來。只是打開，開關由 JJ 自己按。沒有自己的畫面，也不收外面給的內容。
 */
class UnlockPageActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val bt = intent?.component?.className?.endsWith(".UnlockBluetooth") == true
        PhoneLook.open(applicationContext, if (bt) "延長解鎖" else "信任代理")
        finish()
    }
}
