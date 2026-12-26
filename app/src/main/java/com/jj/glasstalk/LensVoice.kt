package com.jj.glasstalk

/**
 * 不在口袋模式時，用講的把 Claude 的字幕叫到鏡片上。JJ 12-26 10:16 要的：
 * 說「顯示鏡片」就顯示，說「關掉鏡片」就回到平常的空白。口袋模式本來就有字幕，這兩句在那裡不做事。
 *
 * 0.71.0 再加一句，JJ 12-26 10:30 定的：「去 Rokid 那邊」＝連點三下的「退出」（鏡片還給 Rokid、Claude 的麥克風關掉）。
 * 回來：這邊的麥克風關了聽不到，由眼鏡上的小幫手聽「回 Claude」（0.73.0，見 HelperLink.ear），或連點三下。語音辨識幾乎每次都把 Rokid 寫成 Rocket、Rocky、Loki，所以長得像的都認。
 *
 * 聽的來源跟 PhotoVoice 一樣，是 Claude 畫面上「使用者講的話」，不另外開麥克風。一定要整句對上才算。
 * 通話結束自動關回去，下次還是從空白開始。
 */
object LensVoice {

    var showing = false
        private set
    var onChange: (() -> Unit)? = null
    var onLeave: (() -> Unit)? = null
    /** 0.75.0：說「靜音」，只關 Claude 的麥克風，鏡片留在這邊（JJ 12-26 12:20）。開回來由小幫手聽「收音」。 */
    var onMute: (() -> Unit)? = null

    enum class Cmd { SHOW, HIDE, LEAVE, MUTE }

    private val MAP = mapOf('显' to '顯', '镜' to '鏡', '关' to '關', '闭' to '閉', '画' to '畫', '开' to '開', '启' to '啟', '帮' to '幫',
        '请' to '請', '进' to '進', '净' to '淨', '静' to '靜', '经' to '經', '隐' to '隱', '烦' to '煩', '诶' to '誒', '个' to '個', '来' to '來',
        '边' to '邊', '换' to '換', '带' to '帶', '乐' to '樂', '罗' to '羅', '这' to '這', '变' to '變', '麦' to '麥', '风' to '風', '别' to '別', '听' to '聽')
    private const val PRE = "^(嗯|呃|啊|欸|誒|喔|哦|噢|好|那個|那|我要|我想|幫我|帶我|請|麻煩|你)*"
    // 語音常把「鏡片」聽成同音的字，一起收
    private const val WHAT = "(鏡片|晶片|進片|竟片|淨片|靜片|經片|景片|鏡面|字幕)(的)?(畫面|字幕)?"
    private const val END = "(吧|啊|啦|了|好了|出來)*$"
    private val ON = Regex(PRE + "(顯示|打開|開啟)(一下)?" + WHAT + END)
    private val OFF = Regex(PRE + "(關掉|關閉|關|收掉|收起|收起來|隱藏)(一下)?" + WHAT + END)
    private const val ROKID = "([rl]o{1,2}c?k{1,2}[a-z]{0,4}|洛基|洛奇|洛克|落基|羅奇|羅基|樂奇|若琪)"
    private val LEAVE = Regex(PRE + "(去|取|趣|到|回|回到|切到|切回|切回到|切換到|退到|退回|退回到|換到)" + ROKID +
        "(的)?(那邊|那里|那裡|那裏|那兒|哪邊|那遍|那變|這邊|畫面)?(去)?" + END)
    private val MUTE = Regex(PRE + "(先)?(靜音|禁音|淨音|竟音|敬音|關(掉|閉)?(一下)?麥克風|(把)?麥克風(先)?(關掉|關閉|關起來|關上|關)|(不要|不用|停止|別|暫停)收音)(一下)?" + END)
    private val HEAD = Regex(PRE + "(顯示|打開|開啟|關|收|隱藏|去|取|趣|到|回|切|退|換|先|靜|禁|淨|竟|敬|把|麥|不要|不用|停|別|暫).*$")

    private fun plain(t: String) = buildString { for (c in t.lowercase()) if (c.isLetterOrDigit()) append(MAP[c] ?: c) }

    // 「静音，我看一下，」這種：先說靜音、停一下、再接別的。只有「靜音」後面真的有停頓才算
    private val MUTE_FIRST = Regex("^[\\s，,。]*(嗯|好|那)?[\\s，,。]*(静音|靜音)[，,。.！!]")

    /** 是哪一句；都不是就 null。 */
    fun parse(text: String): Cmd? {
        val t = plain(text)
        if (t.length in 3..10 && MUTE_FIRST.containsMatchIn(text) && !t.contains("收音")) return Cmd.MUTE
        if (t.length > 24) return null
        return if (ON.matches(t)) Cmd.SHOW else if (OFF.matches(t)) Cmd.HIDE else if (LEAVE.matches(t)) Cmd.LEAVE else if (MUTE.matches(t)) Cmd.MUTE else null
    }

    private val seen = HashMap<String, Long>()
    private var first = true
    private var lastRunAt = 0L
    private var spokeAt = 0L          // 最後一次看到「正在講的那一行」
    private var headAt = 0L           // 那一行開頭像這兩句
    private var otherAt = 0L          // 那一行講的是別的話
    private var pending: Cmd? = null
    private var callGoneAt = 0L

    // 0.76.0：短的口令（像「靜音」兩個字）常常看不到「正在講的那一行」，泡泡就直接出來了，
    // 原本的規矩（要剛剛看到 JJ 在講話、而且沒講別的）就把它當成以前講過的，不理。12-26 13:05 到 13:07 JJ 連說好幾次靜音都沒關。
    // 所以多聽一條：對話紀錄在最後面接上了使用者新的一句。同一句只做一次：正在講的那一行做過了，它的泡泡就不再做。
    private val lineDone = HashMap<Cmd, Long>()
    private val bubbleDone = HashMap<Cmd, Long>()

    fun added(text: String, inCall: Boolean, pocket: Boolean) {
        val c = parse(text) ?: return
        val now = System.currentTimeMillis()
        if (!inCall) return
        // 不在口袋模式，手指捲對話也會接上以前講過的，所以還是要最近有看到他在講話
        if (!pocket && now - spokeAt > 20_000L) { DiagLog.add("鏡像", "看到口令，可是最近沒看到你在講話，當成以前講的"); return }
        bubble(c, "對話紀錄", pocket)
    }

    private fun bubble(c: Cmd, how: String, pocket: Boolean) {
        val now = System.currentTimeMillis()
        if (now - (bubbleDone[c] ?: 0L) < 800L) return              // 同一顆泡泡，兩條路在同一次讀畫面都看到
        bubbleDone[c] = now
        if (now - (lineDone.remove(c) ?: 0L) < 15_000L) return       // 這句剛剛已經做過了
        act(c, how, pocket)
    }

    fun heard(live: String, blocks: List<Transcript.Block>, screenChanged: Boolean, inCall: Boolean, pocket: Boolean) {
        val now = System.currentTimeMillis()
        val old = first || screenChanged || now - lastRunAt > 5_000L
        first = false
        lastRunAt = now
        if (inCall) callGoneAt = 0L
        else {
            if (callGoneAt == 0L) callGoneAt = now
            if (showing && now - callGoneAt > 8_000L) act(Cmd.HIDE, "通話結束", pocket)
        }
        if (live.isNotBlank()) {
            spokeAt = now
            val t = plain(live)
            if (HEAD.matches(t)) headAt = now else if (t.length >= 6) otherAt = now
            pending = parse(live)
        } else pending?.let { c ->
            pending = null
            if (inCall) { remember(blocks, now); lineDone[c] = now; act(c, "講完那一行", pocket); return }
        }
        // 最下面多出來的那顆泡泡。手指往回捲也會看到以前講過的，所以剛剛要真的看到 JJ 在講話才算；
        // 而且他剛剛講的不能是別的話（Claude 在忙的時候，畫面最下面會一直釘著他前一句的副本，不能又做一次）
        val i = blocks.indices.lastOrNull { blocks[it].user && parse(blocks[it].text) != null } ?: -1
        val fresh = i >= 0 && inCall && blocks.size - i <= 3 && key(blocks, i) !in seen &&
            (now - headAt < 8_000L || (!old && now - spokeAt < 10_000L && now - otherAt > 10_000L))
        remember(blocks, now)
        if (fresh) parse(blocks[i].text)?.let { bubble(it, "泡泡", pocket) }
    }

    private fun key(b: List<Transcript.Block>, i: Int) = (if (i > 0) b[i - 1].text else "") + "\u0001" + b[i].text

    private fun remember(b: List<Transcript.Block>, now: Long) {
        for (i in b.indices) if (b[i].user && parse(b[i].text) != null) seen[key(b, i)] = now
        seen.entries.removeAll { now - it.value > 60_000L }
    }

    private var leftAt = 0L
    private var muteAt = 0L

    private fun act(c: Cmd, how: String, pocket: Boolean) {
        when (c) {
            Cmd.LEAVE -> {
                val now = System.currentTimeMillis()
                if (now - leftAt < 1_500L) return
                leftAt = now
                DiagLog.add("鏡像", "聽到「去 Rokid 那邊」（$how）")
                onLeave?.invoke()
            }
            Cmd.MUTE -> {
                val now = System.currentTimeMillis()
                if (now - muteAt < 1_500L) return
                muteAt = now
                DiagLog.add("麥克風", "聽到「靜音」（$how）")
                onMute?.invoke()
            }
            Cmd.SHOW -> {
                if (pocket) { DiagLog.add("鏡像", "聽到「顯示鏡片」（$how）：口袋模式本來就有字幕，不用動"); return }
                if (showing) return
                showing = true
                DiagLog.add("鏡像", "聽到「顯示鏡片」（$how）：不在口袋模式也顯示字幕")
                onChange?.invoke()
            }
            Cmd.HIDE -> {
                if (!showing) return
                showing = false
                DiagLog.add("鏡像", "字幕收掉（$how）：不在口袋模式回到空白")
                onChange?.invoke()
            }
        }
    }
}
