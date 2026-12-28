package com.jj.glasstalk

import android.app.Activity
import android.app.AlertDialog

/**
 * 0.99.26：小幫手怎麼知道有人在講話（JJ 12-28 11:56「在設定裡給我一個按鈕，然後我們可以調整…第一個是小模型優先，第二個是小幫手優先」）。
 * 0＝自動（安靜看大小聲，很吵才換小模型；0.52.0 起就是這樣），1＝小模型優先，2＝小幫手優先（只看大小聲，原本的）。
 * 平常用的時候，每一種聽了多久、傳了幾段、做了幾次、眼鏡用掉多少電，都記在這裡，拿來比（「我們好好對比」）。不記聲音，也不記講了什麼。
 */
object EarCut {
    private val NAMES = arrayOf("小模型優先：像人聲、又夠大聲才送", "小幫手優先：只看比四周大聲（原本的）", "自動：安靜看大小聲，很吵換小模型")
    private val ORDER = intArrayOf(1, 2, 0)
    private val SHORT = arrayOf("自動", "小模型優先", "小幫手優先")

    fun label() = "怎麼知道你在講話：" + SHORT[Prefs.earCut]

    fun ask(a: Activity, done: () -> Unit) {
        AlertDialog.Builder(a)
            .setTitle("小幫手怎麼知道你在講話？")
            .setSingleChoiceItems(NAMES, ORDER.indexOf(Prefs.earCut)) { d, i -> pick(a, ORDER[i]); d.dismiss(); done() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pick(a: Activity, v: Int) {
        Prefs.earCut = v
        DiagLog.add("切法", "改用：" + SHORT[v])
        HelperLink.cut()
        android.widget.Toast.makeText(a, if (HelperLink.canCut()) "換好了：" + SHORT[v] else "選好了。眼鏡連上之後才會換過去", android.widget.Toast.LENGTH_LONG).show()
    }

    // ---- 平常用的帳：一行一種「哪一種|秒|傳幾段|太長|太遠|做了幾次|用掉幾趴電|小模型開幾秒」 ----
    private var last = LongArray(6)
    private var mode = 0

    /** 小幫手開始聽了：從零算起。 */
    fun begin() { last = LongArray(6); mode = Prefs.earCut }

    private val STAT = Regex(" tried=(\\d+) long=(\\d+) .*far=(\\d+) .*cut=(\\d) secs=(\\d+) vad=(\\d+)s .*batt=(-?\\d+)>(-?\\d+)")

    /** 每五分鐘一次，跟停的時候一次。數字是從開始聽到現在的，所以只加多出來的那一段。 */
    fun stat(l: String) {
        val m = STAT.find(l) ?: return
        val g = m.groupValues.drop(1).map { it.toLong() }
        val now = longArrayOf(g[4], g[0], g[1], g[2], (g[6] - g[7]).coerceAtLeast(0), g[5])
        val c = g[3].toInt()
        if (c == mode) add(c, LongArray(6) { (now[it] - last[it]).coerceAtLeast(0) }, 0)
        mode = c; last = now
        if (l.startsWith("off ") && g[4] >= 60) log()
    }

    fun hit() = add(Prefs.earCut, LongArray(6), 1)

    private fun rows(): HashMap<Int, LongArray> {
        val m = HashMap<Int, LongArray>()
        for (l in Prefs.earCutLog.lines()) { val p = l.split('|').mapNotNull { it.toLongOrNull() }; if (p.size == 8) m[p[0].toInt()] = p.drop(1).toLongArray() }
        return m
    }

    @Synchronized private fun add(c: Int, d: LongArray, hits: Long) {
        val m = rows(); val r = m.getOrPut(c) { LongArray(7) }
        r[0] += d[0]; r[1] += d[1]; r[2] += d[2]; r[3] += d[3]; r[4] += hits; r[5] += d[4]; r[6] += d[5]
        Prefs.earCutLog = m.entries.joinToString("\n") { "${it.key}|" + it.value.joinToString("|") }
    }

    /** 聽力那一頁顯示的：平常用到現在，每一種各怎麼樣。 */
    fun face(): String {
        val m = rows()
        return ORDER.filter { (m[it]?.get(0) ?: 0L) >= 60 }.joinToString("\n") { c ->
            val r = m[c]!!
            "平常用，${SHORT[c]}：聽了 ${r[0] / 60} 分鐘，傳 ${r[1]} 段，做了 ${r[4]} 次，電用掉 ${r[5]}%"
        }
    }

    fun log() { face().lines().filter { it.isNotBlank() }.forEach { DiagLog.add("切法", it) } }
}
