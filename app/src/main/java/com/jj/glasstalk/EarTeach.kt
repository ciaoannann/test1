package com.jj.glasstalk

import android.os.Handler
import android.os.Looper

/**
 * 0.99.17：小幫手聽力的練習跟測試。
 * JJ 12-27 21:07「你在我手機上面寫一個錄音程序，好不好？我去那邊錄，你就可以直接讀」、
 * 12-28 09:13「你做一個幫我錄的，這個好，可以，然後順便給我一個測試的鈕，就讓我按下去可以講，講完之後可以知道小幫手有沒有聽到」。
 *
 * 聲音不存、不送。小幫手只把聽到的「音」（拼音）送回來，寫進紀錄，拿來調準。
 * 做的時候所有口令都不動作，Claude 的麥克風先關掉，做完自己恢復。
 */
object EarTeach {
    private const val ASK_MS = 12_000L        // 測試：等這麼久沒聽到就說沒聽到
    private const val IDLE_MS = 45_000L       // 練習：這麼久都沒聽到就自己停
    private const val READY_MS = 9_000L
    // 0.99.19（JJ 12-28 09:59「把所有要錄的都列出來，然後就預設念三次，念完問我要不要加」「把該錄的必須錄的就做一個按鈕」）：
    // 一句口令一顆按鈕，點哪一句就錄哪一句，三次。
    val ITEMS = linkedMapOf(
        "hey" to "Hey Claude", "mute" to "靜音", "rec" to "收音", "pocket" to "進口袋", "leave" to "去 Rokid 那邊",
        "show" to "顯示鏡片", "hide" to "關掉鏡片", "recon" to "錄鏡片", "recoff" to "停止錄鏡片", "msgq" to "傳訊息",
        "send" to "送出", "nosend" to "不要", "msgr" to "打開 Messenger", "look" to "我現在看到的這是什麼", "pair" to "配對眼鏡", "newchat" to "開新對話", "backchat" to "回上一個對話", "gpt" to "Hey GPT", "muse" to "Hey Muse")
    private const val EACH = 3
    private var word = "hey"
    /** 給人看的名字。前面有「2:」的是要教給第二個模型的。 */
    fun nm(code: String) = (NAMES[code.removePrefix("2:")] ?: code) + (if (code.startsWith("2:")) "（第二個模型）" else "")
    private val NAMES = ITEMS + ("msg" to "傳訊息") + ("train" to "練習口令")
    private val LINE = Regex("^teach (long )?db=(-?\\d+)(?: floor=(-?\\d+) as=(\\S+) \\[(.*)])?.*$")

    @Volatile var on = false
        private set
    var test = false
        private set
    var top = ""
        private set
    var big = ""
        private set
    var note = ""
        private set
    /** 手機那一頁開著的時候，字有變就叫它重畫。 */
    var onChange: (() -> Unit)? = null
    /** MirrorService 給的：能不能做（不能就回傳為什麼）、做完恢復。 */
    @Volatile var begin: (() -> String?)? = null
    @Volatile var end: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var run = 0
    private var done = 0
    private var blank = 0
    private var ready = false
    private var startAt = 0L
    private var lastAt = 0L
    private var holdUntil = 0L
    private var shownAt = 0L
    private var good = 0
    private var said = 0
    /** 這一輪沒認到的：哪一句、聽到的音（去聲調）→ 幾次。 */
    private val miss = LinkedHashMap<Pair<String, String>, Int>()
    /** 錄完、聽成別的那幾種，全部。不是空的就是在等他決定要不要加。 */
    var offer: List<EarLearn.Pick> = emptyList()
        private set

    // 0.99.20（JJ 12-28 10:05「我在騎車的時候我就用語音打開…然後他就幫我開，然後開始錄完，結束，然後要不要加進去」）：
    // 全部用講的。說「練習口令」就從還沒全部認到的那幾句開始；說「練習收音」就只練那一句。念完用講的回答「加進去」「不要」，說「結束」就停。
    private var voice = false
    private var asking = false
    private val queue = ArrayDeque<String>()
    private const val ANSWER_MS = 20_000L
    private const val TAIL = "(?: (?:l e|b a|a|l a|o|h ao l e|h ao|y e|n a|ba|q u|l ai|y i x ia|ch u))*"
    private val NO = Regex("^(?:(?:a|en|e|n a) )*(?:b u (?:y ao|y ong|j ia|h ao|x ing|s uan|x iang|k e)|b ie j ia|s uan l e|x ian b u).*$")
    private val YES2 = Regex("(?:^| )(?:j ia|j iao|zh a|q ia|x ia|j ie|j ian) (?:j in|j ing) (?:q u|q ue|l ai)(?: |$)")
    private val YES = Regex("^(?:(?:a|en|e|h ao|n a|y ao|d ui|k e y i|b a t a|b ang w o) )*(?:(?:j ia|zh a|q ia|x ia|j ie|j ian) (?:j in|j ing|q in|q ing|sh ang|r u|x ia)(?: q u| l ai| ch u)?|j ia|h ao|y ao|d ui|k e y i|OW K EY)$TAIL$")
    private val END = Regex("^(?:(?:a|en|e|h ao|n a|n i|w o y ao) )*(?:j ie sh u(?: h uan)?|j ie s u|t ing zh i|b u l ian l e|b u l u l e)(?: l ian x i| k ou l ing)?$TAIL$")

    /** 用講的開始。code＝只練那一句；null＝把還沒全部認到、還沒錄過的一句一句練。 */
    fun startVoice(code: String?) {
        if (on) return
        queue.clear()
        if (code != null) queue.add(code)
        else {
            val last = EarLearn.last()
            queue.addAll(ITEMS.keys.filter { val r = last[it]; r != null && r.first < r.second })
            queue.addAll(ITEMS.keys.filter { it !in last })
        }
        val c = queue.removeFirstOrNull()
        if (c == null) { DiagLog.add("練習", "用講的開始，可是每一句上次都全部認到，不用練"); HelperLink.ghostPage("每一句上次都認到", "不用練了", 0, 0, 4_000L); return }
        DiagLog.add("練習", "用講的開始，要練 ${queue.size + 1} 句")
        begin(c, true)
    }

    private fun now() = System.currentTimeMillis()

    /** 都在主執行緒叫。code＝要錄哪一句；null＝測試，隨便講一句。 */
    fun start(code: String?) { if (!on) { queue.clear(); begin(code, false) } }

    private fun begin(code: String?, byVoice: Boolean) {
        if (on) return
        voice = byVoice; asking = false
        val testOnly = code == null
        offer = emptyList(); miss.clear(); fromNear = false
        if (code != null) word = code
        val b = begin
        on = true
        val no = if (b == null) "「Claude 鏡像」沒有開，先按「重開鏡像」" else try { b() } catch (t: Throwable) { "出錯了：" + t.javaClass.simpleName }
        if (no != null) {
            on = false
            DiagLog.add("練習", "現在不能做：$no")
            page("", "現在不能做", no)
            if (voice) HelperLink.ghostPage("現在不能練習", no.take(14), 0, 0, 4_000L)
            return
        }
        run++
        test = testOnly
        done = 0; blank = 0; good = 0; said = 0; ready = false; half = null
        startAt = now(); lastAt = startAt; holdUntil = 0L; shownAt = 0L
        DiagLog.add("練習", if (live) "即時看收音：開始" else if (testOnly) "測試：開始，請小幫手聽一句" else "錄「${ITEMS[word]}」：開始，$EACH 次")
        page("", "準備中", "等兩三秒，看到「請說」再講")
        EarClips.newRound(); clip = null; tries.clear(); dotsOn = false
        relist = null
        HelperLink.appCtx?.let { Ear2.open(it) }
        if (live) HelperLink.earLive() else HelperLink.earTeach(true)
        main.postDelayed(tick, 500L)
    }

    // 0.99.21（JJ 12-28 10:12「錄完應該也就是同時會顯示它模型測到的是什麼字吧」、10:19「還要顯示它拼音得到了什麼，然後你要幫我分析評估，要記錄」）
    /** 這一輪每一次聽到什麼：第幾次、對不對、聽到的音、大小聲、四周多吵。 */
    private class Try(val ok: Boolean, val sound: String, val got: String, val db: Int, val floor: Int) {
        /** 第二個模型：聽到的字、對不對。null＝還沒回來或沒開。 */
        var two: String? = null
        var twoOk = false
        /** 0.99.26：兩種切法各怎麼樣。空的＝舊的小幫手，沒有比。 */
        val sides = HashMap<String, Side>()
        var file: String? = null
        var at = 0L
    }
    private class Side { var long = false; var one = false; var two: Boolean? = null; var main = false }
    private val tries = ArrayList<Try>()
    private var dotsOn = false

    private fun heardList() = tries.withIndex().joinToString("\n") { (i, t) ->
        "${i + 1}　" + (if (t.ok) "✓" else "✗") + "　" + nice(t.sound).ifEmpty { "（聽不出字）" } + (if (!t.ok && t.got.isNotEmpty()) "　當成「${t.got}」" else "") + "　" + short(t.db) +
            (t.two?.let { "\n　　第二個　" + (if (t.twoOk) "✓" else "✗") + "　" + Ear2.face(it).ifEmpty { "（聽不出字）" } } ?: "") + cutLine(t) }

    private val HEAD = setOf("b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h", "j", "q", "x", "zh", "ch", "sh", "r", "z", "c", "s", "y", "w")
    /** 給人看的拼音：聲母跟韻母接起來（sh ōu y īn → shōu yīn），英文的音把數字拿掉。 */
    fun nice(s: String): String {
        val b = StringBuilder()
        for (t in s.split(' ')) { if (t.isEmpty()) continue; b.append(t.trimEnd('0', '1', '2')); if (t !in HEAD) b.append(' ') }
        return b.toString().trim()
    }

    private fun bytes(b64: String) = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)

    /** 同一句也給第二個模型聽。只顯示，不影響認不認、加不加。 */
    private fun second(pcm: String?, t: Try) {
        if (pcm == null) return
        val my = run; val w = word; val n = tries.size
        Ear2.hear(bytes(pcm)) { r ->
            if (r == null || my != run || t !in tries) return@hear
            t.two = r.trim(); t.twoOk = Ear2.cmd(r).let { it == w || (w == "msgq" && it == "msg") }
            DiagLog.add("練習", "第二個模型：「${ITEMS[w]}」 $n/$EACH ${if (t.twoOk) "對" else "不對"} ${Ear2.ms} 毫秒 [${if (w == "msgq") "（傳訊息，內容不寫）" else t.two?.let { Ear2.face(it) }}]")
            // 還停在這一次的畫面才補上去
            if (on && !asking && tries.lastOrNull() === t) { page(line(t), big, "講了 $done 次，共 $EACH 次\n" + heardList()); lens() } else if (!on) relist?.let { page(top, big, it()) }
        }
    }

    /** 鏡片上面那一行小字。 */
    private fun line(t: Try) = (if (t.ok) "對　" else "錯　") + nice(t.sound).ifEmpty { "聽不出字" }.take(if (t.two == null) 24 else 18).trim() +
        (t.two?.let { "　　第二個：" + (if (t.twoOk) "對　" else "錯　") + Ear2.face(it).ifEmpty { "聽不出字" }.take(7) } ?: "")
    /** 做完停在結果那一頁的時候，第二個答案晚到要怎麼重寫下面的字。 */
    private var relist: (() -> String)? = null

    private fun short(db: Int) = if (db >= -25) "夠大聲" else if (db >= -35) "有點小聲" else "很小聲"
    private fun around() = if (tries.isEmpty()) 0 else tries.map { it.floor }.average().toInt()

    // 「平常講話」：隨便聊三十秒，看有沒有哪一句被當成口令（別人的喚醒詞工具也都要錄一段不是口令的話來檢查）
    private var talk = false
    private var talkN = 0
    private val talkBad = ArrayList<String>()
    private const val TALK_MS = 30_000L

    // 0.99.24「即時看收音」（JJ 12-28 11:20「你也做一個即時測試的模式，讓我點下去之後就知道現在小幫手的收音狀況」「我想知道小幫手什麼時候會當做人聲，什麼時候會當做沒有人聲」）：
    // 現在多大聲、過不過得了門檻、像不像人在講話，每一段送不送、為什麼。聽成什麼字只顯示在這一頁，不存、不寫進紀錄。口令不動作。
    class Seen(val at: String, val head: String, tail: String) {
        val ms = System.currentTimeMillis()
        /** 兩種切法各自的結果：m／h → 一句話。空的＝舊的小幫手，只有一種。 */
        val by = LinkedHashMap<String, String>()
        var tail: String = tail
            get() = if (by.isEmpty()) field else {
                val m = by["m"]; val h = by["h"]
                if (m != null && m == h) "兩種都$m"
                else "小模型優先：" + (m ?: miss("沒送，不像人在講話")) + "\n→ 小幫手優先：" + (h ?: miss("沒送，沒有比四周大聲"))
            }
        private fun miss(why: String) = if (System.currentTimeMillis() - ms < 1_400L) "…" else why
    }
    var live = false
        private set
    var liveDb = -90; private set
    var liveGate = -58; private set
    var liveV = 0; private set
    var liveTalk = false; private set
    /** 0.99.25：四周很吵，小幫手改用人聲判斷（0.52.0 起）。 */
    var liveNoisy = false; private set
    val seen = ArrayDeque<Seen>()
    var onLive: (() -> Unit)? = null
    private const val LIVE_MS = 180_000L
    private var human = 0; private var noise = 0; private var skipped = 0
    /** 兩種各送幾段：人聲、不是人聲、認成口令。 */
    private val sent = HashMap<String, IntArray>()
    fun pairing() = live && HelperLink.canCut()
    private fun sums() = if (sent.isEmpty()) "是人聲 $human 段，不像人聲 $noise 段，太短或太長 $skipped 段"
        else listOf("m", "h").joinToString("\n") { b -> val n = sent[b] ?: IntArray(3); cutName(b) + "：送了 ${n[0] + n[1]} 段，人聲 ${n[0]}、不是人聲 ${n[1]}，口令 ${n[2]}" }

    fun startLive() {
        if (on) return
        if (!HelperLink.canLive()) { page("", "現在不能看", "小幫手沒連上，或還是舊版"); return }
        queue.clear(); live = true; seen.clear(); human = 0; noise = 0; skipped = 0; sent.clear(); liveDb = -90; liveV = 0; liveTalk = false; liveNoisy = false
        begin(null, false)
        if (!on) live = false
    }

    fun liveState() = if (!liveTalk) "安靜" else if (liveV >= 50) "有人在講話" else "有聲音，不像人聲"
    private val LIVE = Regex("^teach live db=(-?\\d+) gate=(-?\\d+) talk=(\\d) v=(\\d+)(?: noisy=(\\d))?$")
    private val SEG = Regex("^teach seg (ok|long|short|far) db=(-?\\d+)(?: len=(\\d+))?(?: v=(-?\\d+))?(?: as=(\\S+) \\[(.*)])?$")

    private fun liveLine(l: String, pcm: String?, by: String) {
        LIVE.matchEntire(l)?.let { m ->
            liveDb = m.groupValues[1].toInt(); liveGate = m.groupValues[2].toInt(); liveTalk = m.groupValues[3] == "1"
            liveNoisy = m.groupValues[5] == "1"
            // 分數跳得快，往下掉的時候慢一點，眼睛才看得到
            liveV = maxOf(m.groupValues[4].toInt(), if (liveTalk) liveV - 12 else 0)
            try { onLive?.invoke() } catch (_: Throwable) {}
            return
        }
        val m = SEG.matchEntire(l) ?: return
        val db = m.groupValues[2].toInt(); val v = m.groupValues[4].toIntOrNull() ?: -1
        val at = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val sec = m.groupValues[3].toIntOrNull()?.let { "%.1f 秒".format(it / 10f) }
        if (by.isNotEmpty()) { liveBoth(m.groupValues[1], db, v, at, sec, nice(m.groupValues[6].trim()), m.groupValues[5], pcm, by); return }
        when (m.groupValues[1]) {
            "short" -> { skipped++; row(Seen(at, "太短", "沒有拿去認")); DiagLog.add("即時收音", "太短 $db 分貝，不認") }
            "long" -> { skipped++; row(Seen(at, "太長　" + (if (v >= 50) "是人聲" else "不像人聲"), "超過四秒半，只看開頭是不是「傳訊息」")); DiagLog.add("即時收音", "太長 $db 分貝，人聲 $v") }
            else -> {
                if (v >= 50) human++ else noise++
                val s = Seen(at, listOfNotNull(sec, short(db), (if (v >= 50) "是人聲" else "不像人聲") + "（$v 分）").joinToString("　"), "認認看…")
                row(s)
                fun done(words: String?, c: String?) {
                    s.tail = (if (words.isNullOrEmpty()) "聽不出字" else "聽成「$words」") + "　" + (if (c == null) "不是口令，丟掉" else "口令：「${NAMES[c] ?: c}」")
                    DiagLog.add("即時收音", "${sec.orEmpty()} $db 分貝，人聲 $v，" + (if (words.isNullOrEmpty()) "聽不出字" else if (c == null) "不是口令" else "口令 $c"))
                    try { onChange?.invoke() } catch (_: Throwable) {}
                }
                val one = m.groupValues[5]; val my = run
                val sound = nice(m.groupValues[6].trim())
                if (pcm == null) done(sound, one.takeIf { it != "-" && it != "~" })
                else Ear2.hear(bytes(pcm)) { r -> if (my == run) { if (r == null) done(sound, one.takeIf { it != "-" && it != "~" }) else done(Ear2.face(r), Ear2.cmd(r)) } }
            }
        }
    }

    /** 兩種一起看：同一句的兩邊併成一筆，寫各自送了沒、為什麼。 */
    private fun liveBoth(kind: String, db: Int, v: Int, at: String, sec: String?, sound: String, code: String, pcm: String?, by: String) {
        val s = seen.firstOrNull { now() - it.ms < 1_800L && it.by.isNotEmpty() && by !in it.by }
            ?: Seen(at, listOfNotNull(sec, short(db), if (v < 0) null else (if (v >= 50) "是人聲" else "不像人聲") + "（$v 分）").joinToString("　"), "").also {
                it.by[by] = "…"; row(it); val my = run
                main.postDelayed({ if (my == run) try { onChange?.invoke() } catch (_: Throwable) {} }, 1_500L)
            }
        fun put(x: String) { s.by[by] = x; try { onChange?.invoke() } catch (_: Throwable) {} }
        val tag = cutName(by)
        when (kind) {
            "short" -> { put("沒送，太短"); DiagLog.add("即時收音", "$tag：太短 $db 分貝，不送") }
            "far" -> { put("沒送，太小聲，當作遠處的人"); DiagLog.add("即時收音", "$tag：太小聲 $db 分貝，不送") }
            "long" -> { put("太長，只看開頭是不是「傳訊息」"); DiagLog.add("即時收音", "$tag：太長 $db 分貝，人聲 $v") }
            else -> {
                val n = sent.getOrPut(by) { IntArray(3) }; if (v >= 50) n[0]++ else n[1]++
                put("送了，認認看…")
                fun done(words: String?, c: String?) {
                    if (c != null) n[2]++
                    put("送了，" + (if (words.isNullOrEmpty()) "聽不出字" else "聽成「$words」") + "，" + (if (c == null) "不是口令" else "口令「${NAMES[c] ?: c}」"))
                    DiagLog.add("即時收音", "$tag：送了，${sec.orEmpty()} $db 分貝，人聲 $v，" + (if (words.isNullOrEmpty()) "聽不出字" else if (c == null) "不是口令" else "口令 $c"))
                }
                val my = run; val c1 = code.takeIf { it != "-" && it != "~" }
                if (pcm == null) done(sound, c1)
                else Ear2.hear(bytes(pcm)) { r -> if (my == run) { if (r == null) done(sound, c1) else done(Ear2.face(r), Ear2.cmd(r)) } }
            }
        }
    }

    private fun row(s: Seen) { seen.addFirst(s); while (seen.size > 6) seen.removeLast(); try { onChange?.invoke() } catch (_: Throwable) {} }

    fun startTalk() { if (on) return; queue.clear(); talk = true; talkN = 0; talkBad.clear(); begin(null, false); if (!on) talk = false }

    private fun talked(code: String, f: String, long: Boolean, db: Int, pcm: String?) {
        talkN++
        // 0.99.24：第二個模型也要檢查。聽到的字不顯示、不存，只看有沒有被當成口令
        if (!long && pcm != null) { val my = run
            Ear2.hear(bytes(pcm)) { r -> val c = r?.let { Ear2.cmd(it) }
                if (c != null && my == run && talk) {
                    DiagLog.add("練習", "平常講話，第二個模型當成「${NAMES[c] ?: c}」$db 分貝")
                    talkBad.add("第二個模型當成「${NAMES[c] ?: c}」" + (if (EarLearn.two()[Ear2.key(r)] == c) "（你教過的「${Ear2.face(Ear2.key(r))}」）" else ""))
                    page("隨便聊，不要講口令", "聽了 $talkN 句", "亂認了：" + talkBad.joinToString("、")); lens()
                } } }
        if (!long && code != "-") {
            // 0.99.34：以前這裡會自己把他教過的那一種拿掉。那也是他決定的事，只告訴他是哪一種
            val mine = EarLearn.all()[f] == code
            DiagLog.add("練習", "平常講話被當成「${NAMES[code] ?: code}」$db 分貝 [$f]" + (if (mine) "：是他教過的唸法" else "：是原本就會認的"))
            talkBad.add("「${NAMES[code] ?: code}」" + (if (mine) "（你教過的「${nice(f)}」）" else ""))
        }
        page("隨便聊，不要講口令", "聽了 $talkN 句", if (talkBad.isEmpty()) "目前沒有亂認" else "亂認了：" + talkBad.joinToString("、"))
        lens()
    }

    private fun talkEnd() {
        DiagLog.add("練習", "平常講話：聽了 $talkN 句，亂認 ${talkBad.size} 句")
        finish("平常講話檢查完了", if (talkN == 0) "沒聽到你講話" else if (talkBad.isEmpty()) "沒有亂認" else "亂認了 ${talkBad.size} 句",
            "聽了 $talkN 句。" + (if (talkBad.isEmpty()) "" else "\n" + talkBad.joinToString("、")) + (if (talkBad.any { it.contains("你教過") }) "\n要不要拿掉由你決定，在「我教過的唸法」點那一行。" else "") + "\n講的內容沒有存。")
    }

    /** 練習的時候，每一句的聲音會比「聽成什麼」早一點到。 */
    @Volatile private var clip: String? = null
    fun clip(b64: String) { if (on) clip = b64 }

    private val BY = Regex(" by=([mh])$")

    /** 小幫手送來的，不在主執行緒。聲音跟著它後面那一行走，兩種切法的才不會弄混。 */
    fun heard(l: String) {
        val live = l.startsWith("teach live")
        val c = if (live) null else clip
        if (!live) clip = null
        main.post { arrive(l, c) }
    }

    // 0.99.26（JJ 12-28 11:56「我們好好對比，或者是做到測試的程式、錄音的程式裡面去測試也可以」）：
    // 同一句話，小模型優先（m）跟小幫手優先（h）同時切、各自認，成績才比得準。先到的等另一個 1.5 秒，配成一對再算一次。
    private class Half(val by: String, val l: String, val pcm: String?, val at: Long)
    private var half: Half? = null
    private const val MATE_MS = 1_500L
    /** 平常會用的那一種；自動的在安靜的地方兩種差不多，當作小模型優先。 */
    private fun mine() = if (Prefs.earCut == 2) "h" else "m"

    private fun arrive(l: String, pcm: String?) {
        if (!on) return
        val by = BY.find(l)?.groupValues?.get(1)
        if (by == null) { hear(l, pcm); return }
        val s = l.removeSuffix(" by=$by")
        if (live) { liveLine(s, pcm, by); return }
        // 測試、平常講話、回答要不要加：只看平常會用的那一種
        if (test || asking) { if (by == mine()) hear(s, pcm); return }
        if (!ready || now() < holdUntil) { late(by, s, pcm); return }
        val h = half
        val x = Half(by, s, pcm, now())
        if (h == null) {
            if (late(by, s, pcm)) return
            half = x
            main.postDelayed({ if (half === x) { half = null; if (on) pair(x, null) } }, MATE_MS)
        } else if (h.by != by) { half = null; if (by == "m") pair(x, h) else pair(h, x) }
        else { half = x; pair(h, null); main.postDelayed({ if (half === x) { half = null; if (on) pair(x, null) } }, MATE_MS) }
    }

    private fun isLong(h: Half) = h.l.startsWith("teach long")

    private fun pair(a: Half, b: Half?) {
        val two = listOfNotNull(a, b)
        val main1 = two.firstOrNull { it.by == mine() && !isLong(it) } ?: two.firstOrNull { !isLong(it) } ?: two[0]
        val v = Regex(" v=(\\d+)$").find(main1.l)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        if (b == null && v in 0..49) { DiagLog.add("練習", "只有${cutName(a.by)}切到，不像人聲（$v 分），不算"); return }
        val before = tries.size
        hear(main1.l, main1.pcm)
        val t = tries.lastOrNull() ?: return
        if (tries.size == before) return
        t.at = now()
        for (h in two) side(t, h, h === main1)
        if (b == null) DiagLog.add("練習", "這一次只有${cutName(a.by)}切到")
    }

    private fun cutName(by: String) = if (by == "m") "小模型優先" else "小幫手優先"

    /** 晚到的那一半：三秒內的補到上一次去。 */
    private fun late(by: String, l: String, pcm: String?): Boolean {
        val t = tries.lastOrNull() ?: return false
        if (t.at == 0L || now() - t.at > 3_000L || t.sides.containsKey(by)) return false
        side(t, Half(by, l, pcm, now()), false); return true
    }

    private fun side(t: Try, h: Half, isMain: Boolean) {
        val s = Side(); t.sides[h.by] = s
        if (isLong(h)) { s.long = true; return }
        val c = LINE.matchEntire(h.l)?.groupValues?.get(4)
        s.one = c == word || (word == "msgq" && c == "msg")
        if (isMain) { s.main = true; return }
        if (h.pcm == null) return
        val my = run; val w = word
        Ear2.hear(bytes(h.pcm)) { r -> if (r != null && my == run) s.two = Ear2.cmd(r).let { it == w || (w == "msgq" && it == "msg") } }
    }

    /** 這一種切法，這一次有沒有認到（照平常用的模型算）。 */
    private fun got(t: Try, by: String): Boolean {
        val s = t.sides[by] ?: return false
        if (s.long) return false
        val two = if (s.main) t.two?.let { t.twoOk } else s.two
        return when (Prefs.earModel) { 0 -> s.one; 1 -> two ?: s.one; else -> s.one || two == true }
    }
    private fun paired() = tries.filter { it.sides.isNotEmpty() }
    private fun cutLine(t: Try) = if (t.sides.isEmpty()) "" else "\n　　" + listOf("m", "h").joinToString("　") { by ->
        cutName(by) + (if (got(t, by)) " ✓" else " ✗" + (if (t.sides[by] == null) "（沒切到）" else if (t.sides[by]!!.long) "（太長）" else "")) }

    private fun hear(l: String, pcm0: String?) {
        if (!on) return
        if (l.startsWith("on load=")) { ready = true; lastAt = now(); lastTalk = lastAt; ask(); return }
        if (live && l.startsWith("teach ")) { liveLine(l, pcm0, ""); return }
        if (l.startsWith("ERR") || l.startsWith("limit")) { finish("沒有做成", "小幫手開不了麥克風", l.take(60)); return }
        val m = LINE.matchEntire(l) ?: return
        val long = m.groupValues[1].isNotEmpty()
        val db = m.groupValues[2].toIntOrNull() ?: -99
        val code = m.groupValues[4]
        // 「傳訊息給誰、說什麼」：內容不寫進紀錄
        val pcm = pcm0
        val sound = if (code == "msg") "（傳訊息，內容不寫）" else m.groupValues[5].trim()
        if (!ready || now() < holdUntil) { DiagLog.add("練習", "換句子的空檔聽到一段，不算（$db 分貝）"); return }
        lastAt = now()
        if (test && !talk) {
            val got = NAMES[code] ?: if (code.startsWith("train-")) "練習" + NAMES[code.substring(6)].orEmpty() else null
            if (!long && pcm != null) { val my = run
                Ear2.hear(bytes(pcm)) { r -> if (r != null && my == run && !on) {
                    val c = Ear2.cmd(r); val msg = c == "msgq" || c == "msg"
                    DiagLog.add("練習", "測試，第二個模型：${NAMES[c] ?: "不是口令"} ${Ear2.ms} 毫秒 [${if (msg) "（傳訊息，內容不寫）" else Ear2.face(r)}]")
                    page(top, big, note + "\n第二個模型聽成：" + Ear2.face(r).ifEmpty { "（聽不出字）" } + (if (c != null) "，認成「${NAMES[c]}」" else "，不是口令"))
                } } }
            DiagLog.add("練習", "測試結果：" + (if (long) "太長" else "認成「${got ?: "沒認出來"}」 [$sound]") + "，$db 分貝")
            when {
                long -> finish("太長了", "講短一點，再按一次", "超過四秒半，小幫手不認")
                got != null -> finish("聽到了", got, loud(db))
                sound.isEmpty() -> finish("沒聽清楚", "有聲音，聽不出字", loud(db))
                else -> finish("沒認出來", "再按一次試試", "聽成：$sound\n" + loud(db))
            }
            return
        }
        val f = EarLearn.fold(sound)
        if (talk) { talked(code, f, long, db, pcm); return }
        if (voice && !long && END.matches(f) && !(word == "recoff" && f.startsWith("t ing"))) { DiagLog.add("練習", "他說結束 [$sound]"); offer = emptyList(); finish("練習", "結束了", ""); return }
        if (asking) {
            when {
                code == "nosend" || NO.matches(f) -> { DiagLog.add("練習", "他說不要 [$sound]"); reply(false) }
                YES.matches(f) || YES2.containsMatchIn(f) -> { DiagLog.add("練習", "他說加進去 [$sound]"); reply(true) }
                else -> { DiagLog.add("練習", "等他說要不要加，這句聽不懂 as=$code $db 分貝 [$sound]"); question() }
            }
            return
        }
        val name = ITEMS[word].orEmpty()
        if (long) { DiagLog.add("練習", "「$name」：太長，不算（$db 分貝）"); show("短一點，再說一次", name); return }
        val ok = code == word || (word == "msgq" && code == "msg")
        DiagLog.add("練習", "「$name」 ${done + 1}/$EACH ${if (ok) "認到" else "沒認到"} as=$code $db 分貝 [$sound]")
        if (code == "-" && sound.isNotEmpty()) { val k = word to EarLearn.fold(sound); miss[k] = (miss[k] ?: 0) + 1 }
        // 完全聽不出字的最多重來兩次，第三次就算一次，不要一直卡在同一句
        // 0.99.24：聲音像人在講話、第二個模型也開著，就算一次，讓它也聽聽看（12-28 11:03 有一次眼鏡聽不出字就跳過了）
        val v = Regex(" v=(\\d+)$").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        if (sound.isEmpty() && blank < 2 && !(v >= 50 && pcm != null && Ear2.opened)) { blank++; show("沒聽清楚，再說一次", name); return }
        blank = 0
        said++; if (ok) good++
        var file: String? = null
        if (pcm != null) HelperLink.appCtx?.let { c -> try { file = EarClips.save(c, name, said, ok, pcm) } catch (e: Throwable) { DiagLog.error("練習", "存錄音出錯", e) } }
        done++
        val got = if (ok || code == "-") "" else NAMES[code].orEmpty()
        val t = Try(ok, sound, got, db, m.groupValues[3].toIntOrNull() ?: -99)
        t.file = file
        tries.add(t)
        // 上面那一行小字換成剛剛聽到的，大字照樣是要唸的那一句
        page(line(t), name, "講了 $done 次，共 $EACH 次\n" + heardList())
        dotsOn = true; lens()
        second(pcm, t)
        if (done < EACH) return
        val my = run
        holdUntil = now() + 60_000L
        main.postDelayed({ if (on && my == run) wrap() }, if (Ear2.opened) 1_300L else 700L)
    }

    /** 0.99.31：第二個模型這一輪聽成別的字的那幾種。0.99.34：有疑慮的也列出來，寫是什麼疑慮，由他決定。 */
    private fun sift2(): List<EarLearn.Pick> {
        val ctx = HelperLink.appCtx ?: return emptyList()
        return tries.mapNotNull { t -> t.two?.takeIf { !t.twoOk && it.isNotBlank() } }.map { Ear2.key(it) }.distinct().mapNotNull { k ->
            val p = try { EarLearn.pick2(ctx, word, k) } catch (e: Throwable) { DiagLog.error("練習", "檢查出錯", e); null } ?: return@mapNotNull null
            p.files = tries.filter { t -> !t.twoOk && t.two?.let { Ear2.key(it) } == k }.mapNotNull { it.file }
            DiagLog.add("練習", "第二個模型把「${NAMES[word]}」聽成 [${if (word == "msgq") "（不寫）" else k}]，" + tell(p))
            p
        }
    }
    private fun tell(p: EarLearn.Pick) = if (p.lock) "不能加：${p.why}" else if (p.why != null) "有疑慮，讓他決定：${p.why}" else "可以加"

    /** 全部講完：沒認到的先檢查能不能加，再問他要不要加。 */
    private fun wrap() {
        HelperLink.appCtx?.let { c -> try { EarClips.note(c, tries.mapNotNull { t -> t.file?.let { "$it｜${ITEMS[word]}｜${t.sound.ifEmpty { "（聽不出）" }}｜${t.two?.ifEmpty { "（聽不出）" } ?: "（沒開）"}｜${t.db}" } }) } catch (e: Throwable) { DiagLog.error("練習", "寫聽到的字出錯", e) } }
        val picks = sift2() + sift()
        val name = ITEMS[word].orEmpty()
        val loud = if (tries.isEmpty()) 0 else tries.map { it.db }.average().toInt()
        val two = tries.filter { it.two != null }
        val pr = paired()
        EarLearn.record(word, good, said, loud, around(), two.count { it.twoOk }, two.size, pr.count { got(it, "m") }, pr.count { got(it, "h") }, pr.size)
        if (pr.isNotEmpty()) DiagLog.add("練習", "切法：「$name」 小模型優先 ${pr.count { got(it, "m") }}/${pr.size}（沒切到 ${pr.count { it.sides["m"] == null }}），小幫手優先 ${pr.count { got(it, "h") }}/${pr.size}（沒切到 ${pr.count { it.sides["h"] == null }}），四周 ${around()}")
        DiagLog.add("練習", "成績：「$name」 $good/$said，平均 $loud 分貝，四周 ${around()}（${if (around() > -50) "吵" else "安靜"}）" + (if (two.isEmpty()) "" else "，第二個模型 ${two.count { it.twoOk }}/${two.size}"))
        if (voice) {
            // 用講的練習（騎車、手機在口袋）只問沒有疑慮的；有疑慮的留到手機那一頁，讓他看了、聽了再決定
            val yes = picks.filter { it.why == null }; val wait = picks.filter { it.why != null && !it.lock }
            if (wait.isNotEmpty()) { EarLearn.later(wait); DiagLog.add("練習", "有疑慮的 ${wait.size} 種留到手機那一頁給他決定") }
            if (yes.isEmpty()) { DiagLog.add("練習", "「$name」 $said 次認到 $good 次，沒有要加的"); dotsOn = false; page("認到 $good 次，共 $said 次", if (good == said) "都認到了" else "這句沒有要加的", heardList()); lens(); next(); return }
            offer = yes; asking = true; lastAt = now(); holdUntil = now() + 300L
            DiagLog.add("練習", "「$name」 $said 次認到 $good 次，問他要不要加 ${yes.size} 種")
            question()
            return
        }
        val g = good; val n = said
        fun sum() = "「$name」講了 $n 次，認到 $g 次。\n" + heardList()
        if (picks.isEmpty()) {
            val rest = if (g < n) "\n有幾次聽成別的，再錄一次看看。" else ""
            relist = { sum() + rest }
            finish("錄完了", if (g == n) "都認到，不用加" else "這次沒有要加的", sum() + rest)
            return
        }
        offer = picks
        relist = { sum() }
        finish("錄完了", "要加進去嗎？", sum())
    }

    /** 第一個模型沒認到的，一種一種檢查。有疑慮的也留著，由他決定。 */
    private fun sift(): List<EarLearn.Pick> {
        val ctx = HelperLink.appCtx ?: return emptyList()
        return miss.entries.mapNotNull { (k, n) ->
            val p = try { EarLearn.pick(ctx, k.first, k.second, n) } catch (e: Throwable) { DiagLog.error("練習", "檢查出錯", e); null } ?: return@mapNotNull null
            p.files = tries.filter { t -> !t.ok && EarLearn.fold(t.sound) == k.second }.mapNotNull { it.file }
            DiagLog.add("練習", "沒認到的唸法：${NAMES[k.first]} [${k.second}] $n 次，" + tell(p))
            p
        }
    }

    private fun question() { page("說「加進去」或「不要」", "要加進去嗎？", ""); lens() }

    /** 用講的回答。 */
    private fun reply(yes: Boolean) {
        val o = offer
        offer = emptyList(); asking = false
        if (!yes) DiagLog.add("練習", "這一輪的錄音刪掉 ${EarClips.dropRound()} 個")
        if (yes) {
            put(o)
            DiagLog.add("練習", "加進去了：" + o.joinToString("；") { "${nm(it.code)} [${it.f}]" } + "。現在一共 ${EarLearn.all().size} 種，第二個模型 ${EarLearn.two().size} 種")
        }
        dotsOn = false; page("「${ITEMS[word]}」", if (yes) "加好了" else "這次不算", ""); lens()
        next()
    }

    /** 換下一句；沒有了就結束。中間停一下讓他看結果。 */
    private fun next() {
        holdUntil = now() + 1_700L
        lastAt = now()
        val my = run
        main.postDelayed({
            if (on && my == run) {
                val c = queue.removeFirstOrNull()
                if (c == null) finish("練習完了", "謝謝，可以了", "")
                else { EarClips.newRound(); tries.clear(); word = c; done = 0; blank = 0; good = 0; said = 0; miss.clear(); lastAt = now(); ask() }
            }
        }, 1_600L)
    }

    // 平常用的時候沒認到的那些，拿出來問
    private var fromNear = false
    private fun nears(c: android.content.Context): List<EarLearn.Pick> {
        val l = EarLearn.nearOffer(c).map { (code, f, n) -> EarLearn.Pick(code, f, null, false).also { it.times = n } }
        return l + EarLearn.waits(c).filter { w -> l.none { it.code == w.code && it.f == w.f } }
    }
    fun nearCount(): Int { val c = HelperLink.appCtx ?: return 0; return try { nears(c).size } catch (_: Throwable) { 0 } }
    fun askNear() {
        val c = HelperLink.appCtx ?: return
        if (on) return
        val l = nears(c)
        if (l.isEmpty()) return
        EarClips.newRound()
        fromNear = true; relist = null
        offer = l
        DiagLog.add("練習", "拿還沒決定的 ${l.size} 種問他")
        page("還沒決定的", "要加進去嗎？", "平常喊了沒反應、聽起來又像口令的，跟用講的練習時留下來的。")
    }

    /** 0.99.34：從「我的錄音」挑一個出來，聽完再決定要不要教。 */
    fun askClip(name: String, picks: List<EarLearn.Pick>) {
        if (on || picks.isEmpty()) return
        EarClips.newRound()
        fromNear = false; relist = null
        offer = picks
        page("我的錄音", "要加進去嗎？", name)
    }

    /** 加進去會算誰的。 */
    fun whoOf(p: EarLearn.Pick): String = p.files.firstOrNull()?.let { f -> HelperLink.appCtx?.let { EarClips.ownerOf(it, f) } } ?: EarWho.now
    private fun put(l: List<EarLearn.Pick>) {
        // 0.99.45：有錄音的，算錄音那個人的；沒有錄音的（平常喊了沒反應的），算現在選的那個人
        for ((who, x) in l.groupBy { whoOf(it) }) EarLearn.add(x.map { it.code to it.f }, who)
        HelperLink.learn()
    }

    /** 他按了「把打勾的加進去」（yes）或「這次不算」。沒打勾的就不加，錄音留著。 */
    fun answer(yes: Boolean) {
        val o = offer
        if (o.isEmpty() || on) return
        relist = null
        offer = emptyList()
        val good1 = o.filter { it.on && !it.lock }; val left = o.filter { !it.on || it.lock }
        fun names(l: List<EarLearn.Pick>) = l.joinToString("；") { "${nm(it.code)} [${if (it.code.endsWith("msgq")) "（不寫）" else it.f}]" }
        if (fromNear) { fromNear = false; EarLearn.nearClear() }
        else if (!yes) {
            val n = EarClips.dropRound()
            DiagLog.add("練習", "他說這次不算，這一輪的錄音刪掉 $n 個"); page("", if (n > 0) "這次不算" else "沒有加", if (n > 0) "沒有加任何東西。想重錄就再點一次" else ""); return
        }
        if (!yes || good1.isEmpty()) { DiagLog.add("練習", "他決定都不加：" + names(o)); page("", "都沒有加", "錄音還留著，在「我的錄音」裡。想再聽、想加，隨時可以。"); return }
        put(good1)
        DiagLog.add("練習", "加進去了：" + names(good1) + "。現在一共 ${EarLearn.all().size} 種，第二個模型 ${EarLearn.two().size} 種")
        if (left.isNotEmpty()) DiagLog.add("練習", "他沒有打勾、不加的：" + names(left))
        page("加好了", "多學了 ${good1.size} 種", "可以再點一句，或按「測試」試試看")
    }

    private fun loud(db: Int) = when { db >= -25 -> "大小聲：夠大聲（$db）"; db >= -35 -> "大小聲：有點小聲（$db）"; else -> "大小聲：很小聲（$db）" }

    private fun ask() = if (live) page("現在這樣", "安靜", "講話、拍手、開水龍頭都可以，看它怎麼分。口令不會動作。") else if (talk) { page("隨便聊，不要講口令", "三十秒", "講什麼都可以，看會不會被當成口令"); lens() } else if (test) show("請說", "隨便一句口令") else show("請說", ITEMS[word].orEmpty())

    private val tick = object : Runnable {
        override fun run() {
            if (!on) return
            val t = now()
            when {
                !HelperLink.canTeach() -> { finish("停了", "跟眼鏡斷線了", "等它連回來再按一次"); return }
                !ready && t - startAt > READY_MS -> { finish("沒有做成", "小幫手沒有開始聽", "再按一次試試"); return }
                asking && t - lastAt > ANSWER_MS -> { offer = emptyList(); finish("沒聽到回答", "這句先不加", ""); return }
                ready && live && t - lastTalk > LIVE_MS -> { finish("停了", "看滿三分鐘了", ""); return }
                ready && talk && t - lastTalk > TALK_MS -> { talkEnd(); return }
                ready && test && !talk && !live && t - lastAt > ASK_MS -> { DiagLog.add("練習", "測試結果：${ASK_MS / 1000} 秒都沒聽到有人講話"); finish("沒聽到", "沒聽到有人講話", "靠近一點、大聲一點，再按一次"); return }
                ready && !test && t - lastAt > IDLE_MS -> { finish("停了", "四十五秒沒聽到你講話", "想繼續就再按一次"); return }
            }
            if (ready && !live && t - shownAt > 8_000L) lens()      // 鏡片上那一頁快到時間了，續一下
            main.postDelayed(this, 500L)
        }
    }

    /** 他按「停止」、離開那一頁、電話來了、去 Rokid 那邊。 */
    fun stop(why: String) {
        if (!on) return
        // 中途停掉，念過的也記一筆，不要白念（12-28 10:32 念「去 Rokid 那邊」把 Rokid 助理叫醒，兩次都沒算到）
        if (!test && !talk && !asking && tries.isNotEmpty() && done < EACH) {
            val two = tries.filter { it.two != null }
            EarLearn.record(word, good, said, tries.map { it.db }.average().toInt(), around(), two.count { it.twoOk }, two.size, paired().count { got(it, "m") }, paired().count { got(it, "h") }, paired().size)
            DiagLog.add("練習", "中途停掉，念過的先記下來：「${ITEMS[word]}」 $good/$said")
        }
        finish("停了", why, "")
    }

    private fun finish(t: String, b: String, n: String) {
        if (!on) return
        on = false
        ready = false
        asking = false
        talk = false
        val was = live
        live = false
        if (was) DiagLog.add("即時收音", "結束：" + sums().replace("\n", "；"))
        queue.clear()
        main.removeCallbacks(tick)
        DiagLog.add("練習", "結束：$t，$b")
        try { end?.invoke() } catch (e: Throwable) { DiagLog.error("練習", "做完要恢復的時候出錯", e) }
        page(t, b, if (was && n.isEmpty()) sums() + seen.joinToString("") { "\n\n" + it.at + "　" + it.head + "\n→ " + it.tail } else n)
        if (!was) HelperLink.ghostPage(t, b.take(14), 0, 0, 4_000L)
        Ear2.later()
    }

    private fun show(t: String, b: String) {
        page(t, b, if (test) "講完等一秒就有結果" else "講了 $done 次，共 $EACH 次" + (if (tries.isEmpty()) "" else "\n" + heardList()))
        dotsOn = !test
        lens()
    }

    /** 不是他自己在練的時候，鏡片上面那一行前面寫名字，才知道這一輪算誰的。 */
    private fun whose() = if (test || talk || live || EarWho.now == EarWho.ME || top.length > 12) "" else EarWho.name() + "　"
    private var lastTalk = 0L
    private fun lens() { shownAt = now(); val d = dotsOn && !test && !asking; HelperLink.ghostPage(whose() + top, big, if (d) done else 0, if (d) EACH else 0, 14_000L) }

    private fun page(t: String, b: String, n: String) {
        top = t; big = b; note = n
        try { onChange?.invoke() } catch (_: Throwable) {}
    }
}
