package com.jj.glasshelper

import java.text.Normalizer

/**
 * 「回 Claude」這一句認不認得。輸入是小模型聽到的音（拼音跟英文音標，用空白隔開），不是文字。
 *
 * 12-26 用 100 種合成人聲量過：在中文句子裡講 Claude，小模型多半聽成「k è d e」「k ào d e」「K L AW1 D」「k è l áo d é」這幾種，
 * 不是固定一種，所以用樣子去對，不是對一串固定的音。一定要整句就是這一句（前後有停頓）才算，句子中間提到不算。
 * 安靜時 252 句認到 214 句；656 句別的話（特別挑了會客、會考的、回國、回客廳這種很像的）一次都沒有誤認。
 */
object EarWords {
    private const val FILL = "(?:(?:h ao|a|en|e|o|ei|n a|n a g e|n a j iu|j iu|w o|w o m en|w o y ao|w o x iang|b ang w o|q ing|y ao|x ian|OW K EY|h ou|h ao l e|h ao a|q ie|z ou|b u|t ao|p ao) )*"
    private const val TO = "(?:d ao|q u|l ai|d e|d ou|d a) "
    private const val V = "(?:e|i|ian|ie|a|ei|iu|uo|ao|ou|en|in|u)"
    private const val EN = "(?:K|G) L [A-Z]{2}(?: [A-Z]{1,2}){0,3}"
    private const val ZH = "(?:k (?:e|uo|a|ao|ou|ua|uang|an|ang|en)|g e(?= l ))(?: (?:er|ai|ao|a))?(?: [dtljzqn](?: $V)?)?(?: [dtln](?: (?:e|i|a|ie|ei))?)?"
    private const val TAIL = "(?: (?:n|zh)(?: (?:a|e|ei))? b ian| N A[AE] B .{1,8})?(?: (?:l e|b a|a|l a|y e|h ao l e|y i x ia))?"
    private val RX = Regex("^$FILL(?:h (?:ui|ue|uei) (?:$TO)?|w ei d ao )(?:$EN|$ZH)$TAIL$")
    private val RX2 = Regex("^${FILL}w ei k (?:e|uo) l (?:ao|ou|uo)(?: d (?:e|i))?$")
    // 真的會講的別的話：課本、客廳、客人、考卷、看…
    private val DENY = Regex("k e (?:t ing|b en|r en|t ang|q i$|zh ang|h u|f u|j ian|j i|d uan|t i|l iu)|k an|k ao (?:j uan|zh|t i)|k ou")
    private val TONE4 = Regex("(?:^| )h (?:u\u00ec|u\u01d0)(?: |$)")
    private val NEAR = Regex("^$FILL(?:h (?:ui|ue|uei)|w ei d ao) .*$")

    /** 拿掉聲調跟英文重音的數字。 */
    fun fold(t: String): String = t.trim().split(Regex("\\s+")).joinToString(" ") { x ->
        if (x.isNotEmpty() && x[0] in 'A'..'Z') x.filter { !it.isDigit() }
        else Normalizer.normalize(x, Normalizer.Form.NFD).filter { it.code < 128 }
    }

    fun hit(t: String): Boolean {
        val f = fold(t)
        if (RX2.matches(f)) return true
        if (!RX.matches(f) || DENY.containsMatchIn(f)) return false
        // 「會…的」是第四聲，「回」是第二聲：後半是中文腔的時候，要「回」才算（會考的、會靠的不算）
        val afterK = f.substringAfter('k', "")
        if (!f.contains("K L") && !afterK.contains(" l ") && TONE4.containsMatchIn(t)) return false
        return true
    }

    /** 沒認到，但開頭像「回…」、又很短：把聽到的音記下來，之後照 JJ 真正的唸法調。其他的話一律不記。 */
    fun near(t: String): Boolean = t.trim().split(' ').size in 3..10 && NEAR.matches(fold(t))
}
