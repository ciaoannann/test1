package com.jj.glasstalk

/**
 * 0.84.2：字幕卡住的時候，自己重新接上。不改核心（Transcript 完全沒動），只在外面看著。
 *
 * 12-26 21:16 到 21:20，鏡片一直停在同一批舊字。紀錄：新的話一直有記進去（189 筆到 218 筆），可是都排在舊話「前面」，
 * 最後面那六筆一個字都沒變。原因：Claude 每次更新文件，回答下面都會掛一張一模一樣的卡片（同一個標題），
 * 核心拿那張卡片來對位置，對到很久以前的那一張，新的話就全部插在那裡。
 *
 * 怎麼認：口袋模式（畫面一定停在最底）、最後面那一筆已經不在畫面上、它都沒變、前面卻多了三筆以上。
 * 正常的時候新的話一定接在最後面，最後那一筆會一直換，所以不會誤認。
 * 認到了就整份重來：畫面上現有的字當成看過了，之後講的照平常放。不碰 Android，可以在電腦上測。
 */
class StuckGuard {
    private var last: Transcript.Entry? = null
    private var lastText = ""
    private var sizeAt = 0
    private var since = 0L

    private fun same(a: String, b: String): Boolean {
        if (a == b) return true
        val s = if (a.length <= b.length) a else b
        val l = if (a.length <= b.length) b else a
        return s.length >= 4 && l.startsWith(s)
    }

    fun stuck(now: Long, bottom: Boolean, entries: List<Transcript.Entry>, screen: List<Transcript.Block>): Boolean {
        val e = entries.lastOrNull()
        if (e == null || !bottom || screen.isEmpty()) { last = null; return false }
        if (e !== last || e.text != lastText || entries.size < sizeAt) {
            last = e; lastText = e.text; sizeAt = entries.size; since = now
            return false
        }
        if (screen.any { it.user == e.user && same(it.text, e.text) }) { sizeAt = entries.size; since = now; return false }
        if (entries.size - sizeAt < 3 || now - since < 3_000L) return false
        last = null
        return true
    }
}
