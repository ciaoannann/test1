package com.jj.glasstalk

/**
 * 0.82.0：語音沒開的時候，請小幫手只聽一句「Hey Claude」（或「進口袋」）。
 * JJ 12-26 19:46「能不能可以做到这样统一一句 Hey Cloud，然后只要语音没开，你就自动帮我处理」。
 *
 * 只有這幾件都成立才聽：設定裡開著、眼鏡戴著、語音沒開、沒在講電話、鏡片不在 Rokid 那邊、眼鏡電量夠。
 * 拿下眼鏡、電量剩 15% 以下就停。不碰 Android，可以在電腦上測。
 */
object RestEar {
    private const val WAIT_MS = 3_000L
    private const val LOW = 15

    @Volatile var on = false
        private set
    /** 眼鏡戴著嗎。小幫手會講；舊版不講，就當作戴著。 */
    @Volatile var worn = true
    private var okSince = 0L
    var why = ""
        private set

    fun tick(now: Long, enabled: Boolean, idle: Boolean, blocked: Boolean, batt: Int?): Boolean {
        why = when {
            !enabled -> "設定裡關掉了"
            !idle -> "語音開著或在講電話"
            blocked -> "鏡片在 Rokid 那邊、或正在做別的"
            !worn -> "眼鏡拿下來了"
            batt != null && batt <= (if (on) LOW else LOW + 2) -> "眼鏡電量只剩 $batt%"
            else -> ""
        }
        if (why.isNotEmpty()) { okSince = 0L; on = false; return false }
        if (okSince == 0L) okSince = now
        if (now - okSince >= WAIT_MS) on = true
        return on
    }
}
