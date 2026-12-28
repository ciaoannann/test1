package com.jj.glasstalk

/**
 * 0.87.0：Claude 現在有沒有在聽，鏡片上要畫哪一種麥克風；還有這個答案準不準。
 * JJ 12-27 13:07「我想知道離開 Claude 的畫面之後，到底是靜音還是沒有靜音」、13:11「離開之後，鏡片上的資訊是可靠還不可靠的呢？」
 *
 * 在 Claude 畫面上：直接看那顆麥克風鈕，看到什麼就是什麼。
 * 離開之後：看不到那顆鈕，照最後看到的推（那顆鈕只有在 Claude 畫面上才按得到）。
 * 所以每次回到 Claude，就拿「離開時鏡片畫的」跟「按鈕真正的樣子」對一次，對不對都記下來。
 * 不碰 Android，可以在電腦上測。
 */
object MicTruth {
    enum class Show { NONE, ON, OFF }

    private const val MIN_AWAY_MS = 2_000L      // 閃一下的不算離開

    private var known = false
    private var lastOn = false
    private var awayAt = 0L
    private var awayShown = Show.NONE
    private var touchedAt = 0L
    var same = 0; private set
    var diff = 0; private set

    fun reset(s: Int = 0, d: Int = 0) { known = false; lastOn = false; awayAt = 0L; awayShown = Show.NONE; touchedAt = 0L; same = s; diff = d }

    /** GlassTalk 被重開：把重開前最後看到的接回來。 */
    fun restore(on: Boolean) { known = true; lastOn = on }

    /** Claude 那顆鈕是不是關著（照最後看到的）。沒看過就 false。 */
    val buttonOff get() = known && !lastOn

    /** 我們自己動了麥克風（按 Claude 那顆、或關開系統的麥克風）。離開期間動過的，不拿來算準不準。 */
    fun touched(now: Long) { touchedAt = now }

    /** 離開 Claude 多久了；在 Claude 畫面上是 0。 */
    fun awayFor(now: Long) = if (awayAt > 0L) now - awayAt else 0L

    /** 看得到按鈕。on＝按鈕開著；sysOff＝手機系統的麥克風被我們關著。回傳：要記的一行（沒有就 null）。 */
    fun seen(now: Long, on: Boolean, sysOff: Boolean): Pair<Show, String?> {
        var line: String? = null
        if (awayAt > 0L && now - awayAt >= MIN_AWAY_MS && awayShown != Show.NONE) {
            val real = if (on) Show.ON else Show.OFF
            val what = "離開 Claude ${(now - awayAt) / 1000} 秒，鏡片畫的是「${name(awayShown)}」，回來看按鈕是「${name(real)}」"
            line = if (touchedAt >= awayAt) "$what（這段期間我們自己按過，不算）"
            else {
                if (real == awayShown) same++ else diff++
                what + (if (real == awayShown) "，一樣" else "，不一樣！") + "。到現在對 $same 次、錯 $diff 次"
            }
        }
        awayAt = 0L
        known = true
        lastOn = on
        return (if (on && !sysOff) Show.ON else Show.OFF) to line
    }

    /** 在 Claude 畫面上，可是沒有那顆鈕：語音沒開。 */
    fun noVoice(): Show { known = false; awayAt = 0L; return Show.NONE }

    /** 看不到 Claude 的畫面。live＝語音還在（系統說還在收音、聲音還是通話）。 */
    fun away(now: Long, live: Boolean, sysOff: Boolean): Show {
        if (!live) { known = false; awayAt = 0L; return Show.NONE }
        if (sysOff) { if (awayAt == 0L) awayAt = now; awayShown = Show.OFF; return Show.OFF }
        if (!known) return Show.NONE
        val s = if (lastOn) Show.ON else Show.OFF
        if (awayAt == 0L) awayAt = now
        awayShown = s
        return s
    }

    private fun name(s: Show) = when (s) { Show.ON -> "收音"; Show.OFF -> "靜音"; Show.NONE -> "沒有" }
}
