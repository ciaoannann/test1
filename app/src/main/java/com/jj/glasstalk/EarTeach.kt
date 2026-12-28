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
    private const val EACH = 5
    private const val ASK_MS = 12_000L        // 測試：等這麼久沒聽到就說沒聽到
    private const val IDLE_MS = 45_000L       // 練習：這麼久都沒聽到就自己停
    private const val READY_MS = 9_000L
    private val WORDS = listOf("Hey Claude", "靜音", "收音", "進口袋", "送出", "我現在看到的這是什麼")
    private val NAMES = mapOf(
        "hey" to "Hey Claude", "rec" to "收音", "mute" to "靜音", "show" to "顯示鏡片", "hide" to "關掉鏡片", "pocket" to "進口袋",
        "leave" to "去 Rokid 那邊", "recon" to "錄鏡片", "recoff" to "停止錄鏡片", "msg" to "傳訊息", "msgq" to "傳訊息",
        "send" to "送出", "nosend" to "不要", "msgr" to "打開 Messenger")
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
    private var idx = 0
    private var done = 0
    private var blank = 0
    private var ready = false
    private var startAt = 0L
    private var lastAt = 0L
    private var holdUntil = 0L
    private var shownAt = 0L
    private var good = 0
    private var said = 0

    private fun now() = System.currentTimeMillis()

    /** 都在主執行緒叫。 */
    fun start(testOnly: Boolean) {
        if (on) return
        val b = begin
        on = true
        val no = if (b == null) "「Claude 鏡像」沒有開，先按「重開鏡像」" else try { b() } catch (t: Throwable) { "出錯了：" + t.javaClass.simpleName }
        if (no != null) {
            on = false
            DiagLog.add("練習", "現在不能做：$no")
            page("", "現在不能做", no)
            return
        }
        run++
        test = testOnly
        idx = 0; done = 0; blank = 0; good = 0; said = 0; ready = false
        startAt = now(); lastAt = startAt; holdUntil = 0L; shownAt = 0L
        DiagLog.add("練習", if (testOnly) "測試：開始，請小幫手聽一句" else "幫你錄：開始，${WORDS.size} 句，每句 $EACH 次")
        page("", "準備中", "等兩三秒，看到「請說」再講")
        HelperLink.earTeach()
        main.postDelayed(tick, 500L)
    }

    /** 小幫手送來的，不在主執行緒。 */
    fun heard(l: String) { main.post { hear(l) } }

    private fun hear(l: String) {
        if (!on) return
        if (l.startsWith("on load=")) { ready = true; lastAt = now(); ask(); return }
        if (l.startsWith("ERR") || l.startsWith("limit")) { finish("沒有做成", "小幫手開不了麥克風", l.take(60)); return }
        val m = LINE.matchEntire(l) ?: return
        val long = m.groupValues[1].isNotEmpty()
        val db = m.groupValues[2].toIntOrNull() ?: -99
        val code = m.groupValues[4]
        // 「傳訊息給誰、說什麼」：內容不寫進紀錄
        val sound = if (code == "msg") "（傳訊息，內容不寫）" else m.groupValues[5].trim()
        if (!ready || now() < holdUntil) { DiagLog.add("練習", "換句子的空檔聽到一段，不算（$db 分貝）"); return }
        lastAt = now()
        if (test) {
            val got = NAMES[code]
            DiagLog.add("練習", "測試結果：" + (if (long) "太長" else "認成「${got ?: "沒認出來"}」 [$sound]") + "，$db 分貝")
            when {
                long -> finish("太長了", "講短一點，再按一次", "超過四秒半，小幫手不認")
                got != null -> finish("聽到了", got, loud(db))
                sound.isEmpty() -> finish("沒聽清楚", "有聲音，聽不出字", loud(db))
                else -> finish("沒認出來", "再按一次試試", "聽成：$sound\n" + loud(db))
            }
            return
        }
        val word = WORDS[idx]
        if (long) { DiagLog.add("練習", "「$word」：太長，不算（$db 分貝）"); show("短一點，再說一次", word); return }
        val ok = code == want(idx)
        DiagLog.add("練習", "「$word」 ${done + 1}/$EACH ${if (ok) "認到" else "沒認到"} as=$code $db 分貝 [$sound]")
        // 完全聽不出字的最多重來兩次，第三次就算一次，不要一直卡在同一句
        if (sound.isEmpty() && blank < 2) { blank++; show("沒聽清楚，再說一次", word); return }
        blank = 0
        said++; if (ok) good++
        done++
        show("請說", word)
        if (done < EACH) return
        idx++; done = 0
        val my = run
        if (idx >= WORDS.size) { main.postDelayed({ if (on && my == run) finish("講完了", "謝謝，可以了", "$said 次裡面認到 $good 次。紀錄我會去看") }, 700L); holdUntil = now() + 60_000L; return }
        holdUntil = now() + 900L
        main.postDelayed({ if (on && my == run) ask() }, 900L)
    }

    private fun want(i: Int) = when (i) { 0 -> "hey"; 1 -> "mute"; 2 -> "rec"; 3 -> "pocket"; 4 -> "send"; else -> "?" }

    private fun loud(db: Int) = when { db >= -25 -> "大小聲：夠大聲（$db）"; db >= -35 -> "大小聲：有點小聲（$db）"; else -> "大小聲：很小聲（$db）" }

    private fun ask() = if (test) show("請說", "隨便一句口令") else show("請說", WORDS[idx])

    private val tick = object : Runnable {
        override fun run() {
            if (!on) return
            val t = now()
            when {
                !HelperLink.canTeach() -> { finish("停了", "跟眼鏡斷線了", "等它連回來再按一次"); return }
                !ready && t - startAt > READY_MS -> { finish("沒有做成", "小幫手沒有開始聽", "再按一次試試"); return }
                ready && test && t - lastAt > ASK_MS -> { DiagLog.add("練習", "測試結果：${ASK_MS / 1000} 秒都沒聽到有人講話"); finish("沒聽到", "沒聽到有人講話", "靠近一點、大聲一點，再按一次"); return }
                ready && !test && t - lastAt > IDLE_MS -> { finish("停了", "四十五秒沒聽到你講話", "想繼續就再按一次"); return }
            }
            if (ready && t - shownAt > 8_000L) lens()      // 鏡片上那一頁快到時間了，續一下
            main.postDelayed(this, 500L)
        }
    }

    /** 他按「停止」、離開那一頁、電話來了、去 Rokid 那邊。 */
    fun stop(why: String) { if (on) finish("停了", why, "") }

    private fun finish(t: String, b: String, n: String) {
        if (!on) return
        on = false
        ready = false
        main.removeCallbacks(tick)
        DiagLog.add("練習", "結束：$t，$b")
        try { end?.invoke() } catch (e: Throwable) { DiagLog.error("練習", "做完要恢復的時候出錯", e) }
        page(t, b, n)
        HelperLink.ghostPage(t, b.take(14), 0, 0, 4_000L)
    }

    private fun show(t: String, b: String) {
        page(t, b, if (test) "講完等一秒就有結果" else "第 ${idx + 1} 句，共 ${WORDS.size} 句。講了 $done 次，共 $EACH 次")
        lens()
    }

    private fun lens() { shownAt = now(); HelperLink.ghostPage(top, big, if (test) 0 else done, if (test) 0 else EACH, 14_000L) }

    private fun page(t: String, b: String, n: String) {
        top = t; big = b; note = n
        try { onChange?.invoke() } catch (_: Throwable) {}
    }
}
