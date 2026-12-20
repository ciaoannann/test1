package com.jj.glasstalk

import java.util.Locale

/** 把 Claude 串流回來的文字切成「一句一句」，再切成鏡片放得下的小段。 */
object TextChunker {

    private const val HARD_ENDERS = "。！？!?；;\n"
    private const val CLOSERS = "」』”’\"'）)】》"
    private const val SOFT_BREAKS = "，、,：: "

    /** 去掉朗讀和字幕都不需要的 Markdown 符號。 */
    fun clean(text: String): String =
        text.replace("**", "").replace("__", "").replace("`", "").replace("#", "")
            .replace("*", "")

    /**
     * 從緩衝區取出已經完整的句子，剩下不完整的留在緩衝區。
     * flush = true 時把剩下的全部取出。
     */
    fun takeSentences(buf: StringBuilder, flush: Boolean): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val end = findSentenceEnd(buf)
            if (end < 0) break
            val s = buf.substring(0, end + 1).trim()
            buf.delete(0, end + 1)
            if (s.isNotEmpty()) out.add(s)
        }
        if (flush) {
            val rest = buf.toString().trim()
            buf.setLength(0)
            if (rest.isNotEmpty()) out.add(rest)
        }
        return out
    }

    private fun findSentenceEnd(buf: CharSequence): Int {
        var i = 0
        val n = buf.length
        while (i < n) {
            val c = buf[i]
            var isEnd = HARD_ENDERS.indexOf(c) >= 0
            if (!isEnd && c == '.') {
                // 英文句點：後面要有空白才算句尾，而且前面不是數字（避免把 3.5 切開）
                val prevIsDigit = i > 0 && buf[i - 1].isDigit()
                val nextIsSpace = i + 1 < n && buf[i + 1].isWhitespace()
                isEnd = nextIsSpace && !prevIsDigit
            }
            if (isEnd) {
                var j = i
                // 把緊跟在後面的句尾符號和引號一起帶走
                while (j + 1 < n && (HARD_ENDERS.indexOf(buf[j + 1]) >= 0 || CLOSERS.indexOf(buf[j + 1]) >= 0)) {
                    j++
                }
                // 句尾符號剛好在緩衝區最後時先等一下，下一批字可能還有引號
                if (j == n - 1 && c != '\n') return -1
                return j
            }
            i++
        }
        return -1
    }

    /** 一句話太長時，優先在逗號處切開，讓每段不超過 max 個字。 */
    fun splitForLens(sentence: String, max: Int): List<String> {
        if (sentence.length <= max) return listOf(sentence)
        val pieces = ArrayList<String>()
        val cur = StringBuilder()
        for (c in sentence) {
            cur.append(c)
            if (SOFT_BREAKS.indexOf(c) >= 0) {
                pieces.add(cur.toString())
                cur.setLength(0)
            }
        }
        if (cur.isNotEmpty()) pieces.add(cur.toString())

        val out = ArrayList<String>()
        val acc = StringBuilder()
        for (p in pieces) {
            if (acc.isNotEmpty() && acc.length + p.length > max) {
                out.add(acc.toString().trim())
                acc.setLength(0)
            }
            if (p.length > max) {
                var start = 0
                while (start < p.length) {
                    val endIdx = minOf(start + max, p.length)
                    val part = p.substring(start, endIdx)
                    if (endIdx == p.length) acc.append(part) else out.add(part.trim())
                    start = endIdx
                }
            } else {
                acc.append(p)
            }
        }
        if (acc.isNotBlank()) out.add(acc.toString().trim())
        return out.filter { it.isNotEmpty() }
    }

    /** 依文字內容判斷該用哪一種語音朗讀（韓文、日文、中文、英文）。 */
    fun localeFor(text: String, fallback: Locale): Locale {
        var hangul = 0
        var kana = 0
        var han = 0
        var latin = 0
        for (c in text) {
            when {
                c in '\uAC00'..'\uD7A3' || c in '\u1100'..'\u11FF' || c in '\u3130'..'\u318F' -> hangul++
                c in '\u3040'..'\u30FF' -> kana++
                c in '\u4E00'..'\u9FFF' -> han++
                c in 'A'..'Z' || c in 'a'..'z' -> latin++
            }
        }
        return when {
            hangul > 0 && hangul >= han -> Locale.KOREA
            kana > 0 -> Locale.JAPAN
            han > 0 -> Locale.TAIWAN
            latin > 0 -> Locale.US
            else -> fallback
        }
    }
}
