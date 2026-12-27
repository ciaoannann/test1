package com.jj.glasstalk

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/**
 * 0.86.6：通知上「叫 Claude」的按鈕。沒有自己的畫面，只是把「有人按了」交給鏡像服務，馬上就結束。
 * 用畫面（Activity）而不用廣播：Android 12 起，從通知送廣播再開別的 App 會被系統擋掉，通知欄也不會自己收起來。
 * 手機鎖著的時候，系統會先要指紋，解開了才走到這裡。
 */
class HeyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val go = MirrorService.onButton
        if (go != null) go() else {
            DiagLog.add("口袋", "按了通知的按鈕，可是鏡像服務不在")
            Toast.makeText(this, "Claude 鏡像沒有開著", Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
