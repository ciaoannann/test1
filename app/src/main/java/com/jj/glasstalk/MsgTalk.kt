package com.jj.glasstalk

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * 0.99.43（JJ 12-28 16:44「傳訊息之後，畫面又回到你這裡，然後我要跟你講用什麼程式傳，然後傳給誰，傳什麼內容，這樣子。那我想在輸入的時候，
 * 我是看得到字的吧？」16:45「先把 Messenger 做起來吧」）：他講完，GlassTalk 自己看字幕上他的話就去打，不用等 Claude 寫那一行。
 * 以前要語音那邊把話交過去、再寫一行，16:30 那次漏了，隔了五十秒、等他問「你傳了嗎」才開始。
 *
 * 只有這兩種時候才看：說了「傳訊息」；或一句話自己就講得很清楚（「用 Messenger 傳給誰，說什麼」）。平常聊天提到不會動。
 * 還是一樣：一個字都不改（只有簡體轉繁體）、鏡片給他看名字跟內容、說「送出」才送。名字跟內容都不寫進紀錄。
 */
object MsgTalk {
    private const val PAUSE_MS = 2_000L        // 停這麼久才去打
    private const val ASK_MS = 3_000L          // 少一樣，停這麼久就在鏡片上問
    private const val WINDOW_MS = 40_000L

    /** 去打字。回傳 false＝現在不能做。由 MirrorService 填。 */
    var go: (MsgDraft.Job) -> Boolean = { false }

    private val main = Handler(Looper.getMainLooper())
    private val watch = BubbleWatch { null }
    private val hear = MsgHear()
    private var first = true
    private var lastRun = 0L
    private var lastFlow: List<Transcript.Block> = emptyList()
    private var openAt = 0L
    private var touched = 0L
    private var liveAt = 0L
    private var liveText = ""
    private var showing = false
    private var asked = ""
    private var slots: MsgSlots? = null
    private var old: MsgDraft.Job? = null        // 「改成」：本來那一份

    /** 上一份自己打的，十分鐘內 Claude 又寫同一份就不重打。 */
    private var done: MsgDraft.Job? = null
    private var doneAt = 0L

    private fun log(s: String) = DiagLog.add("傳訊息", s)
    private fun now() = System.currentTimeMillis()

    private var loading = false
    private fun load(ctx: Context) {
        if (Hant.ready() || loading) return
        loading = true
        Thread { try { Hant.load(ctx.assets.open("hant.txt")) } catch (t: Throwable) { DiagLog.error("傳訊息", "簡體轉繁體的詞表載不起來", t) } }.start()
    }

    /** 他正在講的那一行。講的時候把我們的提示收掉，讓他看自己講的字。 */
    fun live(line: String) {
        if (line.isBlank()) { liveText = ""; return }
        if (line == liveText) return
        liveText = line
        liveAt = now()
        if (openAt != 0L && showing) { showing = false; GlassesLink.showNotice(null) }
    }

    /** 說了「傳訊息」。since＝什麼時候聽到的。 */
    fun open(since: Long) { hear.open(since, false); begin("說了「傳訊息」", null) }

    private fun begin(why: String, from: MsgDraft.Job?) {
        old = from
        openAt = now(); touched = openAt; asked = ""; slots = null; showing = false
        log("開始聽他講傳給誰、說什麼（$why）")
        look()
        main.removeCallbacks(tick)
        main.postDelayed(tick, 300L)
    }

    private fun close(why: String) {
        if (openAt == 0L) return
        openAt = 0L; old = null; slots = null
        hear.close()
        main.removeCallbacks(tick)
        if (showing) { showing = false; GlassesLink.showNotice(null) }
        log("不聽了：$why")
    }

    /** 每次讀完 Claude 畫面都來看一下。 */
    fun heard(ctx: Context, flow: List<Transcript.Block>, pocket: Boolean, inCall: Boolean, atEnd: () -> Boolean) {
        if (inCall) load(ctx)
        val t = now()
        val gap = t - lastRun
        lastRun = t
        lastFlow = flow
        val r = if (first) { watch.reset(flow); first = false; BubbleWatch.Result(true, emptyList()) } else watch.next(flow, pocket)
        val open = openAt != 0L
        if (!hear.feed(t, r.aligned, r.fresh.map { it.text }, flow.filter { it.user }.map { it.text }, open && !r.aligned && atEnd())) return
        val c = hear.changed ?: return
        if (open) { look(); return }
        if (!inCall || !Hant.ready() || MsgDraft.running || !r.aligned || gap > 15_000L || !(pocket || t - liveAt < 20_000L || atEnd())) return
        val was = MsgDraft.pending()
        if (was != null && MsgSlots.isEdit(c.text)) { hear.openAt(c); MsgDraft.drop(); begin("說了「改成」", was); return }
        val s = MsgSlots.read(listOf(c.text))
        if (s.named && s.who != null) { hear.openAt(c); MsgDraft.drop(); begin("一句話裡就講了傳給誰", null) }
    }

    /** 停在 Messenger 等「送出」的時候，小幫手聽到「改成⋯」：回 Claude 看他講了什麼。 */
    fun edit() {
        val was = MsgDraft.pending() ?: return
        MsgDraft.drop()
        hear.open(now(), true)
        begin("說了「改成」（小幫手聽到的）", was)
        MsgDraft.back?.invoke()
    }

    private fun look() {
        val all = hear.items()
        val last = all.lastOrNull()
        if (last != null) {
            if (MsgDraft.answer(last) == false) { close("他說不要"); done = null; GlassesLink.showNotice(GlassesLink.Notice("", "好，不送", ""), 4_000L); return }
            val c = LensVoice.parse(last)
            if (c == LensVoice.Cmd.MUTE || c == LensVoice.Cmd.LEAVE || c == LensVoice.Cmd.TRAIN || c == LensVoice.Cmd.NEW_CHAT || c == LensVoice.Cmd.BACK_CHAT || c == LensVoice.Cmd.GPT || c == LensVoice.Cmd.MUSE) { close("他說了別的口令（$c）"); return }
        }
        val items = all.filter { MsgDraft.answer(it) == null && (MsgSlots.isStart(it) || LensVoice.parse(it) == null) }
        val s = MsgSlots.read(items, old?.who, old?.text)
        slots = s
        touched = now()
        if (items.isEmpty()) return
        log("收到 ${items.size} 段：傳給誰=${s.who != null} 內容=${s.text?.length ?: 0} 字" + (s.app?.let { " 用 $it" } ?: ""))
        if (s.app != null && !s.app.startsWith("mes") && !s.app.startsWith("mas")) {
            close("要用 ${s.app} 傳，還不會")
            GlassesLink.showNotice(GlassesLink.Notice("傳訊息", "現在只會用 Messenger 傳", ""), 6_000L)
            return
        }
        asked = ""
        if (full(s)) { showing = true; MsgDraft.preview(s.who, s.text) }
    }

    private fun full(s: MsgSlots) = s.full() && (old == null || s.who != old?.who || s.text != old?.text)

    private val tick = object : Runnable {
        override fun run() {
            if (openAt == 0L) return
            try { step() } catch (t: Throwable) { DiagLog.error("傳訊息", "出錯", t); close("出錯了") }
            if (openAt != 0L) main.postDelayed(this, 300L)
        }
    }

    private fun step() {
        if (GlassesLink.parked) { close("去 Rokid 那邊了"); return }
        if (GlassesLink.callShowing()) { close("電話來了"); return }
        val idle = now() - maxOf(touched, liveAt)
        val s = slots
        if (s != null && full(s) && idle >= PAUSE_MS) { fire(s); return }
        if (idle > WINDOW_MS) { close("四十秒沒有再講"); return }
        if (idle < ASK_MS) return
        val want = if (old != null) "改成什麼？" else if (s == null) "" else if (s.who != null && s.text == null) "說什麼？" else if (s.who == null && (s.text != null || s.app != null)) "傳給誰？" else ""
        if (want.isEmpty() || want == asked) return
        asked = want
        showing = true
        log("少一樣，鏡片問「$want」")
        val who = s?.who ?: old?.who
        GlassesLink.showNotice(GlassesLink.Notice(if (who != null) "Messenger　傳給 $who" else "傳訊息", want, if (who == null) s?.text?.take(40).orEmpty() else ""), 15_000L)
    }

    private fun fire(s: MsgSlots) {
        val j = MsgDraft.Job("g" + (now() / 1000 % 1_000_000), s.who, s.text)
        val took = now() - touched
        showing = false          // 提示交給 MsgDraft
        close("講完了，去打（停了 $took 毫秒）")
        if (go(j)) { done = j; doneAt = now(); MsgDraft.rebase(lastFlow) }
        else { log("現在不能打：手機在忙"); GlassesLink.showNotice(GlassesLink.Notice("Messenger　傳給 ${s.who}", "手機在忙，沒有打", "再說一次「傳訊息」"), 8_000L) }
    }

    /** 找到的名字跟他講的字不一樣（同音）：記住換成哪一個。 */
    fun renamed(j: MsgDraft.Job) { if (done?.id == j.id) done = j }
    /** 他說不要：之後同一份可以再打。 */
    fun refused() { done = null }

    /** Claude 寫的這一份，是不是剛剛已經自己打過了。 */
    fun did(j: MsgDraft.Job): Boolean {
        val d = done ?: return false
        if (now() - doneAt > 600_000L) return false
        val p = { t: String -> t.filter { it.isLetterOrDigit() } }
        return (d.who.equals(j.who, true) || Ear2.sound(d.who) == Ear2.sound(j.who)) && MsgDraft.distance(p(d.text), p(j.text)) <= 2
    }
}
