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

    /** 0.98.0：這通語音裡他說了「關掉鏡片」。語音結束就歸零。 */
    var hidden = false
        private set
    var showing = false
        private set
    var onChange: (() -> Unit)? = null
    var onLeave: (() -> Unit)? = null
    /** 0.75.0：說「靜音」，只關 Claude 的麥克風，鏡片留在這邊（JJ 12-26 12:20）。開回來由小幫手聽「收音」。 */
    var onMute: (() -> Unit)? = null

    /** 0.77.0：說「口袋模式」「進口袋」就進口袋模式（JJ 12-26 16:25）。沒碰手機卻被「長按解除」的時候，也是說一句就回得去。 */
    var onPocket: (() -> Unit)? = null
    /** 0.99.15：聽到「Hey Claude」，已經在口袋模式也會叫（鏡片跳小幽靈用）。 */
    var onHey: (() -> Unit)? = null

    enum class Cmd { SHOW, HIDE, LEAVE, MUTE, POCKET, PAIR, MESSENGER, REC_ON, REC_OFF, HEY, MSG_ASK, TRAIN, NEW_CHAT, BACK_CHAT, GPT, MUSE }

    /** 0.99.20：說「練習口令」「練習收音」，見 EarTeach.startVoice。null＝全部。 */
    var onTrain: ((String?) -> Unit)? = null
    /** 0.99.53：true＝回上一個，false＝開新的 */
    var onChat: ((Boolean) -> Unit)? = null
    var onGpt: (() -> Unit)? = null
    var onMuse: (() -> Unit)? = null
    private var cmdText = ""      // 剛認到的那一句原本的字，「練習…」要看後面是哪一句

    /** 0.99.0：只說「傳訊息」，見 MsgDraft.ask。 */
    var onAsk: (() -> Unit)? = null

    /** 0.93.0：說「錄鏡片」「停止錄鏡片」，見 LensRec。 */
    var onRec: ((Boolean) -> Unit)? = null

    /** 0.88.5：說「打開 Messenger」「叫 Messenger」，見 OpenApp。 */
    var onMessenger: (() -> Unit)? = null

    /** 0.86.3：說「配對眼鏡」，眼鏡自己打開配對碼那一頁、手機自己拿碼配（12-27 JJ 用手配了一個早上）。 */
    var onPair: (() -> Unit)? = null

    private val MAP = mapOf('显' to '顯', '镜' to '鏡', '关' to '關', '闭' to '閉', '画' to '畫', '开' to '開', '启' to '啟', '帮' to '幫',
        '请' to '請', '进' to '進', '净' to '淨', '静' to '靜', '经' to '經', '隐' to '隱', '烦' to '煩', '诶' to '誒', '个' to '個', '来' to '來',
        '边' to '邊', '换' to '換', '带' to '帶', '乐' to '樂', '罗' to '羅', '这' to '這', '变' to '變', '麦' to '麥', '风' to '風', '别' to '別', '听' to '聽', '试' to '試', '对' to '對', '连' to '連', '吗' to '嗎', '录' to '錄', '劳' to '勞', '结' to '結', '制' to '製', '练' to '練', '习' to '習')
    private const val PRE = "^(嗯|呃|啊|欸|誒|喔|哦|噢|好|那個|那|我要|我想|幫我|帶我|請|麻煩|你)*"
    // 語音常把「鏡片」聽成同音的字，一起收
    private const val WHAT = "(鏡片|晶片|進片|竟片|淨片|靜片|經片|景片|鏡面|字幕)(的)?(畫面|字幕)?"
    // 0.77.0：句尾的語助詞收齊。12-26 16:55 JJ 說「靜音嘍」，多一個「嘍」就沒認出來
    private const val END = "(吧|啊|啦|了|好了|出來|喽|嘍|囉|罗|咯|啰|喔|哦|噢|呀|耶|欸|誒|嘛|呢|哈|唷|喲|哟|嘿|咧|嘞|好嗎|好不好)*$"
    private val ON = Regex(PRE + "(顯示|打開|開啟)(一下)?" + WHAT + END)
    private val OFF = Regex(PRE + "(關掉|關閉|關|收掉|收起|收起來|隱藏)(一下)?" + WHAT + END)
    private const val ROKID = "([rl]o{1,2}c?k{1,2}[a-z]{0,4}|洛基|洛奇|洛克|落基|羅奇|羅基|樂奇|樂平|若琪)"
    private val LEAVE = Regex(PRE + "(去|取|趣|到|回|回到|切到|切回|切回到|切換到|退到|退回|退回到|換到)" + ROKID +
        "(的)?(那邊|那里|那裡|那裏|那兒|哪邊|那遍|那變|這邊|畫面)?(去)?" + END)
    // 0.86.1：12-27 10:49 JJ 說「去 Rokid 那邊」兩次都自己跳回來。句子裡的「Rokid」先把它的助理叫醒，我們馬上把 Claude 的麥克風關掉，
    // 後半句就被切掉了，字幕上只剩「去 Rocket 那」「去 Loki 的那」，認不出來。只有助理剛被叫醒的那十秒，切掉一半的也算。
    var cutOk: () -> Boolean = { false }
    private val LEAVE_CUT = Regex(PRE + "(去|取|趣|到|回到|切到|切換到|退到|退回|換到)" + ROKID + "(的)?(那|那個)?" + END)
    private val MUTE = Regex(PRE + "(先)?(靜音|禁音|淨音|竟音|敬音|關(掉|閉)?(一下)?麥克風|(把)?麥克風(先)?(關掉|關閉|關起來|關上|關)|(不要|不用|停止|別|暫停)收音)(一下)?" + END)
    private const val KD = "(口袋|口代|口帶|扣袋|扣帶)"
    private val POCKET = Regex(PRE + "((進入|進到|進去|進|打開|開啟|開|切到|切回|切換到|換到|換成|回到|回|用)(一下)?" + KD + "([模魔摸膜][式是試事])?|" + KD + "[模魔摸膜][式是試事])(裡面|裡|里面|里)?" + END)
    private val PAIR = Regex(PRE + "((重新|再)?配對(一下)?(我的)?眼(鏡|睛)|眼(鏡|睛)(重新)?配對)(一下)?" + END)
    private val MSGR = Regex(PRE + "(幫我)?(打開|開啟|開|叫出來|叫出|叫)(一下|個|一個)?(臉書的?|fb)?(messenger|messager|massenger|mesenger|messengers)" + END)
    // 0.97.0（JJ 12-27 18:02「為什麼 Hey Claude 沒有用啊？」）：手機停在 Claude、不在口袋模式的時候，小幫手沒在聽，要看字幕認。
    // 一定要整句乾淨、只有這兩個字（12-26 21:17 JJ 決定的），前後多了別的字都不算
    private val ASK = Regex(PRE + "(傳|传|發|发)(一?個|则|則)?(訊息|讯息|信息|訊|讯|簡訊|messenger)" + END)
    private val HEY = Regex("^(hey|hi|嘿|嗨|黑|嗐)(claude|cloud|clout|cloude|clode|clawd|克勞德|克勞|克拉|克羅德|靠)$")
    // 0.99.16：Claude 常把「Hey Claude」寫成「可以 cloud」（12-27 21:04 JJ 連三次都是）。中間、前後有別的字或逗號的不算
    private val HEY2 = Regex("^\\s*可以 ?(cloud|claude|clout|clode)[\\s，,。.！!]*$", RegexOption.IGNORE_CASE)
    private val REC_ON = Regex(PRE + "(開始|來)?錄(一下|製)?" + WHAT + END)
    private val REC_OFF = Regex(PRE + "(先)?(停止|停|結束|不要|不用)(再)?(錄(影片?|製|" + WHAT + ")?|" + WHAT + "錄影)" + END + "|" + PRE + "(" + WHAT + ")?錄(好|完)" + END)
    // 「練習口令」＝全部；「練習收音」＝只練那一句
    // 0.99.47：12-28 17:16 JJ 說「然後練習收音」，多了「然後」就沒認出來。只有練習這幾句放寬前面的接話字，靜音、收音那些照舊
    private const val TPRE = "^(嗯|呃|啊|欸|誒|喔|哦|噢|好|那個|那|然後|然后|接著|接着|再來|我們|我们|我要|我想|幫我|帶我|請|麻煩|你|來|先|再|換)*"
    private val TRAIN = Regex(TPRE + "(現在|现在)?(開始|再)?(練習|錄)(一下|一次)?(口令|扣令|口齡|口铃)" + END)
    private val TRAIN_ONE = listOf(
        "recoff" to "(停止|結束)(錄|录)?" + WHAT, "recon" to "錄" + WHAT, "show" to "(顯示|打開)" + WHAT, "hide" to "(關掉|關閉|收掉)" + WHAT,
        "leave" to "(去|到)?" + ROKID + "(的)?(那邊|這邊)?", "hey" to "(hey|hi|嘿|嗨|黑|可以)?(claude|cloud|clout|克勞德)", "mute" to "(靜音|禁音|淨音)", "rec" to "(收音|搜音)",
        "muse" to "(打開|開|hey|hi|嘿|嗨|黑)?(muse|musi|繆斯|缪斯|繆思|缪思)", "gpt" to "(打開|開|hey|hi|嘿|嗨|黑)?(chat)?[gj][pb]t", "newchat" to "(開|新增)?(新|心)(的)?[對对][話话]", "backchat" to "回上一?個[對对][話话]",
        "pocket" to "(進|進入)?" + KD + "(模式)?", "msgq" to "(傳|传)(訊息|讯息|信息)", "send" to "(送出|上圖|上图)", "nosend" to "不要", "msgr" to "(打開)?(messenger|messager)",
        "look" to "我?(現|现)在看到的?(這|这)?是什(麼|么)", "pair" to "配對眼(鏡|睛)").map { it.first to Regex(TPRE + "(現在|现在)?(開始|再)?練習(一下|一次)?" + it.second + END) }

    // 0.99.53（JJ 12-29 07:56「還是可以在 GlassTalk 那邊訓練，講一個開新對話，然後你就整個開到新對話」）。
    // 字幕把他講的「開新對話」寫成「開心對話」（12-29 08:10 兩次都是），整句就是這樣才算
    private const val TALK = "([對对][話话]|聊天|任[務务])"
    private val NEW_CHAT = Regex(PRE + "(開|開啟|打開|開始|新增|建立|來)(一下|一?個|個)?(新|新的|心|心的)" + TALK + END + "|" + PRE + "新增" + TALK + END)
    private val BACK_CHAT = Regex(PRE + "(回|回到|回去|切回|換回)(上一?個|剛剛的?|剛才的?|刚刚的?|刚才的?|前一個|原本的?|原來的?|原来的?)(那個|那一個)?(的)?" + TALK + END)

    // 0.99.55（JJ 12-29 09:13「我想要你去點開 Chat GPT，開一個新對話，然後點語音，跟他通話之後顯示字幕，就像我們這裡一樣」）
    private val GPT = Regex(PRE + "(打開|開啟|開|叫|叫出來?|找|切到|換到|換成|去|hey|hi|嘿|嗨|黑|嗐)(一下)?(chat|cha|char)?[gj][pb]t" + "(那邊|出來|講話|說話|聊天|通話|語音)?" + END)

    // 0.99.83（JJ 01-02 15:34「然後我想加入 Hey Muse」）。他講的 Muse 字幕寫過 MUSI、MUSE。整句就是這樣才算
    private const val MUSE_EN = "(muse|musi|musie|mues|mews|muze|mus|mused|muses)"
    private val MUSE = Regex(PRE + "(hey|hi|嘿|嗨|黑|嗐)(" + MUSE_EN + "|music|[繆缪謬谬慕穆姆木妙][斯思絲丝])" + END + "|" + PRE + "(打開|開啟|開|叫|叫出來?|找|切到|換到|換成|去)(一下)?(" + MUSE_EN + "|[繆缪謬谬][斯思])(那邊|出來|講話|說話|聊天|通話|語音)?" + END)

    /** 要練哪一句：「all」＝全部，null＝不是在說要練習。 */
    fun train(text: String): String? {
        val t = plain(text)
        if (t.length > 24 || !(t.contains("練習") || t.contains("口令") || t.contains("扣令"))) return null
        return if (TRAIN.matches(t)) "all" else TRAIN_ONE.firstOrNull { it.second.matches(t) }?.first
    }

    private val HEAD = Regex(PRE + "(配|眼|重|再|口|扣|進|用|開|新|顯示|打開|開啟|關|收|隱藏|去|取|趣|到|回|切|退|換|先|靜|禁|淨|竟|敬|把|麥|不要|不用|停|別|暫).*$")

    private fun plain(t: String) = buildString { for (c in t.lowercase()) if (c.isLetterOrDigit()) append(MAP[c] ?: c) }

    // 「静音，我看一下，」這種：先說靜音、停一下、再接別的。只有「靜音」後面真的有停頓才算
    private val MUTE_FIRST = Regex("^[\\s，,。]*(嗯|好|那)?[\\s，,。]*(静音|靜音)[，,。.！!]")

    /** 是哪一句；都不是就 null。 */
    fun parse(text: String): Cmd? {
        if (train(text) != null) return Cmd.TRAIN
        val t = plain(text)
        if (t.length in 3..10 && MUTE_FIRST.containsMatchIn(text) && !t.contains("收音")) return Cmd.MUTE
        if (t.length > 24) return null
        return if (ON.matches(t)) Cmd.SHOW else if (OFF.matches(t)) Cmd.HIDE else if (LEAVE.matches(t)) Cmd.LEAVE else if (MUTE.matches(t)) Cmd.MUTE else if (POCKET.matches(t)) Cmd.POCKET else if (PAIR.matches(t)) Cmd.PAIR else if (MSGR.matches(t)) Cmd.MESSENGER else if (HEY.matches(t) || HEY2.matches(text)) Cmd.HEY else if (GPT.matches(t)) Cmd.GPT else if (MUSE.matches(t)) Cmd.MUSE else if (NEW_CHAT.matches(t)) Cmd.NEW_CHAT else if (BACK_CHAT.matches(t)) Cmd.BACK_CHAT else if (ASK.matches(t)) Cmd.MSG_ASK else if (REC_ON.matches(t)) Cmd.REC_ON else if (REC_OFF.matches(t)) Cmd.REC_OFF
            else if (cutOk() && LEAVE_CUT.matches(t)) Cmd.LEAVE else null
    }

    private val seen = HashMap<String, Long>()
    private var first = true
    private var lastRunAt = 0L
    private var spokeAt = 0L          // 最後一次看到「正在講的那一行」
    private var headAt = 0L           // 那一行開頭像這兩句
    private var otherAt = 0L          // 那一行講的是別的話
    private var pending: Cmd? = null
    private var callGoneAt = 0L

    // 0.76.0：新的泡泡由 BubbleWatch 認（為什麼要改寫在那裡）。同一句只做一次：正在講的那一行做過了，它的泡泡就不再做，反過來也一樣。
    private val watch = BubbleWatch { parse(it) }
    private val lineDone = HashMap<Cmd, Long>()
    private val bubbleDone = HashMap<Cmd, Long>()

    // 0.79.0：字幕沒出來的時候，口令由眼鏡小幫手聽（見 AwayEar）。它做過的那一句，等字幕補出來的時候不要再做一次。
    private val helperDone = HashMap<Cmd, Long>()

    fun fromHelper(c: Cmd, pocket: Boolean) {
        helperDone[c] = System.currentTimeMillis()
        act(c, "小幫手聽到的", pocket)
    }

    /** 小幫手 20 秒內做過這一句：字幕上的同一句不再做。once＝泡泡（一句只會有一個），用掉就沒了。 */
    private fun helperDid(c: Cmd, now: Long, once: Boolean): Boolean {
        val at = helperDone[c] ?: return false
        if (now - at > 20_000L) { helperDone.remove(c); return false }
        if (once) helperDone.remove(c)
        DiagLog.add("鏡像", "字幕也看到這句口令（$c），小幫手剛剛做過了，不重做")
        return true
    }

    /**
     * flow＝拿掉「正在做事」那一排字之後的對話，由上往下。
     * atEnd＝上一次看的時候，對話就停在最底（0.78.0）。本來就在最底，後面又多出來的就一定是剛講的，不用再管有沒有看到他在講話。
     * 12-26 18:20 JJ 不在口袋模式，說了兩次「靜音」都看到了卻不做，就是少了這個。手指往下捲看到舊的那種，上一次一定不在最底。
     */
    fun heard(live: String, blocks: List<Transcript.Block>, screenChanged: Boolean, inCall: Boolean, pocket: Boolean, flow: List<Transcript.Block> = blocks, atEnd: Boolean = false) {
        val now = System.currentTimeMillis()
        val gap = now - lastRunAt
        val old = first || screenChanged || gap > 5_000L
        lastRunAt = now
        if (inCall) callGoneAt = 0L
        else {
            if (callGoneAt == 0L) callGoneAt = now
            if (now - callGoneAt > 8_000L && (showing || hidden)) {
                if (showing) DiagLog.add("鏡像", "語音結束：不在口袋模式回到空白")
                val was = showing
                showing = false; hidden = false
                if (was) onChange?.invoke()
            }
        }
        var line: Cmd? = null
        if (live.isNotBlank()) {
            spokeAt = now
            val t = plain(live)
            if (HEAD.matches(t)) headAt = now else if (t.length >= 6) otherAt = now
            pending = parse(live)
            if (pending != null) cmdText = live
        } else pending?.let { c ->
            pending = null
            if (inCall && now - (bubbleDone[c] ?: 0L) > 4_000L) line = c
        }
        // 剛長出來的泡泡。畫面整個對不上（換了對話、捲太遠）就用原本的規矩：剛剛真的看到他在講話、而且講的不是別的，才算
        val r = if (first) { watch.reset(flow); BubbleWatch.Result(true, emptyList()) } else watch.next(flow, pocket)
        first = false
        var bubble: Cmd? = null
        if (r.aligned) {
            val k = r.fresh.indexOfLast { parse(it.text) != null }
            if (k >= 0) {
                val c = parse(r.fresh[k].text)!!
                val why = when {
                    !inCall -> "不在跟 Claude 的語音裡"
                    gap > 15_000L -> "中間 ${gap / 1000} 秒沒看到畫面，可能是之前講的"
                    !pocket && !atEnd && now - spokeAt > 20_000L -> "不在口袋模式，對話沒停在最底，最近也沒看到你在講話"
                    c == Cmd.MUTE && r.fresh.drop(k + 1).any { it.text.contains("收音") } -> "後面又說了收音"
                    else -> null
                }
                if (why == null) { bubble = c; cmdText = r.fresh[k].text } else if (inCall) DiagLog.add("鏡像", "畫面上多了一句口令（$c），這次不做：$why")
            }
        } else {
            val i = flow.indices.lastOrNull { flow[it].user && parse(flow[it].text) != null } ?: -1
            if (i >= 0 && inCall && flow.size - i <= 2 && key(flow, i) !in seen &&
                (now - headAt < 8_000L || (!old && now - spokeAt < 10_000L && now - otherAt > 10_000L))) { bubble = parse(flow[i].text); cmdText = flow[i].text }
        }
        remember(flow, now)
        line?.let { lineDone[it] = now; if (!helperDid(it, now, false)) act(it, "講完那一行", pocket) }
        bubble?.let { c ->
            bubbleDone[c] = now
            if (!helperDid(c, now, true) && now - (lineDone.remove(c) ?: 0L) > 6_000L) act(c, "泡泡", pocket)
        }
    }

    private fun key(b: List<Transcript.Block>, i: Int) = (if (i > 0) b[i - 1].text else "") + "\u0001" + b[i].text

    private fun remember(b: List<Transcript.Block>, now: Long) {
        for (i in b.indices) if (b[i].user && parse(b[i].text) != null) seen[key(b, i)] = now
        seen.entries.removeAll { now - it.value > 60_000L }
    }

    private var leftAt = 0L
    private var muteAt = 0L
    private var pairAt = 0L
    private var msgrAt = 0L
    private var recAt = 0L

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
            Cmd.PAIR -> {
                val now = System.currentTimeMillis()
                if (now - pairAt < 5_000L) return
                pairAt = now
                DiagLog.add("配對", "聽到「配對眼鏡」（$how）")
                onPair?.invoke()
            }
            Cmd.REC_ON, Cmd.REC_OFF -> {
                val now = System.currentTimeMillis()
                if (now - recAt < 4_000L) return
                recAt = now
                DiagLog.add("錄鏡片", "聽到「" + (if (c == Cmd.REC_ON) "錄鏡片" else "停止錄鏡片") + "」（$how）")
                onRec?.invoke(c == Cmd.REC_ON)
            }
            Cmd.MESSENGER -> {
                val now = System.currentTimeMillis()
                if (now - msgrAt < 5_000L) return
                msgrAt = now
                DiagLog.add("叫App", "聽到「打開 Messenger」（$how）")
                onMessenger?.invoke()
            }
            Cmd.TRAIN -> {
                val w = train(cmdText)?.takeIf { it != "all" }
                DiagLog.add("練習", "聽到「練習口令」（$how），" + (w ?: "全部"))
                onTrain?.invoke(w)
            }
            Cmd.NEW_CHAT, Cmd.BACK_CHAT -> { DiagLog.add("新對話", "聽到「" + (if (c == Cmd.NEW_CHAT) "開新對話" else "回上一個對話") + "」（$how）"); onChat?.invoke(c == Cmd.BACK_CHAT) }
            Cmd.GPT -> { DiagLog.add("ChatGPT", "聽到「Hey GPT」（$how）"); onGpt?.invoke() }
            Cmd.MUSE -> { DiagLog.add("Muse", "聽到「Hey Muse」（$how）"); onMuse?.invoke() }
            Cmd.MSG_ASK -> { DiagLog.add("訊息", "聽到「傳訊息」（$how）：問他用什麼、給誰、說什麼"); onAsk?.invoke() }
            Cmd.HEY -> {
                onHey?.invoke()
                if (pocket) return
                DiagLog.add("口袋", "聽到「Hey Claude」（$how）：Claude 就在畫面上，進口袋模式")
                onPocket?.invoke()
            }
            Cmd.POCKET -> {
                if (pocket) { DiagLog.add("口袋", "聽到「口袋模式」（$how）：已經在口袋模式了"); return }
                DiagLog.add("口袋", "聽到「口袋模式」（$how）")
                onPocket?.invoke()
            }
            Cmd.SHOW -> {
                if (pocket) { DiagLog.add("鏡像", "聽到「顯示鏡片」（$how）：口袋模式本來就有字幕，不用動"); return }
                if (showing) return
                showing = true
                hidden = false
                DiagLog.add("鏡像", "聽到「顯示鏡片」（$how）：不在口袋模式也顯示字幕")
                onChange?.invoke()
            }
            Cmd.HIDE -> {
                if (hidden && !showing) return
                showing = false
                if (!pocket) hidden = true
                DiagLog.add("鏡像", "字幕收掉（$how）：不在口袋模式回到空白")
                onChange?.invoke()
            }
        }
    }
}
