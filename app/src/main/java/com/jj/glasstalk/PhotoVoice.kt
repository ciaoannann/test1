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
    private const val SETTLE_MS = 600L         // 句子停住這麼久才算講完

    private val main = Handler(Looper.getMainLooper())
    // 前面只接受語助詞和「請問、我問你」這類開頭。0.68.0 准前面多 6 個任意的字，JJ 說「所以要講我現在看到的這是什麼」就被當成指令了
    private val PHRASE = Regex("^(嗯|呃|啊|欸|誒|喔|哦|噢|好|那個|那|我|要問你|想問你|問你|請問|你看)*現在看到的?這?(個|些)?(東西)?是什麼(東西)?[呢啊呀啦]?$")
    private val SIMPLE = mapOf('现' to '現', '这' to '這', '个' to '個', '东' to '東', '么' to '麼', '麽' to '麼', '甚' to '什',
        '诶' to '誒', '请' to '請', '问' to '問')

    private var matchedText = ""
    private var matchedAt = 0L
    private var used = false          // 這一句已經處理過了，要等 JJ 講了別的話才會再認
    private var first = true
    private var lastGiven = ""        // 已經帶進去過的那張，不重複帶
    private var waitUntil = 0L
    private var notBefore = 0L        // 這次打開相機之後才存進來的才算

    /** 鏡片回答下面多出來的那一行提示。空的就是沒有。 */
    var note = ""
        private set

    /** 畫面要不要重排：提示有變的時候由 MirrorService 重畫字幕。 */
    var onNote: (() -> Unit)? = null

    fun matches(text: String): Boolean {
        val t = buildString {
            for (c in text) if (c.isLetterOrDigit()) append(SIMPLE[c] ?: c)
        }
        return PHRASE.matches(t)
    }

    /** MirrorService 每讀一次畫面就把「JJ 正在講或最後講的那句」交過來。 */
    fun heard(text: String, speaking: Boolean, screenChanged: Boolean, inCall: Boolean) {
        val now = System.currentTimeMillis()
        if (text.isBlank()) return
        val hit = matches(text)
        // 剛啟動、或換了對話時，畫面上本來就有的那句是舊的，不算剛講的
        val old = (first || screenChanged) && !speaking
        first = false
        if (hit && old) { used = true; matchedAt = 0L; return }
        if (!hit) {
            matchedAt = 0L
            used = false
            // JJ 開口問別的了，照片跟著送出去，提示就收掉
            if (note.isNotEmpty() && !PhotoAttach.running && waitUntil == 0L) show("")
            return
        }
        if (used || !inCall) return
        if (matchedAt == 0L || text != matchedText) { matchedText = text; matchedAt = now; main.postDelayed(settle, SETTLE_MS); return }
        if (now - matchedAt >= SETTLE_MS) fire()
    }

    private val settle = Runnable { if (!used && matchedAt != 0L && System.currentTimeMillis() - matchedAt >= SETTLE_MS) fire() }

    private fun fire() {
        used = true
        matchedAt = 0L
        val s = PhotoAttach.service ?: return
        if (PhotoAttach.running || waitUntil != 0L || GlassCamera.on) return
        DiagLog.add("照片", "聽到「我現在看到的這是什麼」，口袋=" + GlassesLink.pocketOn)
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

    private fun show(text: String) {
        note = text
        onNote?.invoke()
    }

    /** 接在回答最後的那一行。提示留到 JJ 下次開口才收（字幕本來就會自己清掉，不用另外計時）。 */
    fun line(): String = if (note.isEmpty()) "" else "▶ $note"
}
