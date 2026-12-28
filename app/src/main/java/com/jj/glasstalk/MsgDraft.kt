package com.jj.glasstalk

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * 0.89.0（12-27 14:50，JJ：「手機打開 messenger，找到某某，傳訊息 claude test 給他」）。
 *
 * Claude 在文字回覆裡單獨寫一行「Messenger 草稿 編號：名字｜內容」，GlassTalk 就打開 Messenger（主要的那個）、
 * 找到名字、點進去、把字打進打字框，然後回到 Claude 等。
 * 0.90.0（15:24 JJ：「我都看到畫面了，只差送出」）：他自己在 Claude 裡打字或用講的說「送出」，才去按傳送。
 * 只認「他自己的泡泡、而且是草稿打好之後才新長出來的」；Claude 寫的、別人寫的、以前的都不算。
 * 按之前再對一次：打字框的字一模一樣、上面的名字也對，少一樣就不按。五分鐘沒說就算了，草稿留在 Messenger 裡。
 *
 * 一個編號只做一次。只用到搜尋框、搜尋結果的名字、打字框；對話內容不留、不寫進紀錄，紀錄裡也沒有名字跟訊息的字。
 * 同名的有兩個以上就不猜，停下來請他自己點。打字框裡本來有字的話先清空再放（0.99.42，JJ 要的）。
 */
object MsgDraft {
    class Job(val id: String, val who: String, val text: String, val go: Boolean = false)

    // 0.96.2：「Messenger 送出 編號：名字｜內容」＝JJ 看過同一個人、同一段字，而且已經說了「送出」，打好就直接傳（12-27 17:52：
    // 他說對了「送出」，卻因為打字框裡有上次留下的字停住了）。畫面上這 15 分鐘內沒看過他說「送出」的泡泡，就只當草稿，照樣等他說
    private val RE = Regex("^Messenger ?(草稿|送出) ?([a-z0-9]{1,10}) ?[：:] ?([^｜|\\n]{1,30}?) ?[｜|] ?([^\\n]{1,500})$")
    fun parse(line: String): Job? = RE.find(line.trim())?.let { Job(it.groupValues[2], it.groupValues[3].trim(), it.groupValues[4].trim(), it.groupValues[1] == "送出") }

    /** 最後一次在畫面上看到他自己說「送出」的泡泡。 */
    @Volatile private var yesAt = 0L
    private var leftover = false

    private const val PKG = "com.facebook.orca"
    private const val TICK = 200L
    private val SEARCH = Regex("(搜尋|搜索|搜寻|Search|Meta ?AI)", RegexOption.IGNORE_CASE)
    private val BACK = Regex("^(返回|上一頁|返回上一頁|Back|向上瀏覽|Navigate up)$", RegexOption.IGNORE_CASE)
    private val SEND = Regex("^(傳送|发送|發送|送出|Send)$", RegexOption.IGNORE_CASE)
    // 搜尋結果裡，這些小標題以下的是陌生人、群組、訊息內容，不算
    private val OTHERS = Regex("^(更多用戶|更多用户|更多人.*|其他(用戶|用户|人).*|More people.*|群組|群组|Groups?|群組聊天|頁面|粉絲專頁|Pages?|訊息|消息|Messages?|Instagram.*|Facebook.*|頻道|Channels?)$", RegexOption.IGNORE_CASE)

    private val main = Handler(Looper.getMainLooper())
    private var svc: AccessibilityService? = null
    private var job: Job? = null
    private var step = 0
    private var stepAt = 0L
    private var t0 = 0L
    private var backs = 0
    private var wipes = 0
    private var typedAt = 0L
    private var byHand = false
    private var noted = false
    val running get() = step != 0
    private var holdUntil = 0L
    /** 正在 Messenger 裡做事（或剛做完正要回 Claude）：這幾秒 Claude 不在最前面是我們造成的。 */
    fun holding() = running || System.currentTimeMillis() < holdUntil

    private const val STAY_MS = 45_000L
    /** 打好之後正停在 Messenger 等他說送出。 */
    @Volatile var staying = false
        private set
    /** 小幫手現在聽不聽得到「送出」。由 MirrorService 填。 */
    var canStay: () -> Boolean = { false }

    /** 小幫手聽到「送出」（true）或「不要」（false）。沒有草稿在等就不理。回傳有沒有用到。 */
    fun fromHelper(s: AccessibilityService, yes: Boolean): Boolean {
        val j = ready ?: return false
        if (running || System.currentTimeMillis() - readyAt > WAIT_OK) return false
        reply(s, j, yes, "小幫手聽到的")
        return true
    }

    /** 叫 Claude 回來。由 MirrorService 填。 */
    var back: (() -> Unit)? = null

    private const val WAIT_OK = 5 * 60_000L
    private val PRE = "^(好|嗯|對|那|可以|幫我|帮我|請|请|就)*"
    private val END = "(吧|啊|啦|了|喔|哦|去|囉|喽|給他|给他|給她|给她)*$"
    private val OK = Regex(PRE + "(送出|傳送|传送|發送|发送|傳出|传出)" + END)
    private val NO = Regex(PRE + "((先)?(不要|別|别|不用)(送出|送|傳送|傳|传)?|取消)" + END)
    // 0.96.1：12-27 17:44 JJ 說了好幾次「送出」，字幕都寫成「上图」，手機就一直沒傳。
    // 草稿在等他的時候，整句就是這幾個很像的音，也算「送出」（只在等的時候才會問到這裡）
    private val LIKE = Regex(PRE + "[上送宋松鬆聳耸尚][圖图出初處处廚厨土兔除楚]" + END)
    // 「送出吧，我一直說送出誒」：開頭就是送出，後面沒有不要、沒有在問，也算
    private val OK_LONG = Regex(PRE + "(送出|傳送|传送|發送|发送)(?!.*(不|別|别|等|先|嗎|吗|沒|没|怎|什麼|什么|會|会|如果|才|就)).*$")
    private fun plain(t: String) = t.filter { it.isLetterOrDigit() }
    fun answer(t: String): Boolean? {
        val p = plain(t)
        return if (p.length > 24) null
        else if (p.length <= 12 && NO.matches(p)) false
        else if (p.length <= 12 && (OK.matches(p) || LIKE.matches(p))) true
        else if (OK_LONG.matches(p)) true else null
    }

    private val LIKE2 = Regex("^(好|en|a)*s(h)?[ao]ng(ch|c|zh|z|t)u(a|ba|la|le|o|lou)*$")
    /** 整句就是「送出」或音很像的兩個字。只有在等他說的時候才問。 */
    fun like(t: String): Boolean = answer(t) == true || (plain(t).length in 2..4 && LIKE2.matches(Ear2.sound(plain(t)).replace(" ", "").lowercase()))

    /** 兩段字差幾個字（改一個、多一個、少一個都算一個）。 */
    fun distance(a: String, b: String): Int {
        var p = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val q = IntArray(b.length + 1); q[0] = i
            for (k in 1..b.length) q[k] = minOf(p[k] + 1, q[k - 1] + 1, p[k - 1] + if (a[i - 1] == b[k - 1]) 0 else 1)
            p = q
        }
        return p[b.length]
    }

    private var ready: Job? = null
    private var stopAt = 0L
    /** 還可以「改成」的那一份：正在等「送出」的，或一分鐘內沒打成的（例如名字找不到）。 */
    fun pending(): Job? = ready ?: job?.takeIf { step == 0 && System.currentTimeMillis() - stopAt < 60_000L }
    /** 那一份不等了（他要改、或重新講「傳訊息」）。 */
    /** 現在畫面上的話都算舊的，之後多出來的「送出」「不要」才算。 */
    fun rebase(flow: List<Transcript.Block>) { if (flow.isEmpty()) return; based = true; watch.reset(flow); lastBefore = flow.lastOrNull { it.user }?.text ?: "" }
    fun drop() { ready = null; staying = false; stopAt = 0L }
    /** 他講完了、還沒去打：先讓他看傳給誰、說什麼。跟打字的時候同一個樣子。 */
    fun preview(who: String, text: String) = lens(Job("", who, text), "正在打字⋯")
    private var readyAt = 0L
    private var based = false
    private val watch = BubbleWatch { answer(it) }

    /** 每次讀完 Claude 畫面都來看一下。line＝草稿那一行還在不在畫面上、它下面有哪些他的泡泡。 */
    fun heard(s: AccessibilityService, flow: List<Transcript.Block>, below: List<String>?, atEnd: () -> Boolean) {
        if (!running && flow.any { it.user && answer(it.text) == true }) yesAt = System.currentTimeMillis()
        // 「本來有哪些話」在離開 Claude 之前就記好。鏡片一說打好了，他可能馬上就說「送出」，那時候還沒回到 Claude
        if (running && !based && step <= 5 && flow.isNotEmpty()) { based = true; watch.reset(flow); lastBefore = flow.lastOrNull { it.user }?.text ?: ""; return }
        val j = ready ?: return
        if (running) return
        if (System.currentTimeMillis() - readyAt > WAIT_OK) { ready = null; log("等了五分鐘沒有說「送出」，不等了（草稿還在 Messenger 裡）"); return }
        if (flow.isEmpty()) return
        if (!based) { based = true; watch.reset(flow); lastBefore = flow.lastOrNull { it.user }?.text ?: ""; return }
        val r = watch.next(flow)
        val said = r.fresh.mapNotNull { answer(it.text) }.lastOrNull()
            ?: if (!r.aligned) jumped(flow, below, atEnd) else null
        when (said) {
            null -> { if (r.aligned && r.fresh.isNotEmpty()) GlassesLink.showNotice(null); return }     // 他講別的了，字幕放回來；草稿還是等著
            else -> reply(s, j, said, "字幕")
        }
    }

    private fun reply(s: AccessibilityService, j: Job, yes: Boolean, how: String) {
        if (!yes) MsgTalk.refused()
        ready = null
        val here = staying
        staying = false
        if (!yes) {
            lensSay("好，不送", "傳給 ${j.who} 的還在 Messenger 裡", 4_000L)
            log("他說不要（$how），不送（草稿還在 Messenger 裡）")
            toast(s, "好，不送")
            if (here) { holdUntil = System.currentTimeMillis() + 5_000L; main.postDelayed({ if (!running) back?.invoke() }, 1_200L) }
            return
        }
        svc = s; job = j; t0 = System.currentTimeMillis(); pressed = false
        log("聽到「送出」（編號 ${j.id}，$how）：" + (if (here) "就在 Messenger，對一次再按" else "回 Messenger 對一次再按"))
        lens(j, "正在送出⋯")
        go(11)
        if (!here) OpenApp.messenger()
        main.postDelayed(tick, if (here) 100L else 500L)
    }
    private var pressed = false
    private var lastBefore = ""

    /**
     * 打字送出一句，Claude App 會把那顆泡泡推到最上面，前面的字全部不見，跟之前的畫面接不起來。
     * 這時候要嘛草稿那一行還看得到、泡泡在它下面；要嘛對話停在最底、最後一顆泡泡就是這句、而且跟草稿打好之前的最後一顆不一樣。
     * 往上捲看到以前講過的「送出」，不會停在最底，所以不算。
     */
    private fun jumped(flow: List<Transcript.Block>, below: List<String>?, atEnd: () -> Boolean): Boolean? {
        if (below != null) return below.mapNotNull { answer(it) }.lastOrNull()
        val last = flow.lastOrNull { it.user }?.text ?: return null
        if (last == lastBefore) return null
        val a = answer(last) ?: return null
        return if (atEnd()) a else null
    }

    fun start(s: AccessibilityService, j: Job) {
        if (running) return
        svc = s; job = j; ready = null; staying = false; based = false; backs = 0; wipes = 0; leftover = false; stopAt = 0L; byHand = false; noted = false; typedAt = 0L
        t0 = System.currentTimeMillis()
        log("開始：打一份草稿（編號 ${j.id}，名字 ${j.who.length} 字、內容 ${j.text.length} 字）")
        lens(j, "正在打字⋯")
        go(1)
        OpenApp.messenger()
        main.postDelayed(tick, 700L)
    }

    /** 鏡片上的樣子（JJ 看過圖）。內容太長只放前面，全文在手機上。 */
    private fun lens(j: Job, step: String, ms: Long = 0L) =
        GlassesLink.showNotice(GlassesLink.Notice("Messenger　傳給 ${j.who}", if (j.text.length > 100) j.text.take(100) + "⋯" else j.text, step), ms)
    private fun lensSay(big: String, small: String, ms: Long) = GlassesLink.showNotice(GlassesLink.Notice("", big, small), ms)

    /** 0.99.0（JJ 12-27 18:12「那畫面應該是要有一個開始輸入要講什麼之類的吧」）：說「傳訊息」之後，鏡片問一句。他一開口講別的就收掉。 */
    fun ask(since: Long, quiet: Boolean = false) {
        if (running) return
        drop()
        MsgTalk.open(since)
        if (quiet) return
        // 這一句長什麼樣，JJ 看過圖說可以之後才放上鏡片（「打開設定頁 編號：傳訊息可以問」那一行打開）
        if (!Prefs.askOk) { log("「傳訊息」的提示還沒給他看過，先不放上鏡片"); return }
        askAt = System.currentTimeMillis()
        GlassesLink.showNotice(GlassesLink.Notice("傳訊息", "用什麼傳？傳給誰？說什麼？", "例：用 Messenger 傳給小明，說我晚點到"), 15_000L)
    }
    private var askAt = 0L
    /** 字幕上出現他新講的話：問的那一句收掉，讓他看自己講的。 */
    fun spoke(line: String) {
        if (askAt == 0L) return
        if (System.currentTimeMillis() - askAt > 15_000L) { askAt = 0L; return }
        if (line.isNotBlank() && System.currentTimeMillis() - askAt > 2_500L && !running && ready == null) { askAt = 0L; GlassesLink.showNotice(null) }
    }

    private fun log(s: String) = DiagLog.add("Messenger", s)
    private fun go(n: Int) { step = n; stepAt = System.currentTimeMillis() }
    private fun here() = System.currentTimeMillis() - stepAt
    private fun took() = "（這步 ${here()} 毫秒，共 ${System.currentTimeMillis() - t0} 毫秒）"

    private val tick = object : Runnable {
        override fun run() {
            if (step == 0) return
            try { look() } catch (t: Throwable) { DiagLog.error("Messenger", "第 $step 步出錯", t); stop("出錯了，紀錄裡有寫") }
            if (step != 0) main.postDelayed(this, TICK)
        }
    }

    private fun look() {
        val s = svc ?: return stop("鏡像沒有開")
        val j = job ?: return stop("沒有草稿")
        if (here() > (if (byHand) 60_000L else if (step == 1) 12_000L else 9_000L)) return stuck(s)
        if (Build.VERSION.SDK_INT >= 33) try { s.clearCache() } catch (_: Throwable) {}
        val root = root(s)
        if (root == null) {
            if (step > 1 && here() > 3_000L) stop("Messenger 不在畫面上了，停在第 $step 步")
            return
        }
        when (step) {
            // 1. 聊天首頁。他就在清單上的話直接點他，不用搜尋；不在才按搜尋。
            // 12-27 15:09 第一次試：搜尋框寫的是「萬事問 Meta AI 或搜尋」，不認得，就按了返回，結果退出 Messenger。
            // 所以現在確定停在別的頁面（有打字框、或左上角有返回）才按返回。
            1 -> {
                if (here() < 900L + backs * 900L) return
                val talking = composer(root) != null
                if (!talking) {
                    val e = edit(root, top = true)
                    if (e != null) { log("1 已經在搜尋畫面${took()}"); go(2); return }
                    val listed = rows(root, j.who, list = true)
                    if (listed.size == 1) {
                        if (press(listed[0])) { log("1 就在聊天清單上，直接點進去${took()}"); go(4); return }
                    } else if (listed.size > 1) log("1 清單上名字一樣的有 ${listed.size} 個，改用搜尋")
                    else alike(root, j.who, true)?.let { (n, name) -> if (press(n)) { took(j, name); log("1 清單上同音的只有一個，點進去${took()}"); go(4); return } }
                    val b = first(root) { n -> !n.isEditable && label(n).let { it.length in 2..30 && SEARCH.containsMatchIn(it) } && top(n) < height(root) * 0.35 } ?: searchByPlace(root)
                    if (b != null && press(b)) { log("1 按了搜尋${took()}"); go(2); return }
                }
                if (!noted) { noted = true; note(root) }
                val inside = talking || first(root) { n -> BACK.matches(label(n)) && top(n) < height(root) * 0.15 } != null
                if (inside && backs < 3) { backs++; log("1 停在別的頁面，按返回（第 $backs 次）"); s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
            }
            // 2. 把名字打進搜尋框
            2 -> {
                if (here() < 500L) return
                val e = edit(root, top = true) ?: return
                if (type(e, j.who)) { typedAt = System.currentTimeMillis(); log("2 名字打進搜尋框${took()}"); go(3) }
            }
            // 3. 結果裡名字完全一樣的那一個
            3 -> {
                if (composer(root) != null && here() > 600L) { log("3 已經進到對話${took()}"); go(4); return }
                if (byHand || here() < 1_800L) return
                val rows = rows(root, j.who)
                if (rows.size == 1) {
                    if (press(rows[0])) { log("3 找到一個，點進去${took()}"); go(4) }
                    return
                }
                if (here() < 5_000L && rows.isEmpty()) return
                if (rows.isEmpty()) alike(root, j.who, false)?.let { (n, name) -> if (press(n)) { took(j, name); log("3 同音的只有一個，點進去${took()}"); go(4); return } }
                log("3 名字對得上的有 ${rows.size} 個，請他自己點")
                note(root)
                if (inPocket()) return stop(if (rows.isEmpty()) "找不到「${j.who}」" else "叫「${j.who}」的有 ${rows.size} 個，要拿手機點")
                byHand = true
                stepAt = System.currentTimeMillis()
                toast(s, if (rows.isEmpty()) "找不到完全一樣的名字，你點對的那個人" else "同名的有 ${rows.size} 個，你點對的那個人")
            }
            // 4. 打字框
            4 -> {
                if (here() < 700L) return
                val c = composer(root) ?: return
                val had = if (Build.VERSION.SDK_INT >= 26 && c.isShowingHintText) "" else c.text?.toString().orEmpty()
                // 0.99.42（JJ 12-28 16:35「你跳過去的時候，把它的打字框都先清空，再貼上文字哦」）：框裡有字就先清空，再把整句一次放進去。
                // 以前是不一樣就停下來（0.96.6），結果說過「不要」留下來的字會擋住下一次。
                // 「不一樣就不要傳」照舊：下一步會對，框裡的字要跟他講的一模一樣才算打好，說「送出」的時候再對一次。紀錄只寫幾個字，不寫內容
                val empty = had.isEmpty() || had.equals("Aa", true) || HINT.matches(had)
                if (!empty && wipes < 3) {
                    wipes++
                    if (plain(had) == plain(j.text)) leftover = true
                    val done = type(c, "")
                    log("4 打字框裡本來就有 ${had.length} 個字，先清空（第 $wipes 次，成功=$done）")
                    stepAt = System.currentTimeMillis()
                    return
                }
                if (wipes > 0) log("4 清空以後再看：" + (if (empty) "空的" else "還有 ${had.length} 個字，直接蓋過去"))
                if (type(c, j.text)) { log("4 內容打進去了${took()}"); go(5) }
            }
            // 5. 對一次：字在不在、名字在不在上面、有沒有傳送鈕。只看不按
            5 -> {
                if (here() < 700L) return
                val c = composer(root)
                val ok = c?.text?.toString() == j.text
                val name = first(root) { n -> top(n) < height(root) * 0.2 && label(n).contains(j.who) } != null
                val send = first(root) { n -> SEND.matches(label(n)) }
                log("5 對一次：字一樣=$ok 上面有這個名字=$name 傳送鈕=" + (send?.let { "有「${label(it)}」可按=${it.isClickable} " + place(it) } ?: "沒看到"))
                if (send == null) note(root)
                step = 0
                if (!(ok && name && send != null)) return stop("打好了，可是對不上，請你看一下手機")
                if (j.go && !leftover) log("打字框本來是空的，他可能自己傳過了：不直接傳，等他說")
                if (j.go && leftover && System.currentTimeMillis() - yesAt < 15 * 60_000L) {
                    log("他已經說過「送出」：直接去按（編號 ${j.id}）")
                    yesAt = 0L; pressed = false
                    lens(j, "正在送出⋯")
                    go(11)
                    return
                }
                toast(s, "打好了。回 Claude 說「送出」才會傳")
                lens(j, "說「送出」就傳，說「不要」就算了", 45_000L)
                ready = j; readyAt = System.currentTimeMillis()
                // 0.99.0（JJ 12-27 18:07「那你就這樣子吧」）：小幫手聽得到「送出」的話就停在 Messenger 等，不用跳來跳去。
                // 45 秒沒說就回 Claude，之後照舊看字幕等。小幫手聽不到的時候（沒連上、語音沒開）照舊馬上回去
                val stay = canStay()
                val wait = if (stay) STAY_MS else 2_500L
                staying = stay
                holdUntil = System.currentTimeMillis() + wait + 3_500L
                val mine = j.id
                main.postDelayed({ if (!running && (!stay || staying) && job?.id == mine) { staying = false; back?.invoke() } }, wait)
                if (stay) log("停在 Messenger 等「送出」（小幫手在聽）")
            }
            // 11. 說了「送出」：對得上才按，只按一次
            11 -> {
                if (here() < 900L) return
                val c = composer(root) ?: return
                val same = c.text?.toString() == j.text
                val name = first(root) { n -> top(n) < height(root) * 0.2 && label(n).contains(j.who) } != null
                if (!same || !name) {
                    if (here() < 4_000L) return
                    log("11 對不上，不按（字一樣=$same 名字對=$name）")
                    return stop("對不上，沒有送出，請你看一下")
                }
                val send = first(root) { n -> SEND.matches(label(n)) && n.isClickable } ?: return
                pressed = true
                val hit = press(send)
                log("11 按了傳送（成功=$hit）${took()}")
                if (hit) go(12) else stop("傳送鈕按不下去，沒有送出")
            }
            // 12. 打字框空了，才算真的送出去
            12 -> {
                if (here() < 400L) return
                val c = composer(root) ?: return
                val left = if (Build.VERSION.SDK_INT >= 26 && c.isShowingHintText) "" else c.text?.toString().orEmpty()
                if (left == j.text) return
                log("12 打字框空了，送出去了${took()}")
                step = 0
                holdUntil = System.currentTimeMillis() + 5_000L
                toast(s, "送出去了")
                lensSay("送出去了", "傳給 ${j.who}", 6_000L)
                main.postDelayed({ if (!running) back?.invoke() }, 1_500L)
            }
        }
    }

    private val HINT = Regex("^(訊息|消息|Message|輸入訊息.*|Type a message.*)[….]*$", RegexOption.IGNORE_CASE)

    private fun stuck(s: AccessibilityService) { log("卡在第 $step 步"); root(s)?.let { note(it) }; stop("停在第 $step 步，沒做完") }
    private fun stop(why: String) {
        step = 0; stopAt = System.currentTimeMillis(); log("停止：$why"); svc?.let { toast(it, why) }
        lensSay(why, "傳給 ${job?.who ?: ""} 的沒有送出", 8_000L)
        // 口袋模式裡停在 Messenger 沒有人看得到，回 Claude
        holdUntil = System.currentTimeMillis() + 5_000L
        main.postDelayed({ if (!running && inPocket()) back?.invoke() }, 1_500L)
    }
    /** 現在是不是口袋模式（手機拿不到）。由 MirrorService 填。 */
    var inPocket: () -> Boolean = { false }
    private fun toast(s: AccessibilityService, t: String) { try { Toast.makeText(s, t, Toast.LENGTH_LONG).show() } catch (_: Throwable) {} }

    // ───────── 看畫面 ─────────

    private fun root(s: AccessibilityService): AccessibilityNodeInfo? {
        try { s.rootInActiveWindow?.let { if (it.packageName?.toString() == PKG) return it } } catch (_: Throwable) {}
        try { for (w in s.windows) w.root?.let { if (it.packageName?.toString() == PKG) return it } } catch (_: Throwable) {}
        return null
    }

    private fun all(n: AccessibilityNodeInfo?, depth: Int, out: ArrayList<AccessibilityNodeInfo>, want: (AccessibilityNodeInfo) -> Boolean) {
        if (n == null || depth > 60 || out.size > 200) return
        if (n.isVisibleToUser && want(n)) out.add(n)
        for (i in 0 until n.childCount) all(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1, out, want)
    }
    private fun first(r: AccessibilityNodeInfo, want: (AccessibilityNodeInfo) -> Boolean) = ArrayList<AccessibilityNodeInfo>().also { all(r, 0, it, want) }.firstOrNull()

    private fun label(n: AccessibilityNodeInfo) = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
    private val box = Rect()
    private fun top(n: AccessibilityNodeInfo): Int { n.getBoundsInScreen(box); return box.top }
    private fun mid(n: AccessibilityNodeInfo): Int { n.getBoundsInScreen(box); return box.centerY() }
    private fun height(r: AccessibilityNodeInfo): Int { r.getBoundsInScreen(box); return box.bottom }
    private fun place(n: AccessibilityNodeInfo): String { n.getBoundsInScreen(box); return "@${box.top},${box.left}-${box.right}" }

    private fun edit(r: AccessibilityNodeInfo, top: Boolean) = first(r) { it.isEditable && (if (top) top(it) < height(r) * 0.3 else true) }
    /** 對話下面的打字框（鍵盤開著的時候會被頂上去，所以從 0.3 開始算）。 */
    private fun composer(r: AccessibilityNodeInfo) = first(r) { it.isEditable && top(it) >= height(r) * 0.3 }

    /** 名字完全一樣的人，一列算一個。陌生人、群組那幾段不算。 */
    private fun rows(r: AccessibilityNodeInfo, who: String, list: Boolean = false): List<AccessibilityNodeInfo> {
        // 聊天清單：上面那排圓圈（限時動態、在線上的人）也有名字，那排不算。清單的名字在大頭貼右邊，或整列是一個東西
        val h = height(r); r.getBoundsInScreen(box); val w = box.width()
        val stopAt = if (list) Int.MAX_VALUE else ArrayList<AccessibilityNodeInfo>().also { all(r, 0, it) { n -> OTHERS.matches(label(n)) && top(n) > height(r) * 0.2 } }.minOfOrNull { top(it) } ?: Int.MAX_VALUE
        val hits = ArrayList<AccessibilityNodeInfo>()
        all(r, 0, hits) { n -> !n.isEditable && mid(n) < stopAt && same(label(n), who) && (!list || inList(n, w, h)) }
        val out = ArrayList<AccessibilityNodeInfo>()
        for (h in hits) { val y = mid(h); if (out.none { kotlin.math.abs(mid(it) - y) < 90 }) out.add(h) }
        return out
    }
    /** 0.99.43：語音把名字寫成同音的別的字。音一樣、字數一樣、而且只有一個人，才算是他。 */
    private fun alike(r: AccessibilityNodeInfo, who: String, list: Boolean): Pair<AccessibilityNodeInfo, String>? {
        if (who.none { it.code in 0x3400..0x9FFF }) return null
        val sound = Ear2.sound(who)
        if (sound.isEmpty()) return null
        val h = height(r); r.getBoundsInScreen(box); val w = box.width()
        // 搜尋結果裡，陌生人跟群組那幾段不算（跟 rows 一樣）
        val stopAt = if (list) Int.MAX_VALUE else ArrayList<AccessibilityNodeInfo>().also { all(r, 0, it) { n -> OTHERS.matches(label(n)) && top(n) > h * 0.2 } }.minOfOrNull { top(it) } ?: Int.MAX_VALUE
        val hits = ArrayList<AccessibilityNodeInfo>()
        all(r, 0, hits) { n -> !n.isEditable && mid(n) < stopAt && (!list || inList(n, w, h)) && head(n).let { it.length == who.length && Ear2.sound(it) == sound } }
        val names = hits.map { head(it) }.distinct()
        return if (names.size == 1) hits[0] to names[0] else null
    }
    private fun head(n: AccessibilityNodeInfo) = label(n).split(',', '，', '、', '\n', '·')[0].trim()
    /** 名字換成 Messenger 上寫的那個，鏡片也跟著換。 */
    private fun took(j: Job, name: String) {
        val n = Job(j.id, name, j.text, j.go)
        job = n
        MsgTalk.renamed(n)
        lens(n, "正在打字⋯")
    }
    private fun inList(n: AccessibilityNodeInfo, w: Int, h: Int): Boolean {
        n.getBoundsInScreen(box)
        if (box.top < h * 0.2 || box.bottom > h * 0.94) return false
        return box.width() > w * 0.7 || (box.left > w * 0.18 && box.left < w * 0.3)
    }

    /** 認不出名稱的話，照位置找：畫面上方、幾乎跟畫面一樣寬的那一條。 */
    private fun searchByPlace(r: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val h = height(r); r.getBoundsInScreen(box); val w = box.width()
        return first(r) { n -> n.getBoundsInScreen(box); n.isClickable && box.width() > w * 0.75 && box.top > h * 0.07 && box.bottom < h * 0.2 && box.height() < h * 0.08 }
    }

    fun same(label: String, who: String): Boolean {
        val l = label.trim()
        if (l.equals(who, true)) return true
        return l.length > who.length && l.startsWith(who, true) && l[who.length] in ",，、\n·"
    }

    private fun type(n: AccessibilityNodeInfo, text: String): Boolean = try {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) })
    } catch (_: Throwable) { false }

    private fun press(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 7) {
            if (n.isClickable) return try { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
            n = n.parent; hops++
        }
        log("這個東西自己沒說可以按 " + place(node))
        return false
    }

    /** 只記結構：種類、位置、能不能按，加上認得的按鈕字。其他的字只記幾個字長，不記內容。 */
    private fun note(r: AccessibilityNodeInfo) {
        val l = ArrayList<AccessibilityNodeInfo>()
        all(r, 0, l) { it.isEditable || it.isClickable || it.isScrollable || label(it).isNotEmpty() }
        val sb = StringBuilder()
        for (n in l.take(60)) {
            val t = label(n)
            val known = (t.length <= 20 && SEARCH.containsMatchIn(t)) || BACK.matches(t) || SEND.matches(t) || OTHERS.matches(t)
            sb.append(n.className?.toString()?.substringAfterLast('.')).append(place(n))
            if (n.isClickable) sb.append("可按"); if (n.isEditable) sb.append("可打字"); if (n.isScrollable) sb.append("可捲")
            if (t.isNotEmpty()) sb.append(if (known) "「$t」" else ":${t.length}字")
            sb.append(' ')
        }
        log("畫面結構（不記內容）：" + sb.take(2_400))
    }
}
