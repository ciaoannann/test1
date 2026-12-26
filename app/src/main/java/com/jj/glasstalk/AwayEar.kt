package com.jj.glasstalk

/**
 * 0.79.0：字幕沒有出來的時候，口令交給眼鏡小幫手聽。
 * JJ 12-26 18:32「你就加吧，不然有时候我喊静音都不静音也」、18:37「字幕没有出来的时候，口令就交给小帮手」。
 *
 * 平常靠手機讀 Claude 畫面上的字幕，比較準。正在跟 Claude 語音、可是手機讀不到字幕（停在別的 App、螢幕關著、
 * 對話沒停在最底、Claude 畫面一直讀不到字），才換小幫手聽。讀得到了、語音結束、電話來了，就叫它停。
 * 不碰 Android，可以在電腦上測。
 */
object AwayEar {
    /** 讀不到多久才開始聽（拉通知欄、切一下馬上回來的不算）。 */
    private const val WAIT_MS = 2_000L
    /** 讀得到之後再多聽一下才停，不要一直開開關關。 */
    private const val KEEP_MS = 4_000L
    private const val GONE_MS = 5_000L

    /** 知道現在這通是跟 Claude 的語音：在 Claude 畫面上看過麥克風鈕，之後聲音模式一直沒斷。LINE 那種網路電話自己接的不算。 */
    @Volatile var voice = false
        private set
    @Volatile var on = false
        private set
    private var commGone = 0L
    private var blindSince = 0L
    private var clearSince = 0L

    fun sawClaudeMic() { voice = true; commGone = 0L }

    /** 每秒問一次。why＝為什麼讀不到字幕，讀得到就是 null。回傳：現在要不要小幫手聽。 */
    fun tick(now: Long, comm: Boolean, phone: Boolean, blocked: Boolean, why: () -> String?): Boolean {
        if (phone) voice = false
        if (comm) commGone = 0L
        else {
            if (commGone == 0L) commGone = now
            if (now - commGone > GONE_MS) voice = false
        }
        if (!voice || !comm || phone || blocked) { blindSince = 0L; clearSince = 0L; on = false; return false }
        if (why() != null) {
            clearSince = 0L
            if (blindSince == 0L) blindSince = now
            if (now - blindSince >= WAIT_MS) on = true
        } else {
            blindSince = 0L
            if (on) {
                if (clearSince == 0L) clearSince = now
                if (now - clearSince >= KEEP_MS) { on = false; clearSince = 0L }
            }
        }
        return on
    }
}
