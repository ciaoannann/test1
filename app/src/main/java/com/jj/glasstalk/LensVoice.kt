package com.jj.glasstalk

/**
 * 不在口袋模式時，用講的把 Claude 的字幕叫到鏡片上。JJ 12-26 10:16 要的：
 * 說「顯示鏡片」就顯示，說「關掉鏡片」就回到平常的空白。口袋模式本來就有字幕，這兩句在那裡不做事。
 *
 * 聽的來源跟 PhotoVoice 一樣，是 Claude 畫面上「使用者講的話」，不另外開麥克風。一定要整句對上才算。
 * 通話結束自動關回去，下次還是從空白開始。
 */
object LensVoice {

    var showing = false
        private set
    var onChange: (() -> Unit)? = null

    private val MAP = mapOf('显' to '顯', '镜' to '鏡', '关' to '關', '闭' to '閉', '画' to '畫', '开' to '開', '启' to '啟', '帮' to '幫',
        '请' to '請', '进' to '進', '净' to '淨', '静' to '靜', '经' to '經', '隐' to '隱', '烦' to '煩', '诶' to '誒', '个' to '個', '来' to '來')
    private const val PRE = "^(嗯|呃|啊|欸|誒|喔|哦|噢|好|那個|那|我要|幫我|請|麻煩|你)*"
    // 語音常把「鏡片」聽成同音的字，一起收
    private const val WHAT = "(鏡片|進片|竟片|淨片|靜片|經片|景片|鏡面|字幕)(的)?(畫面|字幕)?"
    private const val END = "(吧|啊|啦|了|好了|出來)*$"
    private val ON = Regex(PRE + "(顯示|打開|開啟)(一下)?" + WHAT + END)
    private val OFF = Regex(PRE + "(關掉|關閉|關|收掉|收起|收起來|隱藏)(一下)?" + WHAT + END)
    private val HEAD = Regex(PRE + "(顯示|打開|開啟|關|收|隱藏).*$")

    private fun plain(t: String) = buildString { for (c in t) if (c.isLetterOrDigit()) append(MAP[c] ?: c) }

    /** true＝顯示，false＝關掉，null＝不是這兩句。 */
    fun parse(text: String): Boolean? {
        val t = plain(text)
        if (t.length > 20) return null
        return if (ON.matches(t)) true else if (OFF.matches(t)) false else null
    }

    private val seen = HashMap<String, Long>()
    private var first = true
    private var lastRunAt = 0L
    private var spokeAt = 0L          // 最後一次看到「正在講的那一行」
    private var headAt = 0L           // 那一行開頭像這兩句
    private var pending: Boolean? = null
    private var callGoneAt = 0L

    fun heard(live: String, blocks: List<Transcript.Block>, screenChanged: Boolean, inCall: Boolean, pocket: Boolean) {
        val now = System.currentTimeMillis()
        val old = first || screenChanged || now - lastRunAt > 5_000L
        first = false
        lastRunAt = now
        if (inCall) callGoneAt = 0L
        else {
            if (callGoneAt == 0L) callGoneAt = now
            if (showing && now - callGoneAt > 8_000L) set(false, "通話結束", pocket)
        }
        if (live.isNotBlank()) {
            spokeAt = now
            if (HEAD.matches(plain(live))) headAt = now
            pending = parse(live)
        } else pending?.let { c ->
            pending = null
            if (inCall) { remember(blocks, now); set(c, "講完那一行", pocket); return }
        }
        // 最下面多出來的那顆泡泡。手指往回捲也會看到以前講過的，所以剛剛要真的看到 JJ 在講話才算
        val i = blocks.indices.lastOrNull { blocks[it].user && parse(blocks[it].text) != null } ?: -1
        val fresh = i >= 0 && inCall && blocks.size - i <= 3 && key(blocks, i) !in seen &&
            (now - headAt < 8_000L || (!old && now - spokeAt < 10_000L))
        remember(blocks, now)
        if (fresh) set(parse(blocks[i].text) == true, "泡泡", pocket)
    }

    private fun key(b: List<Transcript.Block>, i: Int) = (if (i > 0) b[i - 1].text else "") + "\u0001" + b[i].text

    private fun remember(b: List<Transcript.Block>, now: Long) {
        for (i in b.indices) if (b[i].user && parse(b[i].text) != null) seen[key(b, i)] = now
        seen.entries.removeAll { now - it.value > 60_000L }
    }

    private fun set(on: Boolean, how: String, pocket: Boolean) {
        if (pocket && on) { DiagLog.add("鏡像", "聽到「顯示鏡片」（$how）：口袋模式本來就有字幕，不用動"); return }
        if (on == showing) return
        showing = on
        DiagLog.add("鏡像", if (on) "聽到「顯示鏡片」（$how）：不在口袋模式也顯示字幕" else "字幕收掉（$how）：不在口袋模式回到空白")
        onChange?.invoke()
    }
}
