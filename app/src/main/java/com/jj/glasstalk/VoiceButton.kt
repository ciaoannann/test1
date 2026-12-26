package com.jj.glasstalk

/**
 * 0.81.0：認 Claude 對話畫面上「開始語音」那顆鈕的名字（JJ 12-26 19:34「应该可以叫你点一点吧」）。
 *
 * 12-26 20:03 對到了：在 JJ 手機上就叫「語音模式」。旁邊那顆「開始語音輸入」是聽寫，不是它。
 * 只認名字，不用位置猜：同一個位置在 Claude 忙的時候會變成「停止」，猜錯會把正在做的事停掉。
 * 同意、允許、送出這類的一律不認，不管名字裡還有什麼。
 * 不碰 Android，可以在電腦上測。
 */
object VoiceButton {
    private val YES = Regex("^(開始|使用|啟動|進入|切換到|切換至|開啟|打開)?(使用)?語音(模式|對話|通話|聊天|交談)?$|^(開始)?[與和跟]claude(交談|對話|說話|聊天|通話|談話|語音對話|語音交談)$|^(start|use|enter|open)?voice(mode|chat|conversation|call)?$|^talk(with|to)claude$|^startvoice(mode|chat|conversation)?$")
    private val NO = Regex("允許|同意|核准|批准|確認|送出|傳送|停止|結束|關閉|設定|的語音|選擇|聽寫|口述|輸入|朗讀|播放|allow|approve|accept|confirm|send|stop|end|close|setting|dictat|read")
    private val MAP = mapOf('语' to '語', '启' to '啟', '动' to '動', '进' to '進', '换' to '換', '开' to '開', '对' to '對', '话' to '話', '与' to '與', '谈' to '談', '说' to '說',
        '许' to '許', '确' to '確', '认' to '認', '传' to '傳', '结' to '結', '关' to '關', '闭' to '閉', '设' to '設', '选' to '選', '择' to '擇', '听' to '聽', '写' to '寫', '输' to '輸', '读' to '讀')

    fun plain(t: String) = buildString { for (c in t.lowercase()) if (c.isLetterOrDigit()) append(MAP[c] ?: c) }

    fun matches(label: String): Boolean {
        val t = plain(label)
        if (t.isEmpty() || t.length > 24 || NO.containsMatchIn(t)) return false
        return YES.matches(t)
    }
}
