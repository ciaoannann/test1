package com.jj.glasstalk

import android.content.Context
import java.text.Normalizer

/**
 * 0.99.18：錄完問 JJ 要不要加，加了就教給小幫手（JJ 12-28 09:38「結束之後就要詢問我說，要不要把這個當做是我錄過的聲音放到那個小幫手裡面讓他認」、
 * 09:39「有時候中間可能會有人講話或是什麼的，錄完之後問我說這記錄要不要加進去」）。
 *
 * 存的是「聽到的音」（拼音，去掉聲調）對到哪一句口令，不是聲音。小幫手要整句聽起來一模一樣才算。
 * 加之前先檢查：跟那句口令要有點像、不能太短、不能跟平常講的話或別的口令聽起來一樣（assets/ear_other.txt，合成人聲唸別的話量出來的）。
 */
object EarLearn {
    private const val MAX = 80
    private val LIKE = mapOf(
        "hey" to listOf("HH EY K L AW D", "HH EY K AW D", "h ei k e d e", "h ei k e l ao d e", "h ai k e l ao d e"),
        "mute" to listOf("j in y in", "j ing y in"),
        "rec" to listOf("s ou y in", "sh ou y in", "S OW IH N", "SH OW IH N", "S OW Y IH N"),
        "pocket" to listOf("j in k ou d ai"),
        "send" to listOf("s ong ch u", "s ang ch u", "sh ang ch u"),
        "leave" to listOf("q u R OW K IH D n a b ian", "q u l uo k e n a b ian", "q u R AA K IY n a b ian"),
        "show" to listOf("x ian sh i j ing p ian"),
        "hide" to listOf("g uan d iao j ing p ian", "g uan b i j ing p ian"),
        "recon" to listOf("l u j ing p ian", "k ai sh i l u j ing p ian"),
        "recoff" to listOf("t ing zh i l u j ing p ian"),
        "msgq" to listOf("ch uan x un x i"),
        "nosend" to listOf("b u y ao"),
        "msgr" to listOf("d a k ai M EH S AH N JH ER", "d a k ai m ei s en zh e"),
        "look" to listOf("w o x ian z ai k an d ao d e zh e sh i sh en m e", "w o k an d ao d e zh e sh i sh en m e"),
        "pair" to listOf("p ei d ui y an j ing"))

    /** 拿掉聲調跟英文重音的數字。跟小幫手 EarWords.fold 要一樣。 */
    fun fold(t: String): String = t.trim().split(Regex("\\s+")).joinToString(" ") { x ->
        if (x.isNotEmpty() && x[0] in 'A'..'Z') x.filter { !it.isDigit() }
        else Normalizer.normalize(x, Normalizer.Form.NFD).filter { it.code < 128 }
    }

    /** 音 → 哪一句。 */
    fun all(): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        for (l in Prefs.earLearned.lines()) { val p = l.split('|'); if (p.size == 2 && p[1].isNotBlank()) m[p[1]] = p[0] }
        return m
    }

    private fun save(m: Map<String, String>) { Prefs.earLearned = m.entries.joinToString("\n") { it.value + "|" + it.key } }

    fun add(items: List<Pair<String, String>>) {
        val m = all()
        for ((code, f) in items) { m.remove(f); m[f] = code }
        while (m.size > MAX) m.remove(m.keys.first())
        save(m)
    }

    fun clear() = save(emptyMap())

    // 0.99.21（JJ 12-28 10:21「讓我每一次講都有價值」）：平常喊了、很像口令卻沒認到的，小幫手本來就會把音送回來寫紀錄（near）。
    // 這裡把它們存起來，他打開聽力那一頁就問要不要加。只有音，沒有聲音檔。
    fun near(sound: String) {
        val f = fold(sound)
        if (f.isBlank() || all().containsKey(f)) return
        val m = nears(); m[f] = (m[f] ?: 0) + 1
        Prefs.earNear = m.entries.toList().takeLast(60).joinToString("\n") { "${it.value}|${it.key}" }
    }

    private fun nears(): LinkedHashMap<String, Int> {
        val m = LinkedHashMap<String, Int>()
        for (l in Prefs.earNear.lines()) { val p = l.split('|'); if (p.size == 2 && p[1].isNotBlank()) m[p[1]] = p[0].toIntOrNull() ?: 1 }
        return m
    }

    fun nearClear() { Prefs.earNear = "" }

    /** 可以加的：最像哪一句、音、幾次。檢查跟錄音的一樣，另外一定要像，不管講過幾次。 */
    fun nearOffer(ctx: Context): List<Triple<String, String, Int>> = nears().entries.mapNotNull { (f, n) ->
        val best = LIKE.entries.map { (c, l) -> c to l.minOf { far(it.split(' '), f.split(' ')) } }.minByOrNull { it.second } ?: return@mapNotNull null
        if (best.second > 0.45 || no(ctx, best.first, f, 1) != null) null else Triple(best.first, f, n)
    }

    fun remove(f: String) { val m = all(); if (m.remove(f) != null) save(m) }

    // 0.99.21：成績簿。一行一輪「月日 時分|哪一句|認到|講了|平均分貝|四周分貝」，留最近 400 輪
    class Row(val at: String, val code: String, val good: Int, val said: Int, val db: Int, val floor: Int, val two: Int = 0, val twoOf: Int = 0, val m: Int = 0, val h: Int = 0, val of: Int = 0)

    fun rows(): List<Row> = Prefs.earLast.lines().mapNotNull { l ->
        val p = l.split('|')
        if (p.size < 6) null else Row(p[0], p[1], p[2].toIntOrNull() ?: 0, p[3].toIntOrNull() ?: 0, p[4].toIntOrNull() ?: 0, p[5].toIntOrNull() ?: 0, p.getOrNull(6)?.toIntOrNull() ?: 0, p.getOrNull(7)?.toIntOrNull() ?: 0, p.getOrNull(8)?.toIntOrNull() ?: 0, p.getOrNull(9)?.toIntOrNull() ?: 0, p.getOrNull(10)?.toIntOrNull() ?: 0)
    }

    fun record(code: String, good: Int, said: Int, db: Int, floor: Int, two: Int, twoOf: Int, m: Int = 0, h: Int = 0, of: Int = 0) {
        val at = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())
        Prefs.earLast = (Prefs.earLast.lines().filter { it.isNotBlank() } + "$at|$code|$good|$said|$db|$floor|$two|$twoOf|$m|$h|$of").takeLast(400).joinToString("\n")
    }

    /** 每一句上一輪的結果：認到幾次、講了幾次。 */
    fun last(): Map<String, Pair<Int, Int>> { val m = HashMap<String, Pair<Int, Int>>(); for (r in rows()) m[r.code] = r.good to r.said; return m }

    /** 兩個模型到現在各對幾次，只算兩個都有聽的那幾輪。 */
    fun both(): String {
        val r = rows().filter { it.twoOf > 0 }
        if (r.isEmpty()) return ""
        return "到現在：現在用的 ${r.sumOf { it.good }}／${r.sumOf { it.said }}，第二個 ${r.sumOf { it.two }}／${r.sumOf { it.twoOf }}"
    }

    /** 0.99.26：兩種切法到現在各認到幾次，安靜跟吵的分開算（四周 -50 分貝以上算吵）。 */
    fun cuts(): String {
        fun f(name: String, r: List<Row>) = if (r.isEmpty()) null else "$name：小模型優先 ${r.sumOf { it.m }}／${r.sumOf { it.of }}，小幫手優先 ${r.sumOf { it.h }}／${r.sumOf { it.of }}"
        val r = rows().filter { it.of > 0 }
        return listOfNotNull(f("練習，安靜", r.filter { it.floor <= -50 }), f("練習，很吵", r.filter { it.floor > -50 })).joinToString("\n")
    }

    /** 按鈕下面那一行：上一輪，跟全部加起來。 */
    fun face(code: String): String {
        val r = rows().filter { it.code == code }
        if (r.isEmpty()) return "還沒錄過"
        val l = r.last(); val g = r.sumOf { it.good }; val s = r.sumOf { it.said }
        return "上次 ${l.good}／${l.said}" + (if (r.size > 1) "，全部 $g／$s" else "")
    }

    private var others: Map<String, String>? = null
    private fun load(ctx: Context): Map<String, String> = others ?: HashMap<String, String>().also { m ->
        ctx.assets.open("ear_other.txt").bufferedReader(Charsets.UTF_8).forEachLine { l -> val i = l.indexOf('|'); if (i > 0) m[l.substring(i + 1)] = l.substring(0, i) }
        others = m
    }

    /** 可以加就回傳 null；不行就回傳為什麼。 */
    fun no(ctx: Context, code: String, f: String, times: Int): String? {
        val n = f.split(' ').size
        if (n < 3) return "太短"
        if (n > 22) return "太長"
        val o = load(ctx)[f]
        if (o != null && o != code) return "跟平常講的話太像"
        val like = LIKE[code] ?: return "這句還不能教"
        // 三次裡面有兩次聽起來一模一樣，就是他真的這樣唸，不用再看像不像
        if (times < 2 && like.none { far(it.split(' '), f.split(' ')) <= 0.5 }) return "聽起來不像這句"
        return null
    }

    private fun far(a: List<String>, b: List<String>): Double {
        var prev = IntArray(b.size + 1) { it }
        for (i in 1..a.size) {
            val cur = IntArray(b.size + 1); cur[0] = i
            for (j in 1..b.size) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (if (a[i - 1] == b[j - 1]) 0 else 1))
            prev = cur
        }
        return prev[b.size].toDouble() / maxOf(a.size, b.size)
    }
}
