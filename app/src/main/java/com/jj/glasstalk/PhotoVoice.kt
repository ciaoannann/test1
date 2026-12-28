package com.jj.glasstalk

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper

/**
 * 用講的帶照片。JJ 12-26 指定的那句：「我現在看到的這是什麼」。
 * 聽到整句就把剛拍的 Rokid 照片帶進通話；還沒傳到手機就等一下。照片不會自己送出，要等 JJ 再開口。
 *
 * 聽的來源是 Claude 畫面上「使用者講的話」那一欄，不另外開麥克風。
 * 一定要整句對上（前面最多多幾個字的語助詞），平常聊天提到這句、或 Claude 唸到這句被收成回音，多半都比較長，不會誤觸發。
 */
object PhotoVoice {

    private const val FRESH_MS = 180_000L      // 三分鐘內拍的才算「剛拍的」
    private const val WAIT_MS = 45_000L        // 還沒傳到手機，最多等這麼久
    private const val SHOW_MS = 15_000L
    private const val SETTLE_MS = 600L         // 句子停住這麼久才算講完

    private val main = Handler(Looper.getMainLooper())
    // 前面只接受語助詞和「請問、我問你」這類開頭。0.68.0 准前面多 6 個任意的字，JJ 說「所以要講我現在看到的這是什麼」就被當成指令了
    private val PHRASE = Regex("^(嗯|呃|啊|欸|誒|喔|哦|噢|好|那個|那|我|要問你|想問你|問你|請問|你看)*現在看到的?這?(個|些)?(東西)?是什麼(東西)?[呢啊呀啦]?$")
    private val SIMPLE = mapOf('现' to '現', '这' to '這', '个' to '個', '东' to '東', '么' to '麼', '麽' to '麼', '甚' to '什',
        '诶' to '誒', '请' to '請', '问' to '問')

    private var matchedText = ""
    private var matchedAt = 0L
    private var first = true
    private var lastGiven = ""        // 已經帶進去過的那張，不重複帶
    private var waitUntil = 0L
    private var notBefore = 0L        // 這次打開相機之後才存進來的才算

    /** 鏡片回答下面多出來的那一行提示。空的就是沒有。 */
    var note = ""
        private set

    /** 畫面要不要重排：提示有變的時候由 MirrorService 重畫字幕。 */
    var onNote: (() -> Unit)? = null

    fun matches(text: String): Boolean = PHRASE.matches(plain(text))

    private fun plain(text: String) = buildString { for (c in text) if (c.isLetterOrDigit()) append(SIMPLE[c] ?: c) }

    // 0.69.3：正在講的那一行，多半只看得到前幾個字（「我現在看」），整句是直接變成泡泡出來的。
    // 幾秒前才看到那句的開頭，接著最下面出現整句的泡泡，就一定是剛講的，不管畫面是不是剛捲過、上面有沒有同一句。
    private var lineAt = 0L
    private var spokeAt = 0L
    private val HEAD = Regex("^(嗯|呃|啊|欸|誒|喔|哦|噢|好|那個|那|要問你|想問你|問你|請問|你看)*我?現在看.*$")
    fun begins(text: String): Boolean = HEAD.matches(plain(text))

    // 0.69.1：自己看畫面，不看字幕那份對話紀錄。
    // 12-26 09:25 JJ 連說兩次那句都沒反應：字幕那邊有一條規矩，最近 20 筆裡有一模一樣的使用者句子就當成「釘在最下面的副本」不收
    //（Claude 在忙的時候真的會釘一份）。他早上說過同一句，後來再說就一直被丟掉。那條規矩對字幕是對的，不動它。
    //
    // 兩條路，哪一條先到都算：
    //  1. 正在講的那一行，字剛好是整句，停住 0.6 秒、或話講完那一行消失了。
    //  2. 畫面最下面多了一顆那句話的泡泡。用「它上面那一段是什麼」認是不是同一顆，捲動不會認錯。
    private val seen = HashMap<String, Long>()      // 看過的泡泡 → 最後一次看到的時間
    private val users = LinkedHashSet<String>()     // 看過的使用者句子，用來知道 JJ 是不是講了別的
    private var pinned = false                      // 同一句同時有兩顆＝有一顆是釘著的副本，這段時間只信第 1 條路
    private var lastFireAt = 0L
    private var lastRunAt = 0L

    /** MirrorService 每讀一次畫面叫一次。live＝JJ 正在講的那一行，blocks＝畫面上的對話，由上往下。 */
    fun heard(live: String, blocks: List<Transcript.Block>, screenChanged: Boolean, inCall: Boolean, atEnd: Boolean = false) {
        val now = System.currentTimeMillis()
        val old = first || screenChanged || now - lastRunAt > 5_000L    // 剛啟動、換了對話、離開一陣子才回來：畫面上原有的都算舊的
        first = false
        lastRunAt = now

        // 1. 正在講的那一行
        if (live.isNotBlank()) {
            spokeAt = now
            if (begins(live)) lineAt = now
            if (matches(live)) {
                if (matchedAt == 0L || live != matchedText) { matchedText = live; matchedAt = now; if (inCall) main.postDelayed(settle, SETTLE_MS) }
            } else {
                matchedAt = 0L
                otherWords()
            }
        } else if (matchedAt != 0L) {
            matchedAt = 0L
            if (inCall) { remember(blocks, now); fire("講完那一行"); return }
        }

        // 2. 畫面上的泡泡
        val at = blocks.indices.filter { blocks[it].user && matches(blocks[it].text) }
        if (at.isEmpty()) pinned = false else if (at.size > 1) pinned = true
        var fresh = false
        if (at.size == 1 && !pinned && !old && inCall) {
            val i = at[0]
            if (i >= 1 && blocks.size - i <= 3 && key(blocks, i) !in seen) fresh = true
        }
        if (!fresh && at.isNotEmpty() && inCall && now - lineAt < 8_000L) {
            val i = at.last()
            if (i >= 1 && blocks.size - i <= 3 && key(blocks, i) !in seen) fresh = true
        }
        // 0.70.0：不在口袋模式，手指可以捲對話，會捲到以前講過的那句。剛剛 10 秒內沒看到 JJ 在講話，就不是現在講的
        // 0.80.2：上一次看就停在最底，後面又多出來的一定是剛講的，不用管有沒有看到他在講話（跟「靜音」0.78.0 同一個漏洞，JJ 12-26 19:08 問到才去查）
        if (fresh && !GlassesLink.pocketOn && !atEnd && now - spokeAt > 10_000L) {
            fresh = false
            DiagLog.add("照片", "看到那句，可是剛剛沒看到你在講話，當成以前講的，不開相機")
        }
        remember(blocks, now)
        var other = false
        for (b in blocks) if (b.user && users.add(b.text) && !old && !matches(b.text)) other = true
        while (users.size > 60) users.remove(users.first())
        if (other) otherWords()
        if (fresh) fire("泡泡")
    }

    private fun key(blocks: List<Transcript.Block>, i: Int) = blocks[i - 1].text + "\u0001" + blocks[i].text

    private fun remember(blocks: List<Transcript.Block>, now: Long) {
        for (i in 1 until blocks.size) if (blocks[i].user && matches(blocks[i].text)) seen[key(blocks, i)] = now
        seen.entries.removeAll { now - it.value > 60_000L }
    }

    /** JJ 講了別的話，照片會跟著送出去，提示就收掉。 */
    private fun otherWords() { if (note.isNotEmpty() && !PhotoAttach.running && waitUntil == 0L) show("") }

    private val settle = Runnable {
        if (matchedAt != 0L && System.currentTimeMillis() - matchedAt >= SETTLE_MS) { matchedAt = 0L; fire("正在講的那一行") }
    }

    /** 0.99.19：字幕讀不到的時候，小幫手聽到這一句。 */
    fun fromHelper() { main.post { fire("小幫手聽到的") } }

    private fun fire(how: String) {
        // 同一句話兩條路都會到，差不到幾秒；八秒內只算一次
        if (System.currentTimeMillis() - lastFireAt < 8_000L) return
        lastFireAt = System.currentTimeMillis()
        val s = PhotoAttach.service ?: return
        if (PhotoAttach.running || waitUntil != 0L || GlassCamera.on) return
        DiagLog.add("照片", "聽到「我現在看到的這是什麼」（$how），口袋=" + GlassesLink.pocketOn)
        if (!RokidPhoto.allowed(s)) { DiagLog.add("照片", "還沒有讀照片的許可"); show("要先在手機允許讀照片"); return }
        if (GlassCamera.ready()) {
            // 0.69.0：直接打開 Rokid 的拍照預覽，拍好再去拿那一張
            show("")
            val asked = System.currentTimeMillis()
            GlassCamera.open { end ->
                when (end) {
                    GlassCamera.End.SHOT -> {
                        notBefore = asked - 2000L      // 存進手機的時間只到秒，放寬一點
                        waitUntil = System.currentTimeMillis() + WAIT_MS
                        look(s, true)
                    }
                    GlassCamera.End.LEFT -> DiagLog.add("照片", "沒有拍就離開，不帶照片")
                    GlassCamera.End.FAILED -> show("相機沒有打開")
                }
            }
            return
        }
        DiagLog.add("照片", "小幫手沒連上或太舊，開不了預覽，改成只拿剛拍的那張")
        notBefore = 0L
        waitUntil = System.currentTimeMillis() + WAIT_MS
        look(s, true)
    }

    private fun look(s: AccessibilityService, firstLook: Boolean) {
        val now = System.currentTimeMillis()
        val p = try { RokidPhoto.newest(s, quiet = !firstLook) } catch (t: Throwable) { DiagLog.error("照片", "找照片出錯", t); null }
        if (p != null && now - p.takenAt <= FRESH_MS && p.takenAt >= notBefore && p.name != lastGiven) {
            // 0.70.0：12-26 10:20 照片到的時候手機剛好鎖著，看不到 Claude，按不到加號，就放棄了。改成等：解鎖回到 Claude 再帶進去
            if (!claudeReady()) {
                if (!waitingClaude) {
                    waitingClaude = true
                    waitUntil = now + CLAUDE_WAIT_MS
                    DiagLog.add("照片", "照片到了，可是現在看不到 Claude（鎖住或在別的畫面），等它回來，最多 ${CLAUDE_WAIT_MS / 1000} 秒")
                    show("照片到了，解鎖手機就帶進去")
                }
                if (now < waitUntil) { main.postDelayed({ look(s, false) }, 1000L); return }
                waitingClaude = false
                waitUntil = 0L
                DiagLog.add("照片", "等不到 Claude 回來，這張不帶")
                show("照片沒帶進來")
                return
            }
            waitingClaude = false
            waitUntil = 0L
            DiagLog.add("照片", "用這張：${p.name}，進手機到現在 ${(now - p.takenAt) / 1000} 秒" + p.delayText())
            show("")
            PhotoAttach.start { ok ->
                if (ok) { lastGiven = p.name; show("照片好了，問吧") } else show("照片沒帶進來")
            }
            return
        }
        if (now >= waitUntil) {
            waitUntil = 0L
            DiagLog.add("照片", "等了 ${WAIT_MS / 1000} 秒，沒有剛拍的照片")
            show("沒有找到剛拍的照片")
            return
        }
        if (firstLook) { DiagLog.add("照片", "還沒看到剛拍的照片，等它傳過來"); show("等照片傳過來…") }
        main.postDelayed({ look(s, false) }, 1000L)
    }

    /** 現在看得到 Claude 的畫面嗎（手機鎖著、在別的 App 就看不到）。由 MirrorService 接上。 */
    var claudeReady: () -> Boolean = { true }
    private var waitingClaude = false
    private const val CLAUDE_WAIT_MS = 120_000L
    private var noteAt = 0L

    private fun show(text: String) {
        note = text
        noteAt = System.currentTimeMillis()
        main.postDelayed({ onNote?.invoke() }, SHOW_MS + 200L)
        onNote?.invoke()
    }

    /** 接在回答最後的那一行。提示留到 JJ 下次開口才收（字幕本來就會自己清掉，不用另外計時）。 */
    fun line(): String = if (note.isEmpty()) "" else "▶ $note"

    /** 不在口袋模式時用：還在等照片就一直在，其他的亮 15 秒就收（跟口袋模式字幕清掉的時間一樣）。 */
    fun freshLine(): String = if (waitUntil != 0L || System.currentTimeMillis() - noteAt < SHOW_MS) line() else ""
}
