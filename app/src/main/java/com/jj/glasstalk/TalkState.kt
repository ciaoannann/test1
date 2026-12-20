package com.jj.glasstalk

/** 對話服務和手機畫面之間共用的狀態。只在主執行緒讀寫。 */
object TalkState {
    var running = false
    var status = "尚未開始"
    val transcript = StringBuilder()
    var listener: (() -> Unit)? = null

    fun setStatusText(s: String) {
        status = s
        listener?.invoke()
    }

    fun addLine(who: String, text: String) {
        if (transcript.isNotEmpty()) transcript.append("\n\n")
        transcript.append(who).append("：").append(text)
        // 手機上的紀錄太長時只留後面
        if (transcript.length > 20000) {
            transcript.delete(0, transcript.length - 15000)
        }
        listener?.invoke()
    }

    fun clear() {
        transcript.setLength(0)
        listener?.invoke()
    }
}
