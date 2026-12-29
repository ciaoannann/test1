package com.jj.glasstalk

/**
 * 0.99.53：開新對話要按的那幾顆鈕叫什麼名字（JJ 12-29 08:11 講的順序：「要先關閉通話，然後去左上角點通話的整個頁面，然後再加新的」）。
 * 只認名字，跟 VoiceButton 一樣。「停止回應」一律不認：那是把正在做的事停掉。允許、同意、送出、刪除也一律不認。
 * 不碰 Android，可以在電腦上測。
 */
object ChatButton {
    private val NEVER = Regex("回應|回应|response|允許|同意|核准|批准|送出|傳送|刪除|封存|allow|approve|accept|send|delete|archive|麥克風|靜音|鍵盤|字幕|mic|mute|keyboard|設定|setting")
    private val END = Regex("^(結束|關閉|掛斷|離開|退出)(語音|通話|對話|這通|語音模式|語音對話|語音通話|語音聊天)?(模式)?$|^停止(語音|通話|語音模式|語音對話|語音通話)$|^(end|exit|close|leave|hangup)(voice|call|voicemode|voicechat|conversation|voiceconversation)?$")
    private val NEW = Regex("^(新增|開新|開始新|建立新?|新|新的)(的)?(對話|聊天|交談)$|^(start)?(a)?new(chat|conversation)$")
    private val MENU = Regex("選單|側邊|導覽|抽屜|清單|所有對話|對話紀錄|menu|sidebar|navigation|drawer|history|chats|^返回$|^back$|^上一頁$|^向上瀏覽$")

    fun end(label: String): Boolean { val t = VoiceButton.plain(label); return t.length in 1..20 && !NEVER.containsMatchIn(t) && END.matches(t) }
    /** 0.99.55：語音開著的那一頁，結束語音那顆（叉叉）在 JJ 手機上就叫「停止」（12-29 09:08 看到的）。只有在語音畫面、右下角才算；打字畫面上的「停止回應」不是它。 */
    fun hang(label: String): Boolean = end(label) || VoiceButton.plain(label) in setOf("停止", "stop")
    /** ChatGPT 的：開新聊天、開語音、結束語音。還沒看過真名，先收各種可能，認不到就停。 */
    private val GNEW = Regex("^(開始|開啟|新增|建立)?(新|新的)(聊天|對話|交談)(室)?$|^新增聊天$|^(start)?(a)?new(chat|conversation)$")
    private val GVOICE = Regex("^(開始|使用|啟動|進入|開啟|打開)?(使用)?(進階)?語音(模式|對話|通話|聊天|交談|功能)?$|^(start|use|open|enter)?(advanced)?voice(mode|chat|conversation)?$|^startvoice(mode|chat|conversation)?$")
    private val GNO = Regex("輸入|聽寫|口述|轉錄|錄音|朗讀|播放|設定|選擇|允許|同意|dictat|transcri|record|read|play|setting|allow|input")
    fun gptNew(label: String): Boolean { val t = VoiceButton.plain(label); return t.length in 2..20 && GNEW.matches(t) }
    fun gptVoice(label: String): Boolean { val t = VoiceButton.plain(label); return t.length in 2..24 && !GNO.containsMatchIn(t) && GVOICE.matches(t) }
    fun fresh(label: String): Boolean { val t = VoiceButton.plain(label); return t.length in 2..16 && NEW.matches(t) }
    fun menu(label: String): Boolean { val t = VoiceButton.plain(label); return t.length in 1..20 && !NEVER.containsMatchIn(t) && MENU.containsMatchIn(t) }
    fun never(label: String): Boolean = NEVER.containsMatchIn(VoiceButton.plain(label))
}
