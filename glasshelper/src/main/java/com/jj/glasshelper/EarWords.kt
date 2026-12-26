package com.jj.glasshelper

import java.text.Normalizer

/**
 * 「回 Claude」「Hey Claude」認不認得。輸入是小模型聽到的音（拼音跟英文音標，用空白隔開），不是文字。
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
    private val NEAR2 = Regex("^$FILL(?:$HEI|$HAI) [kKg] .*$")

    private val NEAR = Regex("^$FILL(?:h (?:ui|ue|uei)|w ei d ao) .*$")

    /** 拿掉聲調跟英文重音的數字。 */
    fun fold(t: String): String = t.trim().split(Regex("\\s+")).joinToString(" ") { x ->
        if (x.isNotEmpty() && x[0] in 'A'..'Z') x.filter { !it.isDigit() }
        else Normalizer.normalize(x, Normalizer.Form.NFD).filter { it.code < 128 }
    }

    fun hit(t: String): Boolean {
        val f = fold(t)
        if (RX2.matches(f) || RX3.matches(f) || RX5.matches(f)) return true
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

    private val NEAR3 = Regex("^(?:sh|s|zh|z) (?:ou|ao|u|ong) (?:y |i)")

    fun rec(t: String): Boolean { val f = fold(t); return REC.matches(f) || REC2.matches(f) || REC3.matches(f) }

    /** 沒認到，但開頭像「回…」「Hey…」、又很短：把聽到的音記下來，之後照 JJ 真正的唸法調。其他的話一律不記。 */
    fun near(t: String): Boolean {
        if (t.trim().split(' ').size !in 3..10) return false
        val f = fold(t)
        if (NEAR3.containsMatchIn(f) || f.contains("m ai k e f")) return true
        return NEAR.matches(f) || (NEAR2.matches(f) && !f.contains("k e y i"))
    }
}
