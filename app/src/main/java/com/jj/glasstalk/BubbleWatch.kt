package com.jj.glasstalk

/**
 * 0.76.0 給口令用的：畫面上這次有沒有「剛長出來的」使用者的話。
 *
 * 12-26 13:05 到 13:08，JJ 連說好幾次「靜音」都沒關。紀錄裡那幾次泡泡都有出現，是 GlassTalk 自己不認：
 * 1. 兩個字太短，常常看不到「正在講的那一行」，原本的規矩就把泡泡當成以前講過的。
 * 2. 前面已經有一顆一模一樣的「靜音，」「好。」，看起來跟舊的分不出來。
 * 3. 最下面掛著「正在做事」那一排字的時候，新的泡泡是插在它上面，被當成舊話。
 *
 * 這裡自己記一份最近的對話順序，把這次的畫面跟它對齊（長的字比較可靠，算比較重）。接在最後面、對不到的才是新的。
 * 手指往上捲看舊的，對到的是中間那一段，後面還有使用者的話，就知道不是新的。
 * 字幕那一份（Transcript）完全不動。不碰 Android，可以在電腦上測。
 */
class BubbleWatch(private val command: (String) -> Any?) {

    /** aligned＝對得上之前的畫面；fresh＝這次新長出來的，照順序。 */
    class Result(val aligned: Boolean, val fresh: List<Transcript.Block>)

    private val hist = ArrayList<Transcript.Block>()

    fun reset(b: List<Transcript.Block>) { hist.clear(); hist.addAll(b) }

    private fun same(a: Transcript.Block, b: Transcript.Block): Boolean {
        if (a.user != b.user) return false
        if (a.user) {
            val x = command(a.text); val y = command(b.text)
            if (x != null || y != null) return x == y        // 同一句口令，標點不一樣也算同一句
        }
        if (a.text == b.text) return true
        val s = if (a.text.length <= b.text.length) a.text else b.text
        val l = if (a.text.length <= b.text.length) b.text else a.text
        return s.length >= 4 && l.startsWith(s)
    }

    private fun weight(a: Transcript.Block) = 10 + minOf(a.text.length, 20) * 2
    // 中間跳過一段要扣分：Claude 的字常被改寫，扣一點點；使用者的泡泡幾乎不會變，扣多一點
    private fun skip(a: Transcript.Block) = if (a.user) 7 else 2

    /** bottom＝這時候畫面一定停在對話最底（口袋模式，手指碰不到）。 */
    fun next(b: List<Transcript.Block>, bottom: Boolean = false): Result {
        if (b.isEmpty()) return Result(true, emptyList())
        if (hist.isEmpty()) { reset(b); return Result(false, emptyList()) }
        val off = maxOf(0, hist.size - 40)
        val n = hist.size - off
        val m = b.size
        // 找紀錄跟畫面最像的那一段。一樣像的時候：紀錄選比較近的，畫面選比較上面的（畫面往下長，新的在後面）
        val v = Array(n + 1) { IntArray(m + 1) }
        // 對到紀錄最後面的那一種優先：口袋模式一定停在最底，只收這種；手指在滑的時候，讓它多一點分
        val lastUser = hist.indexOfLast { it.user } - off + 1
        val all = b.sumOf { weight(it) }
        var top = 0; var ei = 0; var ej = 0; var score = 0
        for (i in 1..n) for (j in 1..m) {
            val h = hist[off + i - 1]; val c = b[j - 1]
            var x = maxOf(0, v[i - 1][j] - skip(h), v[i][j - 1] - skip(c))
            if (same(h, c)) x = maxOf(x, v[i - 1][j - 1] + weight(c))
            v[i][j] = x
            if (x == 0 || (bottom && i < lastUser)) continue
            val y = x + if (i >= lastUser) 20 else 0
            if (y > score || (y == score && (j < ej || (j == ej && i > ei)))) { score = y; top = x; ei = i; ej = j }
        }
        // 只有幾個短字對得上（換了對話，剛好也有「好。」「靜音」）不算對得上
        if (top * 5 < all * 2) { reset(b); return Result(false, emptyList()) }
        val lastI = off + ei - 1; val lastJ = ej - 1
        var i = ei; var j = ej
        while (i > 0 && j > 0 && v[i][j] > 0) {
            val h = hist[off + i - 1]; val c = b[j - 1]
            if (same(h, c) && v[i][j] == v[i - 1][j - 1] + weight(c)) { hist[off + i - 1] = c; i--; j-- }
            else if (v[i][j] == v[i - 1][j] - skip(h)) i-- else j--
        }
        // 對到的那一段後面，紀錄裡還有使用者的話：他往上捲在看舊的
        if (ei < lastUser) return Result(true, emptyList())
        val fresh = b.subList(lastJ + 1, m).toList()
        while (hist.size > lastI + 1) hist.removeAt(hist.size - 1)
        hist.addAll(fresh)
        while (hist.size > 120) hist.removeAt(0)
        return Result(true, fresh.filter { it.user })
    }
}
