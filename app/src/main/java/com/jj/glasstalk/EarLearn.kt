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
    private const val MAX = 190      // 小幫手最多收 200 種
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
        "pair" to listOf("p ei d ui y an j ing"),
        // 0.99.65：以前這三句沒有範本，每次都說「聽起來不太像這一句」
        "gpt" to listOf("HH EY JH P IY T IY", "HH EY JH IY P IY T IY", "h ei j i p i t i", "HH EY j u p i t i", "d a k ai CH AE T JH IY P IY T IY"),
        "muse" to listOf("HH EY M Y UW Z", "HH EY M UW S IY", "h ei m iu s i", "h ei m ou s i", "h ei m i y ou s i", "h ei m ei y ou s i"),
        "newchat" to listOf("k ai x in d ui h ua"),
        "backchat" to listOf("h ui sh ang y i g e d ui h ua"))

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

    // 0.99.31（JJ 12-28 13:46「我講正確的字，他辨識到的內容，不管對或錯，就要加進去」、13:49「他判斷出來的拼音文字是要送給小幫手，當做以後看到這個也 OK」）：
    // 以前「加進去」只教到第一個模型（拼音），他平常用的是第二個，等於沒教到。第二個聽成的字也存起來。代號前面加「2:」的就是給第二個的。
    @Volatile private var twoRaw: String? = null
    @Volatile private var twoMap: Map<String, String> = emptyMap()
    /** 第二個模型聽成的字 → 哪一句。 */
    fun two(): Map<String, String> {
        val r = Prefs.ear2Learned
        if (r != twoRaw) {
            twoMap = r.lines().mapNotNull { l -> val i = l.indexOf('|'); if (i > 0 && i < l.length - 1) l.substring(i + 1) to l.substring(0, i) else null }.toMap()
            twoRaw = r
        }
        return twoMap
    }

    private var plain: Set<String>? = null
    private fun words(ctx: Context): Set<String> = plain ?: ctx.assets.open("ear2_other.txt").bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }.toHashSet().also { plain = it }
    /**
     * 0.99.34（JJ 12-28 14:14「這個要不要加入的？是你幫我決定的哦。」、13:50「結果要不要加進去是我認定的」）：
     * 以前有疑慮的程式自己擋掉，只說「不加」。現在通通列出來，一種一種讓他打勾。
     * why＝有什麼疑慮（null 就是沒有）；lock＝不能打勾的，也寫明為什麼；on＝有沒有打勾，沒有疑慮的先打好。
     */
    class Pick(val code: String, val f: String, val why: String?, val lock: Boolean) {
        var on = why == null
        // 14:16「如果我自己不確定測驗有沒有念好，我可以自己去確認去重聽，從聽完我要不要決定加入就我自己決定啊」：念成這樣的那幾個錄音，旁邊一顆「聽」
        var files: List<String> = emptyList()
        /** 平常喊了沒反應的，聽到幾次。那種沒有錄音。 */
        var times = 0
        /** 0.99.36：喊成功之前幾秒聽到的。0＝不是這種。 */
        var ago = 0
    }

    /** 這兩句會把麥克風打開，提醒要寫清楚。0.99.34 先鎖著問他，0.99.35 他說「反正我也可以自己選吧」（12-28 14:29），不鎖了。 */
    private val OPENS = setOf("rec", "hey")
    // 提醒的講法是他給的：「你可以提示我一下，哎，有點像生活用語這樣，好不好？」（12-28 14:30）
    private fun also(code: String) = if (code in OPENS) "。你關著麥克風聊天，講到它，麥克風會自己打開" else "。加了，講到它也會當成「${EarTeach.nm(code)}」"

    /** 他念這一句、聽成別的。已經會認的回 null，不用問；其他都回一個，要不要加由他決定。 */
    fun pick(ctx: Context, code: String, f: String, times: Int): Pick? {
        if (f.isBlank() || all()[f] == code) return null
        val n = f.split(' ').size
        val o = load(ctx)[f]
        if (n < 2 || f.length < 5) return Pick(code, f, "只聽到半個音，太短了，小幫手沒辦法收", true)
        if (o != null && o != code) {
            if (o != "-" && o != "x") return Pick(code, f, "這是「${EarTeach.nm(o)}」的音，加了兩句會打架", true)
            val s = say(ctx)[f]
            return Pick(code, f, "有點像生活用語" + (if (s == null) "" else "，像「${Ear2.face(s)}」" + often(ctx, s)) + also(code), false)
        }
        return Pick(code, f, when {
            n < 3 -> "很短，旁邊有一點聲音也可能聽成這樣"
            n > 22 -> "很長，可能錄到旁邊的人講話"
            no(ctx, code, f, times) != null -> "聽起來不太像這一句，可能錄到別的聲音"
            else -> null
        }, false)
    }

    /** 第二個模型的，一樣。 */
    fun pick2(ctx: Context, code: String, text: String): Pick? {
        val k = Ear2.key(text)
        val c = Ear2.cmd(text)
        if (k.isBlank() || c == code || (code == "msgq" && c == "msg")) return null
        if (c != null) return Pick("2:$code", k, "這是「${EarTeach.nm(c)}」，加了兩句會打架", true)
        if (k.contains('|')) return null
        return Pick("2:$code", k, when (no2(ctx, code, text)) {
            // 字不一樣、音一樣的也提醒（索以跟所以）。跟口令自己同音的不算
            null -> same(ctx, code, k)?.let { "有點像生活用語，跟「${Ear2.face(it)}」同音" + often(ctx, it) + also(code) }
            "太短" -> "很短，旁邊有一點聲音也可能聽成這樣"
            "太長" -> "很長，可能錄到旁邊的人講話"
            else -> "有點像生活用語" + often(ctx, k) + also(code)
        }, false)
    }

    // 0.99.35（JJ 12-28 14:32「你可以分析一下我們常用的字有哪些嗎？」）：從他兩天的對話紀錄算出來、講過三次以上的詞。只有常見的詞，沒有名字、沒有整句
    private var mine: Set<String>? = null
    private fun often(ctx: Context, w: String): String {
        val m = mine ?: (try { ctx.assets.open("ear_mine.txt").bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }.toHashSet() } catch (_: Throwable) { HashSet() }).also { mine = it }
        return if (w in m) "，你常講" else ""
    }
    private var sounds: Map<String, String>? = null
    private fun snd(t: String) = Ear2.sound(t).replace(" ", "").lowercase()
    private fun same(ctx: Context, code: String, k: String): String? {
        val a = snd(k); if (a.length < 4 || Ear2.near(k)?.let { snd(it) } == a) return null
        val m = sounds ?: HashMap<String, String>().also { h -> for (w in words(ctx)) { val b = snd(w); if (b.length >= 4) h.putIfAbsent(b, w) }; sounds = h }
        return m[a]
    }

    private var says: Map<String, String>? = null
    /** 平常講哪一句也會聽成這個音（電腦上用合成人聲量的），講給他聽才知道在擔心什麼。 */
    private fun say(ctx: Context): Map<String, String> = says ?: HashMap<String, String>().also { m ->
        try { ctx.assets.open("ear_say.txt").bufferedReader(Charsets.UTF_8).forEachLine { l -> val i = l.indexOf('|'); if (i > 0) m[l.substring(0, i)] = l.substring(i + 1) } } catch (_: Throwable) {}
        says = m
    }

    // 用講的練習，有疑慮的先留著，等他看手機的時候再決定。一行一種「哪一句|音|錄音檔,錄音檔」
    fun later(l: List<Pick>) {
        val m = LinkedHashMap<String, String>()
        for (x in Prefs.earWait.lines()) { val p = x.split('|'); if (p.size == 3) m[p[0] + "|" + p[1]] = p[2] }
        for (p in l) m[p.code + "|" + p.f] = p.files.joinToString(",")
        Prefs.earWait = m.entries.toList().takeLast(60).joinToString("\n") { it.key + "|" + it.value }
    }
    /**
     * 0.99.36：喊了沒反應、馬上再喊才成功，前面那一句多半就是漏掉的。只留它聽成的字，存在手機裡，等他自己看要不要加；沒有留聲音。
     * 平常講的話（名單裡有的）、太長的不留。回傳留了幾句。
     */
    fun before(ctx: Context, code: String, l: List<Pair<Int, String>>): Int {
        val k = l.map { it.first to Ear2.key(it.second) }.filter { (_, t) -> t.length in 2..12 && !t.contains('|') && t !in words(ctx) && t !in two() && Ear2.cmd(t) == null }
        if (k.isEmpty()) return 0
        val m = LinkedHashMap<String, String>()
        for (x in Prefs.earWait.lines()) { val p = x.split('|'); if (p.size == 3) m[p[0] + "|" + p[1]] = p[2] }
        for ((s, t) in k) m.putIfAbsent("2:$code|$t", "~$s")
        Prefs.earWait = m.entries.toList().takeLast(60).joinToString("\n") { it.key + "|" + it.value }
        return k.size
    }
    fun waits(ctx: Context): List<Pick> = Prefs.earWait.lines().mapNotNull { x ->
        val p = x.split('|'); if (p.size != 3) return@mapNotNull null
        (if (p[0].startsWith("2:")) pick2(ctx, p[0].substring(2), p[1]) else pick(ctx, p[0], p[1], 1))?.takeIf { !it.lock }?.also { k -> if (p[2].startsWith("~")) { k.ago = p[2].drop(1).toIntOrNull() ?: 1; k.on = false } else k.files = p[2].split(',').filter { f -> f.isNotBlank() } }
    }

    /** 第二個模型聽成的字有沒有疑慮：沒有就回 null。 */
    fun no2(ctx: Context, code: String, text: String): String? {
        val k = Ear2.key(text)
        if (k.length < 2 || (k.all { it in 'a'..'z' } && k.length < 4)) return "太短"
        if (k.length > 16) return "太長"
        val c = Ear2.cmd(text)
        if (c == code) return "已經會認"
        if (c != null) return "是別的口令"
        return if (k in words(ctx)) "跟平常講的話一樣" else null
    }

    /** 平常喊了、第二個模型聽得很像卻不算的：存起來，打開聽力那一頁就問要不要加。 */
    fun near2(code: String, text: String) {
        val k = Ear2.key(text); if (k.isBlank() || k.contains('|') || k in two()) return
        val m = nears2(); val id = "$code|$k"; m[id] = (m[id] ?: 0) + 1
        Prefs.ear2Near = m.entries.toList().takeLast(40).joinToString("\n") { "${it.value}|${it.key}" }
    }
    private fun nears2(): LinkedHashMap<String, Int> {
        val m = LinkedHashMap<String, Int>()
        for (l in Prefs.ear2Near.lines()) { val p = l.split('|'); if (p.size == 3 && p[2].isNotBlank()) m[p[1] + "|" + p[2]] = p[0].toIntOrNull() ?: 1 }
        return m
    }

    /** 0.99.45：每一種記是誰的。 */
    fun add(items: List<Pair<String, String>>, who: String) {
        add(items)
        for ((code, f) in items) EarWho.set(code, if (code.startsWith("2:")) Ear2.key(f) else f, who)
    }
    private fun add(items: List<Pair<String, String>>) {
        val t = LinkedHashMap(two())
        for ((code, f) in items) if (code.startsWith("2:")) { t.remove(Ear2.key(f)); t[Ear2.key(f)] = code.substring(2) }
        while (t.size > MAX) t.remove(t.keys.first())
        Prefs.ear2Learned = t.entries.joinToString("\n") { it.value + "|" + it.key }
        val m = all()
        for ((code, f) in items) { if (code.startsWith("2:")) continue; m.remove(f); m[f] = code }
        while (m.size > MAX) m.remove(m.keys.first())
        save(m)
    }

    /** 教過的全部列出來，最近教的在前面。代號前面有「2:」的是第二個模型的。 */
    fun list(): List<Pair<String, String>> = (two().entries.map { "2:" + it.value to it.key }.reversed() + all().entries.map { it.value to it.key }.reversed())

    /** 只看一個人的。 */
    fun list(who: String): List<Pair<String, String>> { val o = EarWho.owners(); return list().filter { (c, f) -> (o["$c|$f"] ?: EarWho.ME) == who } }

    // 0.99.33（JJ 12-28 14:00「已經加了十二種，你讓我全部刪掉，也太誇張了吧？」）：沒有全部清掉這種事，只能一種一種刪
    fun drop(code: String, f: String) {
        EarWho.set(code, f, EarWho.ME)
        if (code.startsWith("2:")) { val t = LinkedHashMap(two()); t.remove(f); Prefs.ear2Learned = t.entries.joinToString("\n") { it.value + "|" + it.key } }
        else { val m = all(); m.remove(f); save(m) }
    }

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

    fun nearClear() { Prefs.earNear = ""; Prefs.ear2Near = ""; Prefs.earWait = "" }

    /** 可以加的：最像哪一句、音、幾次。檢查跟錄音的一樣，另外一定要像，不管講過幾次。 */
    fun nearOffer(ctx: Context): List<Triple<String, String, Int>> = nears().entries.mapNotNull { (f, n) ->
        val best = LIKE.entries.map { (c, l) -> c to l.minOf { far(it.split(' '), f.split(' ')) } }.minByOrNull { it.second } ?: return@mapNotNull null
        if (best.second > 0.45 || no(ctx, best.first, f, 1) != null) null else Triple(best.first, f, n)
    } + nears2().entries.mapNotNull { (k, n) -> val i = k.indexOf('|'); val c = k.substring(0, i); val t = k.substring(i + 1); if (no2(ctx, c, t) != null) null else Triple("2:$c", t, n) }

    // 0.99.21：成績簿。一行一輪「月日 時分|哪一句|認到|講了|平均分貝|四周分貝」，留最近 400 輪
    class Row(val at: String, val code: String, val good: Int, val said: Int, val db: Int, val floor: Int, val two: Int = 0, val twoOf: Int = 0, val m: Int = 0, val h: Int = 0, val of: Int = 0, val who: String = EarWho.ME)

    /** 現在練的那個人的。 */
    fun rows(): List<Row> { val w = EarWho.now; return every().filter { it.who == w } }
    private fun every(): List<Row> = Prefs.earLast.lines().mapNotNull { l ->
        val p = l.split('|')
        if (p.size < 6) null else Row(p[0], p[1], p[2].toIntOrNull() ?: 0, p[3].toIntOrNull() ?: 0, p[4].toIntOrNull() ?: 0, p[5].toIntOrNull() ?: 0, p.getOrNull(6)?.toIntOrNull() ?: 0, p.getOrNull(7)?.toIntOrNull() ?: 0, p.getOrNull(8)?.toIntOrNull() ?: 0, p.getOrNull(9)?.toIntOrNull() ?: 0, p.getOrNull(10)?.toIntOrNull() ?: 0, p.getOrNull(11)?.takeIf { it.isNotBlank() } ?: EarWho.ME)
    }

    fun record(code: String, good: Int, said: Int, db: Int, floor: Int, two: Int, twoOf: Int, m: Int = 0, h: Int = 0, of: Int = 0) {
        val at = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())
        Prefs.earLast = (Prefs.earLast.lines().filter { it.isNotBlank() } + "$at|$code|$good|$said|$db|$floor|$two|$twoOf|$m|$h|$of|${EarWho.now}").takeLast(400).joinToString("\n")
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

    /** 沒有疑慮就回傳 null；有就回傳是什麼。 */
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
