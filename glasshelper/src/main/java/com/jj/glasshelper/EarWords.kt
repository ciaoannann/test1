package com.jj.glasshelper

import java.text.Normalizer

/**
 * 「回 Claude」「Hey Claude」跟其他口令認不認得。輸入是小模型聽到的音（拼音跟英文音標，用空白隔開），不是文字。
 *
 * 12-26 用 100 種合成人聲量過：在中文句子裡講 Claude，小模型多半聽成「k è d e」「k ào d e」「K L AW1 D」「k è l áo d é」這幾種，
 * 不是固定一種，所以用樣子去對，不是對一串固定的音。一定要整句就是這一句（前後有停頓）才算，句子中間提到不算。
 * 安靜時 252 句認到 214 句；656 句別的話（特別挑了會客、會考的、回國、回客廳這種很像的）一次都沒有誤認。
 */
object EarWords {
    private const val FILL = "(?:(?:h ao|a|en|e|o|ei|n a|n a g e|n a j iu|j iu|w o|w o m en|w o y ao|w o x iang|b ang w o|q ing|y ao|x ian|OW K EY|h ou|h ao l e|h ao a|q ie|z ou|b u|t ao|p ao) )*"
    private const val TO = "(?:d ao|q u|l ai|d e|d ou|d a) "
    private const val V = "(?:e|i|ian|ie|a|ei|iu|uo|ao|ou|ang|en|in|u)"
    private const val EN = "(?:K|G) L [A-Z]{2}(?: [A-Z]{1,2}){0,3}"
    private const val ZH = "(?:k (?:e|uo|a|ao|ou|ua|uang|an|ang|en)|g e(?= l ))(?: (?:er|ai|ao|a))?(?: [dtljzqn](?: $V)?)?(?: [dtln](?: (?:e|i|a|ie|ei))?)?"
    private const val TAIL = "(?: (?:n|zh)(?: (?:a|e|ei))? b ian| N A[AE] B .{1,8})?(?: (?:l e|b a|a|l a|l uo|l ou|o|ou|y e|h ao l e|y i x ia))?"
    private val RX = Regex("^$FILL(?:h (?:ui|ue|uei) (?:$TO)?|w ei d ao )(?:$EN|$ZH)$TAIL$")
    private val RX2 = Regex("^${FILL}w ei k (?:e|uo) l (?:ao|ou|uo)(?: d (?:e|i))?$")
    // 真的會講的別的話：課本、客廳、客人、考卷、看…
    private val DENY = Regex("k e (?:t ing|b en|r en|t ang|q i$|zh ang|h u|f u|j ian|j i|d uan|t i|l iu|l e(?: |$))|k an|k ao (?:j uan|zh|t i)|k ou")
    private val TONE4 = Regex("(?:^| )h (?:u\u00ec|u\u01d0)(?: |$)")

    // 0.26.0：安安想的「Hey Claude」（Hi、嘿、嗨都收）。Hey 會聽成 h ei、HH EY、p ei、k e y i，Hi 會聽成 h ai、HH AY、t ai。
    // 「還可以」「太客氣」「黑咖啡」「配可樂」「還可樂」這種很像的不算
    private const val HEI = "(?:(?:h |p |b |f |t )?ei|(?:HH |P |T |K |F |B )?(?:EY|IY|EH))"
    private const val HAI = "(?:(?:h |t |p )?ai|(?:HH |P |T |T R )?AY)"
    private const val LAO = "k (?:e|uo|u) l (?:ao|ou|uo|ang|an)(?: [dtln](?: $V)?)?(?: [dtln](?: (?:e|i|a))?)?"
    private const val KD = "k (?:e|uo|a|ao|ou|ua)(?: (?:er|ai|ao))? [dn] (?:e|i|ie|ian|ei)"
    private const val BACK = "(?: (?:w o )?h ui l ai)?"
    private val RX3 = Regex("^$FILL(?:$HEI|$HAI|k e y i) (?:$EN|(?:K|K [A-Z]{2}) l ao d e|$LAO)$BACK$TAIL$")
    private val RX4 = Regex("^$FILL(?:$HEI $KD$BACK|$HAI k (?:e|uo|ao|ou) d (?:e|i|ie|ian)$BACK|(?:$HEI|$HAI) k (?:e|uo|ao|u|uang)(?: [dn] (?:e|i))? (?:w o )?h ui l ai)$TAIL$")
    // 0.30.0：JJ 在診所、車上真的講過、沒認到的兩種：[ài k è ěr d]（13:57）、[HH EY1 K AW1 T]（16:01，少了 L 的音）
    private val RX5 = Regex("^$FILL(?:$HAI|$HEI) (?:k (?:e|uo) er [dt]|K AW [DT](?: [A-Z]{1,2})?)$TAIL$")
    // 0.35.0：語音沒開的時候（麥克風走另一條路，聲音不太一樣）JJ 真的講過、沒認到的兩種：
    // [HH EY1 K AH0 L AW1 D]（12-26 20:03:24，K 跟 L 中間多了一個輕輕的音）、[HH EY1 K AH0 N D AW1 T]（20:03:52，L 聽成 N D）
    private val RX6 = Regex("^$FILL(?:$HEI|$HAI) K (?:AH|IH|EH|ER|UH) (?:L|N(?: [DLTN])?) (?:AW|AO|OW|AA|AH)(?: (?:D|T|DH|N|L|R)(?: (?:AH|IH|ER))?)?$BACK$TAIL$")
    // 0.35.1：JJ 12-26 20:29:23 在桌面說的，L 聽成 R：[HH EY1 K R AW1 D]
    private val RX7 = Regex("^$FILL(?:$HEI|$HAI) (?:K|G) R (?:AW|AO|OW)(?: (?:D|T|DH))?$BACK$TAIL$")
    // 0.44.1：12-27 JJ 鎖著手機試小幽靈，真的講過、沒認到的兩種：
    // 21:04:54 [āi k è l ǎo sh ī]（Claude 聽成「克老師」）、21:05:33 [AH0 K R AW1 D]（Hey 的頭被吃掉，只剩一個輕輕的音）。
    // 只收整句就是這樣的；前面完全沒有音的「Cloud」還是不算。拿以前 4897 句辨識結果對過，沒有一句被誤認
    private val RX8 = Regex("^$FILL(?:$HEI|$HAI) k (?:e|uo|u) l (?:ao|ou|uo) (?:sh|s|x|zh) i$")
    private val RX9 = Regex("^(?:AH|EH|UH|IH|ER|AE) K (?:L|R) (?:AW|AO|OW) (?:D|T|DH)$")
    // 12-26 21:17 JJ 決定：前面黏了別的字就不算（「干净一点，别连到别的字比较好」）。一定要整句乾淨才認，不要放寬
    private val NEAR2 = Regex("^$FILL(?:$HEI|$HAI) [kKg] .*$")

    private val NEAR = Regex("^$FILL(?:h (?:ui|ue|uei)|w ei d ao) .*$")

    /** 拿掉聲調跟英文重音的數字。 */
    fun fold(t: String): String = t.trim().split(Regex("\\s+")).joinToString(" ") { x ->
        if (x.isNotEmpty() && x[0] in 'A'..'Z') x.filter { !it.isDigit() }
        else Normalizer.normalize(x, Normalizer.Form.NFD).filter { it.code < 128 }
    }

    /** 0.47.0：JJ 自己錄、自己同意加的唸法：音（去聲調）→ 哪一句。手機每次連上會送一份過來。 */
    @Volatile var learned: Map<String, String> = emptyMap()

    fun hit(t: String): Boolean {
        val f = fold(t)
        learned[f]?.let { return it == "hey" }
        if (RX2.matches(f) || RX3.matches(f) || RX5.matches(f) || RX6.matches(f) || RX7.matches(f) || RX8.matches(f) || RX9.matches(f)) return true
        if (RX4.matches(f) && !DENY.containsMatchIn(f)) return true
        if (!RX.matches(f) || DENY.containsMatchIn(f)) return false
        // 「會…的」是第四聲，「回」是第二聲：後半是中文腔的時候，要「回」才算（會考的、會靠的不算）
        val afterK = f.substringAfter('k', "")
        if (!f.contains("K L") && !afterK.contains(" l ") && TONE4.containsMatchIn(t)) return false
        return true
    }

    // 0.27.0：JJ 說了「靜音」之後，要聽到「收音」把 Claude 的麥克風開回來。「收音機」「收銀台」「收音很差」這種後面還有字的不算
    // 0.28.0：台灣口音常把「收」唸成「搜」，小模型會聽成 s ou、s ao、z ou、s ong。12-26 12:59 JJ 說了沒認到，13:04 唸捲舌的就認到。
    // 「所以」「左營」「噪音」不算
    private const val SHOU = "(?:(?:sh|s) (?:ou|ao|u|ong|uo)|(?:zh|z) ou) y (?:in|ing)"
    private val REC = Regex("^$FILL(?:(?:k|p|t) ai sh i |k ai m ai |h ui f u )?$SHOU(?: $SHOU)?(?: (?:g e|l e|l a|l uo|l ou|o|ou|a|e|er|ai|an|b a|b an|b ao|b ang|n i|n e|n ian|y i|y i x ia))?$")
    private val REC2 = Regex("^$FILL(?:d a )?(?:k|t) ai (?:y i x ia )?m [ae]i [kc] e f eng(?: (?:y i|b a|a|l e|y i x ia))?$")
    private val REC3 = Regex("^$FILL(?:(?:q|x) u x iao|b u y ao|j ie ch u|g uan d iao) j ing y in(?: (?:l e|a|b a))?$")

    // ── 0.31.0：手機讀不到字幕的時候，平常看字幕認的口令改由這裡聽（JJ 12-26 18:37「字幕没有出来的时候，口令就交给小帮手」） ──
    // 用合成人聲唸過再訂的樣子，數字見踩坑紀錄。一樣要整句就是這一句才算。
    private const val PRE = "(?:(?:h ao|a|en|e|o|ei|n a|n a g e|w o y ao|w o x iang|b ang w o|q ing|n i|x ian|j ian|t a|zh e|n a) )*"
    private const val YX = "(?: y (?:i|in|ing) x (?:ia|iao|iang))?"
    private const val END = "$YX(?: (?:l e|l a|l uo|l ou|l ao|a|b a|b ao|b an|b ang|b ai|o|ou|y e|y a|e|h e|r e|d e)){0,2}(?: w(?: ang| u| o)?)?$"
    private const val PIAN = "(?:j|q|x) (?:ing|in) p (?:ian|in)(?: d e)?(?: h ua m ian)?"
    private const val ZIMU = "z i m (?:u|o|ou)"
    private val SHOW = Regex("^$PRE(?:(?:x|j|t) (?:ian|iang) sh (?:i|e)|(?:d|b) a k ai|k ai q i)$YX (?:$PIAN|$ZIMU)$END")
    private val HIDE = Regex("^$PRE(?:g uan(?: d iao| b i)?|(?:sh|zh|s) ou (?:q i l ai|q i|j i|d iao)|y in c ang)$YX (?:$PIAN|$ZIMU)$END")
    private val POCKET = Regex("^$PRE(?:(?:j in|x in|j ing|x ing|h ui)(?: r u| d ao| q u)? k ou d ai|(?:(?:j in|j in r u|k ai|d a k ai|k ai q i|q ie d ao|h ui d ao|y ong) )?(?:k|h|t) ou d ai m o (?:sh|x) i)(?: l i(?: m ian)?)?$END")
    // Rokid 這個字，小模型會聽成 R AA K IY、w a k e、r uo k e、l uo j i 這幾種。後面一定要有「那邊／那裡」
    private const val ROKID = "(?:(?:R|L) [A-Z]{2} K(?: [A-Z]{1,2}){0,3}|(?:l|r|w) (?:uo|ou|ao|a|u) (?:k (?:e|en|i)(?: (?:y i|d e|d i))?|(?:j|q) i)|(?:r (?:ang|ao|ong)|w ang) (?:t|n|k|y) i)"
    private val LEAVE = Regex("^$PRE(?:(?:q|j|x|ch) (?:u|ue)|SH IY|T UW|h ui d ao|q ie d ao|t ui d ao|d ao) $ROKID (?:d e )?(?:n a (?:b ian|l i)|(?:N )?(?:AA|AH)(?: V)? B [A-Z]{2}(?: N)?)(?: q u)?(?: h e)?$END")
    // 「靜音」要看聲調：第一聲開頭的是經營、金銀；後面不是第一、二聲的多半是精英、經驗
    private val MUTE2 = Regex("^$PRE(?:j|x|q) (?:ing|iang|in|ian) y (?:in|ing|un|an)$END")
    private val MUTE_AT = Regex("(?:^| )((?:j|x|q) (?:ing|iang|in|ian) y (?:in|ing|un|an))(?= |$)")
    private val MUTE_TONE = Regex("^(?:(?:j|x) (?:\u00ecng|\u01d0ng|i\u00e0ng) y (?:\u012bn|\u00edn|\u01d0n|\u00f9n)|j (?:\u00ecn|\u01d0n|i\u00e0n) y \u012bn|j (?:\u00ecng|i\u00e0ng) y \u012bng)$")
    // 0.38.1：12-27 13:35 JJ 停在別的 App 說了兩次「靜音」，聽成 [j īng y īn]、[j ìn y īng]，都因為聲調沒過而不認。
    // 只有這兩個字、第二個字是第一聲的，就算。聽成 j īng y īng（精英）、j īn y īng（金鷹）的還是不算；經營、金銀是第二聲，本來就不算。
    private val MUTE_ALONE = Regex("^j (?:(?:\u012bng|\u00ecng|\u01d0ng|\u012bn|\u00ecn|\u01d0n) y \u012bn|(?:\u00ecng|\u01d0ng|\u00ecn|\u01d0n) y \u012bng)$")
    private val MUTE_TONE_MORE = Regex("^(?:(?:j|x|q) (?:\u00ecng|\u01d0ng|i\u00e0ng|\u00ecn|\u01d0n|i\u00e0n) y (?:\u012bn|\u00edn|\u01d0n|\u012bng|\u00e1n|\u0101n|\u00fan|\u00f9n))$")
    private val MICOFF = Regex("^$PRE(?:g uan(?: d iao| b i)?$YX m [ae]i [kc] e f eng|m [ae]i [kc] e f eng (?:g uan(?: d iao| b i| q i l ai| sh ang)?))$END")

    // 0.40.0：錄鏡片（JJ 12-27 16:42「小帮手不是听吗？」）。手機那邊認的說法見 GlassTalk 的 LensVoice，兩邊要一起改。
    // 「停止囉」「不要囉」不能算，所以後面沒說錄什麼的時候，「錄」一定要是 l u
    private const val LU = "(?:l|n|r) (?:u|ou|uo)"
    private val RECON = Regex("^$PRE(?:(?:k|p|t) ai sh i |l ai )?(?:$LU|(?:b|d) u(?= y i x ia))$YX $PIAN$END")
    // 0.40.1：12-27 17:08:05 JJ 在 Rokid 那邊說停止，聽成 [t íng zh ǐ l ù y ǐng p iān]（停止錄影片），沒認到
    private val RECOFF = Regex("^$PRE(?:(?:t|q) ing (?:zh|z|j) i|j ie sh u|b u y (?:ao|ong))(?: z ai)? (?:$LU (?:$PIAN|y (?:ing|in|ang)(?: p (?:ian|in|iang))?|(?:zh|z) i)|l u)$END|^$PRE(?:$PIAN )?l u (?:h ao|w an)$END")

    // 0.41.0：「傳訊息給誰（說什麼）」「打開 Messenger」（JJ 12-27 15:57「你就先呼叫吧」、16:46「以后想做什么都叫小帮手听啊」）。
    // 只要認得開頭，後面的名字跟內容不管、也不寫進紀錄；Claude 自己會聽到整句。「傳訊息給我」「他傳訊息給…」不算
    private const val PRE_M = "(?:(?:h ao|a|en|e|o|ei|n a|w o y ao|w o x iang|(?:n i )?b ang w o|q ing|x ian|x iang|m a f an(?: n i)?) )*"
    private const val MSGR = "(?:(?:w o )?m (?:ei|ai|ie|en|e|an|ian) (?:s|sh|c|z) (?:en|un|eng|i|e|an) (?:zh|j|z) (?:e|en|i|u|iu|ei)|M (?:EH|EY|IH|AE) [SFZ](?: [A-Z]{1,2}){1,4})"
    private val MSG = Regex("^$PRE_M(?:ch|c|sh|t|zh) uan (?:(?:y i )?(?:g e|g ei|g ao|f eng) )?(?:(?:x|j|q) (?:un|uan|ing|in|ue|iong)(?: (?:x|j) i)?|$MSGR|m an zh e) g ei (?!w o(?: |$))\\S+(?: .*)?$")
    // 0.43.0（JJ 12-27 18:13）：只說「傳訊息」也算，先回 Claude，再說用什麼、給誰、說什麼
    private val MSG_BARE = Regex("^$PRE_M(?:ch|c|sh|t|zh) uan (?:(?:y i )?(?:g e|g ei|g ao|f eng) )?(?:(?:x|j|q) (?:un|uan|ing|in|ue|iong)(?: (?:x|j) i)|$MSGR)$END")
    // 0.43.0（JJ 12-27 18:07「那你就這樣子吧」）：草稿打好停在 Messenger，直接聽「送出」「不要」。手機那邊只有真的有草稿在等的時候才理
    private val SEND = Regex("^$PRE(?:s|sh|z|c) (?:ong|ang|eng|ou) (?:ch|c|zh) (?:u|e|ou|uo)(?: q u)?(?: (?:b a|b an|b ao|b a y|f an|l e|l a|a|o|y e|y i|y uan|y uan|y u|d e|h e))?$|^${PRE}ch uan s ong$END")
    private val NOSEND = Regex("^$PRE(?:x ian )?(?:b u y (?:ao|ong)(?: s ong| ch uan)?|(?:q|x|j) (?:u|ue) (?:x|j) (?:iao|iang))(?: s ong ch u)?(?: (?:l e|l a|a|e|w ei|h en|h e|t a|g e|d e|y u|y uan|y an))?$")
    private val MSGR_OPEN = Regex("^$PRE(?:(?:d|b) a k ai|k ai q i|j iao|j iu) $MSGR(?: ch u l ai)?$END")

    // 0.48.0：每句都要教小幫手（JJ 12-27 16:46），補上漏掉的這兩句：「我現在看到的這是什麼」「配對眼鏡」。
    // JJ 12-28 09:26、09:58 講了八次，聽到的音都收得到。合成人聲 90 句認到 84；別的話 4934 次辨識沒有一次誤認。「你看到的是什麼」不算
    private const val PRE_L = "(?:(?:h ao|a|en|e|o|ei|n a|n a g e|q ing w en|w en n i|n i k an) )*"
    private val LOOK = Regex("^$PRE_L(?:w (?:o|uo) (?:x (?:ian|iang) z (?:ai|ei) )?|x (?:ian|iang) z (?:ai|ei) )k (?:an|ang) (?:d (?:ao|ou) |j ian )(?:d (?:e|i|a) )?(?:(?:zh|z) (?:e|ei|i) |n a )?(?:g e |x ie )?(?:d ong x i )?(?:sh|s) i (?:sh|s) (?:en|e|ei|eng) (?:m|n) (?:e|a|o|en)(?: d ong x i)?(?: (?:a|y a|n e|l a|e|o))?$")
    private val PAIR = Regex("^$PRE_L(?:w o y ao |w o x iang |b ang w o |q ing )*(?:(?:ch ong x in |z ai )?(?:p|b) (?:ei|ai) d (?:ui|uei)(?: y i x ia)?(?: w o d e)? (?:y an|y ang) j (?:ing|in|iang)|(?:y an|y ang) j (?:ing|in) (?:ch ong x in )?(?:p|b) ei d ui)(?: y i x ia)?(?: (?:b a|a|l a|l e|o|m a))?$")

    private fun mute(t: String, f: String): Boolean {
        if (MICOFF.matches(f)) return true
        if (!MUTE2.matches(f)) return false
        val m = MUTE_AT.findAll(f).lastOrNull() ?: return false
        val skip = f.substring(0, m.groups[1]!!.range.first).trim().let { if (it.isEmpty()) 0 else it.split(' ').size }
        val all = Normalizer.normalize(t, Normalizer.Form.NFC).trim().split(Regex("\\s+"))
        val core = all.drop(skip).take(4).joinToString(" ")
        // 「先靜音」「靜音嘍」這種前後多了字的，不會是別的話，聲調放寬一點
        val more = Regex("^(?:l (?:ou|uo|ao)|b (?:a|ao|an|ang)|y i x)").containsMatchIn(f.split(' ').drop(skip + 4).joinToString(" ")) ||
            Regex("(?:x ian|j ian|b ang w o) $").containsMatchIn(f.substring(0, m.groups[1]!!.range.first))
        return MUTE_TONE.matches(core) || (more && MUTE_TONE_MORE.matches(core)) || (all.size == 4 && MUTE_ALONE.matches(core))
    }

    // 0.49.0（JJ 12-28 10:05「跟小幫手講了，好，我現在要開始錄這個，然後他就幫我開」）：「練習口令」＝全部，「練習收音」＝只練那一句。
    // 回傳 train 或 train-哪一句
    private val TRAIN = Regex("^(?:(?:h ao|a|en|e|o|ei|n a|n a g e|w o y ao|w o x iang|b ang w o|q ing|x ian z ai|k ai sh i|z ai|w o) )*(?:(?:l|n) i?(?:an|ang)|l ian|n ian|l iang|n iang) (?:x|sh|s|q) (?:i|in|ing)(?: y i x ia)? (.+)$")
    private val TRAIN_ALL = Regex("^(?:k|g|t) ou (?:l|n) (?:ing|in|ian|iang)(?: (?:b a|a|l a|l e|o|h ao l e))?$")
    // 「練習」兩個字常聽歪，後面是「口令」就放寬一點
    private val TRAIN_ALL2 = Regex("^(?:\\S+ ){0,6}(?:l|n|d|b) i(?:an|ang) (?:x|d|y|sh|s|q) i k ou l (?:ing|in|ian|iang)(?: (?:b a|a|l a|l e|o|h ao l e))?$")
    private fun train(t: String, f: String): String? {
        if (TRAIN_ALL2.matches(f)) return "train"
        val rest = TRAIN.find(f)?.groupValues?.get(1) ?: return null
        if (TRAIN_ALL.matches(rest)) return "train"
        val r = t.trim().split(Regex("\\s+")).takeLast(rest.split(' ').size).joinToString(" ")
        val c = if (hit(r)) "hey" else if (rec(r)) "rec" else cmd(r) ?: return null
        return "train-$c"
    }

    /** 是哪一句口令：mute、show、hide、pocket、leave；都不是就 null。「取消靜音」那種先由 rec() 認掉。 */
    fun cmd(t: String): String? {
        val f = fold(t)
        learned[f]?.let { return if (it == "hey" || it == "rec") null else it }
        return when {
            mute(t, f) -> "mute"
            SHOW.matches(f) -> "show"
            HIDE.matches(f) -> "hide"
            POCKET.matches(f) -> "pocket"
            LEAVE.matches(f) -> "leave"
            RECON.matches(f) -> "recon"
            RECOFF.matches(f) -> "recoff"
            MSG.matches(f) -> "msg"
            MSG_BARE.matches(f) -> "msgq"
            SEND.matches(f) -> "send"
            NOSEND.matches(f) -> "nosend"
            MSGR_OPEN.matches(f) -> "msgr"
            LOOK.matches(f) -> "look"
            PAIR.matches(f) -> "pair"
            else -> train(t, f)
        }
    }

    // 很像口令、又沒認到的短句：只把聽到的音寫進紀錄，之後照他真正的唸法調
    private val NEAR4 = Regex("^$PRE(?:(?:j|x|q|zh) (?:ing|iang|in|ian) y (?:in|ing|un|an|ang)(?: \\S+){0,2}|(?:x ian sh i|d a k ai|g uan)(?: \\S+){1,4} p (?:ian|in|iang)|(?:k ai sh i |t ing zh i |j ie sh u )?(?:l|n|r) \\S+(?: \\S+){0,3} p (?:ian|in|iang)|k ou d ai m \\S+ .*|q u (?:R|L|r uo|l uo|w a|l ou) .*)$")

    // 0.34.1：12-26 19:49 他停在桌面說了幾次「進口袋」，小幫手試了四次都沒認到，紀錄裡也看不出聽成什麼
    private val NEAR5 = Regex("^(?:\\S+ ){0,3}(?:k|h|t) ou (?:d|t) ai(?: \\S+){0,5}$|^(?:\\S+ ){0,2}(?:j|x|q) (?:in|ing) (?:k|h) ou(?: \\S+){0,4}$")

    // 0.35.2：12-26 20:34 他叫醒 Rokid 再說「Hey Claude」，小幫手聽到兩小段、都沒認到，紀錄裡也看不出來。
    // 開頭的「Hey」可能被 Rokid 的提示音蓋掉，所以短句裡面只要有像「Claude」的音就記下來（還是只記音，不算聽到）
    private val NEAR6 = Regex("(?:^| )(?:(?:K|G) (?:(?:AH|IH|EH|ER|UH) )?(?:L|R) (?:AW|AO|OW)|K AW|k (?:e|uo) l (?:ao|ou|uo)|k (?:e|uo) er d)(?: |$)")

    // 0.35.3：長一點的，要「Hey」跟像「Claude」的音連在一起才記
    private val NEAR7 = Regex("(?:EY|AY|IY|ei|ai) (?:(?:K|G) (?:(?:AH|IH|EH|ER|UH) )?(?:L|R|N D) (?:AW|AO|OW|AA|AH)|K AW|k (?:e|uo) (?:l (?:ao|ou|uo)|er d|d e))(?: |$)")

    private val NEAR3 = Regex("^(?:sh|s|zh|z) (?:ou|ao|u|ong) (?:y |i)")

    fun rec(t: String): Boolean { val f = fold(t); learned[f]?.let { return it == "rec" }; return REC.matches(f) || REC2.matches(f) || REC3.matches(f) }

    /** 沒認到，但開頭像「回…」「Hey…」、又很短：把聽到的音記下來，之後照 JJ 真正的唸法調。其他的話一律不記。 */
    fun near(t: String): Boolean {
        val n = t.trim().split(' ').size
        val f = fold(t)
        if (n in 2..7 && NEAR6.containsMatchIn(f)) return true
        if (n in 8..14 && NEAR7.containsMatchIn(f)) return true
        if (n !in 3..10) return false
        if (NEAR4.matches(f) || NEAR5.matches(f) || NEAR3.containsMatchIn(f) || f.contains("m ai k e f")) return true
        return NEAR.matches(f) || (NEAR2.matches(f) && !f.contains("k e y i"))
    }
}
