package com.jj.glasstalk

import android.os.Handler
import android.os.Looper

/**
 * 請眼鏡打開 Rokid 自己的拍照頁（有預覽的那個），拍好就把鏡片拿回來。
 *
 * 鏡片讓開的做法跟來電一樣：我們的畫面收起來，鏡腿的鍵放給 Rokid。
 * 開跟關都是眼鏡上的小幫手（0.23.0 起）去跟眼鏡系統講，這裡只管「什麼時候讓開、什麼時候回來」。
 * 不管發生什麼事，最久 100 秒一定把鏡片拿回來。
 */
object GlassCamera {

    enum class End { SHOT, LEFT, FAILED }

    private const val LOOK_MS = 2_000L          // 拍好之後讓 JJ 看一下縮圖，再把鏡片拿回來
    private const val NO_ANSWER_MS = 7_000L
    private const val MAX_MS = 100_000L

    private val main = Handler(Looper.getMainLooper())
    @Volatile var on = false
        private set
    private var opened = false
    private var shot = false
    private var done: ((End) -> Unit)? = null

    /** 小幫手連著、而且夠新，才有這個功能。 */
    fun ready(): Boolean {
        if (!HelperLink.connected || !Prefs.helperDraw) return false
        val v = Regex("helper (\\d+)\\.(\\d+)").find(HelperLink.helperInfo) ?: return false
        val major = v.groupValues[1].toInt()
        val minor = v.groupValues[2].toInt()
        return major > 0 || minor >= 23
    }

    fun open(end: (End) -> Unit) {
        if (on) return
        on = true
        opened = false
        shot = false
        done = end
        DiagLog.add("拍照", "鏡片讓開，請小幫手打開 Rokid 的拍照頁")
        GlassesLink.cameraChanged()
        HelperLink.camera("OPEN")
        main.postDelayed(noAnswer, NO_ANSWER_MS)
        main.postDelayed(tooLong, MAX_MS)
    }

    private val noAnswer = Runnable { if (on && !opened) { HelperLink.camera("CLOSE"); finish(End.FAILED, "7 秒沒有打開") } }
    private val tooLong = Runnable { if (on) { HelperLink.camera("CLOSE"); finish(if (shot) End.SHOT else End.LEFT, "開太久了，自己收回來") } }
    private val afterLook = Runnable {
        if (on) {
            finish(End.SHOT, "拍好了，鏡片拿回來")
            HelperLink.camera("CLOSE")
        }
    }

    /** 小幫手的回報。 */
    fun fromHelper(line: String) {
        main.post {
            DiagLog.add("拍照", "小幫手：${line.take(120)}")
            if (!on) return@post
            when (line.substringBefore(' ')) {
                "opened" -> opened = true
                "shot" -> if (!shot) { shot = true; main.postDelayed(afterLook, LOOK_MS) }
                // JJ 自己點兩下離開。拍過才離開的也算拍好了
                "gone" -> finish(if (shot || line.contains("enter=true")) End.SHOT else End.LEFT, "拍照頁收掉了")
                "fail" -> finish(End.FAILED, "沒開起來")
            }
        }
    }

    /** 小幫手斷線：它那邊會自己收掉，手機這邊先恢復正常。 */
    fun linkLost() { main.post { if (on) finish(if (shot) End.SHOT else End.FAILED, "小幫手斷線") } }

    private fun finish(e: End, why: String) {
        if (!on) return
        on = false
        main.removeCallbacks(noAnswer)
        main.removeCallbacks(tooLong)
        main.removeCallbacks(afterLook)
        DiagLog.add("拍照", "$why（$e）")
        val f = done
        done = null
        f?.invoke(e)
        GlassesLink.cameraChanged()
    }
}
