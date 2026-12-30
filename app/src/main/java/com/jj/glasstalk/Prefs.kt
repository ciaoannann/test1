package com.jj.glasstalk

import android.content.Context
import android.content.SharedPreferences

/** 對話模式：一般對話，或「我講中文 → 翻成外語 → 用外語回答」的練習模式。 */
enum class Mode(val key: String, val label: String, val langName: String?) {
    NORMAL("normal", "一般對話", null),
    KOREAN("ko", "韓文練習（我講中文，你用韓文回）", "韓文"),
    JAPANESE("ja", "日文練習（我講中文，你用日文回）", "日文"),
    ENGLISH("en", "英文練習（我講中文，你用英文回）", "英文");

    companion object {
        fun fromKey(key: String?): Mode = entries.firstOrNull { it.key == key } ?: NORMAL
    }
}

/** 所有設定都存在 App 私有空間（SharedPreferences），不會備份、不會外傳。 */
object Prefs {

    const val DEFAULT_MODEL = "claude-sonnet-5-5"
    val MODELS = arrayOf("claude-sonnet-5-5", "claude-haiku-5-5", "claude-opus-5-5")

    val SPEECH_LANG_TAGS = arrayOf("zh-TW", "ko-KR", "ja-JP", "en-US")
    val SPEECH_LANG_LABELS = arrayOf("中文（台灣）", "한국어", "日本語", "English")

    const val MIC_BLUETOOTH = "bt"
    const val MIC_PHONE = "phone"

    const val DEFAULT_PROMPT =
        "你是透過智慧眼鏡和使用者語音對話的助理。你的回答會被朗讀出來，" +
            "同時以很小的字幕顯示在鏡片上，所以請用口語、簡短的句子，通常一到三句就好。" +
            "不要使用 Markdown、條列符號、表情符號或網址。" +
            "除非使用者要求別的語言，否則一律用繁體中文（台灣用語）回答。"

    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences("glasstalk", Context.MODE_PRIVATE)
    }

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

    var model: String
        get() = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(v) = sp.edit().putString("model", v).apply()

    var speechLang: String
        get() = sp.getString("speech_lang", "zh-TW") ?: "zh-TW"
        set(v) = sp.edit().putString("speech_lang", v).apply()

    var micSource: String
        get() = sp.getString("mic", MIC_BLUETOOTH) ?: MIC_BLUETOOTH
        set(v) = sp.edit().putString("mic", v).apply()

    var mode: Mode
        get() = Mode.fromKey(sp.getString("mode", Mode.NORMAL.key))
        set(v) = sp.edit().putString("mode", v.key).apply()

    /** 鏡片字體大小（sp）。 */
    var lensTextSize: Int
        get() = sp.getInt("lens_text_size", 20).coerceIn(12, 40)
        set(v) = sp.edit().putInt("lens_text_size", v.coerceIn(12, 40)).apply()

    /** 鏡片一次最多顯示幾個字，超過就切成下一段。 */
    var lensChars: Int
        get() = sp.getInt("lens_chars", 40).coerceIn(10, 200)
        set(v) = sp.edit().putInt("lens_chars", v.coerceIn(10, 200)).apply()

    /** Claude 鏡像模式的鏡片字體大小（sp）。 */
    var mirrorTextSize: Int
        get() = sp.getInt("mirror_text_size", 15).coerceIn(10, 40)
        set(v) = sp.edit().putInt("mirror_text_size", v.coerceIn(10, 40)).apply()

    /** Claude 鏡像模式鏡片一頁顯示幾個字。 */
    var mirrorChars: Int
        get() = sp.getInt("mirror_chars", 90).coerceIn(20, 300)
        set(v) = sp.edit().putInt("mirror_chars", v.coerceIn(20, 300)).apply()

    /** Claude 鏡像進行中，是否讓手機螢幕保持開啟（螢幕一關就讀不到字）。 */
    var mirrorKeepScreenOn: Boolean
        get() = sp.getBoolean("mirror_keep_screen_on", true)
        set(v) = sp.edit().putBoolean("mirror_keep_screen_on", v).apply()

    /** 診斷紀錄是否多記畫面上每段文字的前幾個字（預設不記）。 */
    var logSnippets: Boolean
        get() = sp.getBoolean("log_snippets", false)
        set(v) = sp.edit().putBoolean("log_snippets", v).apply()

    /** 用電子郵件寄診斷紀錄時的收件信箱（使用者自己的）。 */
    var logEmail: String
        get() = sp.getString("log_email", "") ?: ""
        set(v) = sp.edit().putString("log_email", v.trim()).apply()

    /** 「口袋」按鈕離螢幕正中間往下多少像素（使用者自己拖的位置；預設偏下，不擋到通知欄的快捷開關）。 */
    var bubbleOffsetY: Int
        get() = sp.getInt("bubble_offset_y", Int.MIN_VALUE)
        set(v) = sp.edit().putInt("bubble_offset_y", v).apply()

    /** Claude App 畫面上是否顯示「口袋」按鈕。 */
    var pocketButton: Boolean
        get() = sp.getBoolean("pocket_button", true)
        set(v) = sp.edit().putBoolean("pocket_button", v).apply()

    /** Claude 鏡像是否只顯示 Claude 講的話（實驗性，靠位置分辨，可能分錯）。 */
    var mirrorOnlyClaude: Boolean
        get() = sp.getBoolean("mirror_only_claude", false)
        set(v) = sp.edit().putBoolean("mirror_only_claude", v).apply()

    /** 學到的 Claude 文字左緣位置（像素）。-1 表示還沒學到。 */
    var mirrorClaudeLeft: Int
        get() = sp.getInt("mirror_claude_left", -1)
        set(v) = sp.edit().putInt("mirror_claude_left", v).apply()

    /** 區域模式：鏡片顯示手機螢幕上固定高度開始的那一段字，不去猜哪一段是新的。 */
    var mirrorRegion: Boolean
        get() = sp.getBoolean("mirror_region", false)
        set(v) = sp.edit().putBoolean("mirror_region", v).apply()

    /** 區域模式的起點在螢幕高度的百分之幾（0 是最上面，100 是最下面）。 */
    var mirrorRegionPercent: Int
        get() = sp.getInt("mirror_region_percent", 40).coerceIn(5, 90)
        set(v) = sp.edit().putInt("mirror_region_percent", v.coerceIn(5, 90)).apply()

    /** 區域模式的區域有多高（螢幕高度的百分之幾）。 */
    var mirrorRegionHeight: Int
        get() = sp.getInt("mirror_region_height", 20).coerceIn(5, 80)
        set(v) = sp.edit().putInt("mirror_region_height", v.coerceIn(5, 80)).apply()

    /** 區域模式：幾秒沒有新的字就把鏡片清空（0 = 不自動清空）。 */
    var mirrorAutoHide: Int
        get() {
            // 預設從 8 秒改成 15 秒（使用者覺得 8 秒太快）。手機上原本存著舊預設 8 的，也一起換成 15，只換這一次。
            if (!sp.getBoolean("auto_hide_default_15", false)) {
                val e = sp.edit().putBoolean("auto_hide_default_15", true)
                if (sp.getInt("mirror_auto_hide", 8) == 8) e.putInt("mirror_auto_hide", 15)
                e.apply()
                if (sp.getInt("mirror_auto_hide", 8) == 8) return 15
            }
            return sp.getInt("mirror_auto_hide", 15).coerceIn(0, 600)
        }
        set(v) = sp.edit().putInt("mirror_auto_hide", v.coerceIn(0, 600)).apply()

    /** 區域模式：只有在口袋模式（手機螢幕全黑）時鏡片才顯示字。 */
    var mirrorPocketOnly: Boolean
        get() = sp.getBoolean("mirror_pocket_only", true)
        set(v) = sp.edit().putBoolean("mirror_pocket_only", v).apply()

    /** 字幕模式：GlassTalk 自己記一份對話，鏡片上的字由它排，不跟著手機畫面捲動。 */
    var mirrorTranscript: Boolean
        get() = sp.getBoolean("mirror_transcript", true)
        set(v) = sp.edit().putBoolean("mirror_transcript", v).apply()

    /** 字幕模式：Claude 的話每秒放出幾個字（一句一句放；0 = 有字就全部顯示）。 */
    var mirrorRevealRate: Int
        get() = sp.getInt("mirror_reveal_rate", 6).coerceIn(0, 30)
        set(v) = sp.edit().putInt("mirror_reveal_rate", v.coerceIn(0, 30)).apply()

    /** 字幕模式：自動量 Claude 講話的速度，用量到的速度放字。 */
    var mirrorAutoRate: Boolean
        get() = sp.getBoolean("mirror_auto_rate", false)
        set(v) = sp.edit().putBoolean("mirror_auto_rate", v).apply()

    /** 量到的語速（每秒幾個字的十倍；0 = 還沒量到）。 */
    var measuredRateX10: Int
        get() = sp.getInt("measured_rate_x10", 0)
        set(v) = sp.edit().putInt("measured_rate_x10", v).apply()

    /** 字幕模式：字幕上面那行小字顯示現在幾點幾分。 */
    var mirrorClock: Boolean
        get() = sp.getBoolean("mirror_clock", true)
        set(v) = sp.edit().putBoolean("mirror_clock", v).apply()

    /** 字幕模式用「一問一答」的排法（照 Hi Rokid 聊天的樣子）：你的話靠右暗色、Claude 的話靠左亮色、時間天氣在左下、電池在右下。 */
    var mirrorChatStyle: Boolean
        get() = sp.getBoolean("mirror_chat_style", true)
        set(v) = sp.edit().putBoolean("mirror_chat_style", v).apply()

    /** 口袋模式「還開著」的最後時間（毫秒）。開著時每隔幾秒更新；自己離開時歸零。App 被重啟（例如裝新版）後用它判斷要不要自己回口袋模式。 */
    /** 鏡片退下（點三下）的時間；0＝沒有退下。存著是為了 GlassTalk 被重啟後還記得。 */
    var parkedAt: Long
        get() = sp.getLong("parked_at", 0L)
        set(v) = sp.edit().putLong("parked_at", v).apply()

    var hushStream: Int
        get() = sp.getInt("hush_stream", -1)
        set(v) = sp.edit().putInt("hush_stream", v).apply()
    var hushSaved: Int
        get() = sp.getInt("hush_saved", -1)
        set(v) = sp.edit().putInt("hush_saved", v).apply()
    /** 0.99.70：上一次好好的通話音量（沒被點三下壓低的時候）；0＝還沒記過，就用最大。 */
    var callGood: Int
        get() = sp.getInt("call_good", 0)
        set(v) = sp.edit().putInt("call_good", v).apply()
    var hushMuted: Boolean
        get() = sp.getBoolean("hush_muted", false)
        set(v) = sp.edit().putBoolean("hush_muted", v).apply()

    var pocketAliveAt: Long
        get() = sp.getLong("pocket_alive_at", 0L)
        set(v) = sp.edit().putLong("pocket_alive_at", v).apply()

    /** 試驗：字幕改由眼鏡上的「設定小幫手」自己畫（不走 Hi Rokid 的官方畫面）。預設關；關著就跟以前一模一樣。 */
    var helperDraw: Boolean
        get() = sp.getBoolean("helper_draw", false)
        set(v) = sp.edit().putBoolean("helper_draw", v).apply()

    /** 鏡片上的卡片（天氣卡…）留幾秒自己收。10～600，預設 60。 */
    var lensCardSecs: Int
        get() = sp.getInt("lens_card_secs", 60).coerceIn(10, 600)
        set(v) = sp.edit().putInt("lens_card_secs", v.coerceIn(10, 600)).apply()

    /** 字幕模式：時間固定在鏡片右上角，不跟著字幕上下移。 */
    var mirrorClockPinned: Boolean
        get() = sp.getBoolean("mirror_clock_pinned", true)
        set(v) = sp.edit().putBoolean("mirror_clock_pinned", v).apply()

    /** 字幕模式：時間旁邊顯示現在的天氣。 */
    var mirrorWeather: Boolean
        get() = sp.getBoolean("mirror_weather", true)
        set(v) = sp.edit().putBoolean("mirror_weather", v).apply()

    /** 鏡腿操作：點一下鏡腿叫出字幕、滑一下翻看前面的話（要眼鏡的無線偵錯開著）。 */
    var templeOn: Boolean
        get() = sp.getBoolean("temple_on", true)
        set(v) = sp.edit().putBoolean("temple_on", v).apply()

    /** 眼鏡無線偵錯的「位址:連線埠」；留空就自己在區域網路裡找。 */
    var templeHost: String
        get() = sp.getString("temple_host", "") ?: ""
        set(v) = sp.edit().putString("temple_host", v.trim()).apply()

    /** 使用者自己按了「中斷眼鏡」。在他自己再按「連接眼鏡」之前，誰都不准自動連回去。 */
    var glassesOff: Boolean
        get() = sp.getBoolean("glasses_off", false)
        set(v) = sp.edit().putBoolean("glasses_off", v).apply()

    /** Claude 通話的麥克風是 GlassTalk 幫忙關的（連點三下退出時）。存起來，GlassTalk 重開也記得要幫忙開回去。 */
    var mutedByUs: Boolean
        get() = sp.getBoolean("muted_by_us", false)
        set(v) = sp.edit().putBoolean("muted_by_us", v).apply()

    /** 上一次連得上的位址，下次先試它。 */
    var templeLast: String
        get() = sp.getString("temple_last", "") ?: ""
        set(v) = sp.edit().putString("temple_last", v.trim()).apply()

    /** 眼鏡上一次的開機編號。不一樣就是重開過機，見 GlassBoot。 */
    var glassBootId: String
        get() = sp.getString("glass_boot_id2", "") ?: ""
        set(v) = sp.edit().putString("glass_boot_id2", v).apply()

    /** 配對不見的那個案子查過了沒（只查一次），見 GlassBoot。 */
    var glassCase: String
        get() = sp.getString("glass_case", "") ?: ""
        set(v) = sp.edit().putString("glass_case", v).apply()

    /** 手機有沒有「延長解鎖」查過了沒（只查一次），跟找到的那一頁。見 PhoneLook。 */
    var phoneCase: String
        get() = sp.getString("phone_case", "") ?: ""
        set(v) = sp.edit().putString("phone_case", v).apply()
    var trustPage: String
        get() = sp.getString("trust_page", "") ?: ""
        set(v) = sp.edit().putString("trust_page", v).apply()

    /** 做過的 Messenger 草稿編號，見 MsgDraft。 */
    /** Hi Rokid「顯示時長」設的毫秒數，從眼鏡的紀錄看到的，見 MsgLook.time。 */
    var boxMs: Long
        get() = sp.getLong("box_ms", 5_000L)
        set(v) = sp.edit().putLong("box_ms", v).apply()
    var gmsLook: String
        get() = sp.getString("gms_look", "") ?: ""
        set(v) = sp.edit().putString("gms_look", v).apply()
    var askOk: Boolean
        get() = sp.getBoolean("ask_ok", false)
        set(v) = sp.edit().putBoolean("ask_ok", v).apply()
    var msgLook: String
        get() = sp.getString("msg_look", "") ?: ""
        set(v) = sp.edit().putString("msg_look", v).apply()
    var probeLook: String
        get() = sp.getString("probe_look", "") ?: ""
        set(v) = sp.edit().putString("probe_look", v).apply()

    /** 正在錄鏡片的話是開始的時間，見 LensRec。 */
    var recSince: Long
        get() = sp.getLong("rec_since", 0L)
        set(v) = sp.edit().putLong("rec_since", v).apply()

    /** 0.99.76：眼鏡裡還有一段錄好的影片沒拿回來。第一次裝這一版當作有（12-30 17:21 那段）。 */
    var recWant: Boolean
        get() = sp.getBoolean("rec_want", true)
        set(v) = sp.edit().putBoolean("rec_want", v).apply()

    var draftDone: String
        get() = sp.getString("draft_done", "") ?: ""
        set(v) = sp.edit().putString("draft_done", v).apply()

    var msgDemo: String
        get() = sp.getString("msg_demo", "") ?: ""
        set(v) = sp.edit().putString("msg_demo", v).apply()
    /** 0.99.15：小幽靈示範過了沒（裝好後第一次截鏡片的時候跳一次，好確定畫對）。 */
    var ghostDemo: String
        get() = sp.getString("ghost_demo", "") ?: ""
        set(v) = sp.edit().putString("ghost_demo", v).apply()

    /** 控制中心裡有沒有「叫 Claude」那顆，見 HeyTile。 */
    var tileAdded: Boolean
        get() = sp.getBoolean("tile_added", false)
        set(v) = sp.edit().putBoolean("tile_added", v).apply()

    /** 最後一次看到 Claude 麥克風鈕的樣子跟時間（「1|毫秒」），跟鏡片上的麥克風畫對幾次、錯幾次（「對/錯」）。見 MicTruth。 */
    var micSeen: String
        get() = sp.getString("mic_seen", "") ?: ""
        set(v) = sp.edit().putString("mic_seen", v).apply()
    var micCount: String
        get() = sp.getString("mic_count", "") ?: ""
        set(v) = sp.edit().putString("mic_count", v).apply()

    /** 0.75.0：JJ 說了「靜音」，麥克風要一直關著，直到他說「收音」。GlassTalk 被重啟也要記得。 */
    var micHold: Boolean
        get() = sp.getBoolean("mic_hold", false)
        set(v) = sp.edit().putBoolean("mic_hold", v).apply()

    /**
     * 語音沒開的時候，也請小幫手一直聽「Hey Claude」。預設關著。
     * JJ 12-26 19:52 決定先不要：「你做回原本的样子好了啦。就是讲 Rocky 的先出来，然后我再说 Hey Cloud。」想試再從設定打開。
     */
    var restEar: Boolean
        get() = sp.getBoolean("rest_ear", false)
        set(v) = sp.edit().putBoolean("rest_ear", v).apply()

    /** 0.99.18：JJ 錄完同意加進去的唸法，一行一種「哪一句|聽到的音」。見 EarLearn。 */
    var earLearned: String
        get() = sp.getString("ear_learned", "") ?: ""
        set(v) = sp.edit().putString("ear_learned", v).apply()

    /** 0.99.45：練習是誰在念，見 EarWho。 */
    var earUsers: String
        get() = sp.getString("ear_users", "") ?: ""
        set(v) = sp.edit().putString("ear_users", v).apply()
    var earWho: String
        get() = sp.getString("ear_who", "") ?: ""
        set(v) = sp.edit().putString("ear_who", v).apply()
    var earOwner: String
        get() = sp.getString("ear_owner", "") ?: ""
        set(v) = sp.edit().putString("ear_owner", v).apply()

    /** 0.99.23：平常聽口令用哪一個模型。0＝原本的（在眼鏡裡），1＝第二個（在手機裡），2＝兩個都聽。JJ 自己在設定裡選，預設不變。 */
    var earModel: Int
        get() = sp.getInt("ear_model", 0).coerceIn(0, 2)
        set(v) = sp.edit().putInt("ear_model", v).apply()

    /** 0.99.31：教給第二個模型的，一行一種「哪一句|它聽成的字」。平常沒中的一行一種「次數|哪一句|字」。見 EarLearn。 */
    var ear2Learned: String
        get() = sp.getString("ear2_learned", "") ?: ""
        set(v) = sp.edit().putString("ear2_learned", v).apply()
    var ear2Near: String
        get() = sp.getString("ear2_near", "") ?: ""
        set(v) = sp.edit().putString("ear2_near", v).apply()
    /** 0.99.34：用講的練習時有疑慮的，等他看手機再決定。一行一種「哪一句|音」。 */
    var earWait: String
        get() = sp.getString("ear_wait", "") ?: ""
        set(v) = sp.edit().putString("ear_wait", v).apply()

    /** 0.99.26：小幫手怎麼知道有人在講話。0＝自動，1＝小模型優先，2＝小幫手優先。見 EarCut。 */
    var earCut: Int
        get() = sp.getInt("ear_cut", 0).coerceIn(0, 2)
        set(v) = sp.edit().putInt("ear_cut", v).apply()
    /** 0.99.53：開新對話以前那一個對話的標題，「回上一個對話」用。只留在手機裡，不寫進紀錄。 */
    var chatWas: String
        get() = sp.getString("chat_was", "") ?: ""
        set(v) = sp.edit().putString("chat_was", v).apply()
    /** 0.99.50：Claude 講話的聲音放大。0＝不加，1＝加一點，2＝加多一點。見 ClaudeLoud。 */
    var claudeLoud: Int
        get() = sp.getInt("claude_loud", 0).coerceIn(0, 2)
        set(v) = sp.edit().putInt("claude_loud", v).apply()
    var earCutLog: String
        get() = sp.getString("ear_cut_log", "") ?: ""
        set(v) = sp.edit().putString("ear_cut_log", v).apply()

    /** 0.99.21：平常用的時候很像口令、卻沒認到的音，一行一種「次數|音」。見 EarLearn.near。 */
    var earNear: String
        get() = sp.getString("ear_near", "") ?: ""
        set(v) = sp.edit().putString("ear_near", v).apply()

    /** 0.99.21：練習的成績簿，見 EarLearn.rows。前面十行是 12-28 早上兩輪的成績，從紀錄抄下來的（四周多吵那時候沒有記，寫 0）。 */
    var earLast: String
        get() = sp.getString("ear_rows", EAR_ROWS) ?: ""
        set(v) = sp.edit().putString("ear_rows", v).apply()
    private const val EAR_ROWS = "12-28 09:25|hey|4|5|-20|0\n12-28 09:25|mute|3|5|-24|0\n12-28 09:25|rec|1|5|-16|0\n12-28 09:25|pocket|5|5|-26|0\n12-28 09:26|send|5|5|-17|0\n" +
        "12-28 09:57|hey|5|5|-17|0\n12-28 09:57|mute|4|5|-24|0\n12-28 09:57|rec|5|5|-15|0\n12-28 09:58|pocket|5|5|-21|0\n12-28 09:58|send|5|5|-15|0"

    /** 0.79.0：停在別的 App 的時候說「靜音」，是從手機系統把麥克風關掉的。GlassTalk 被重啟也要記得開回來。 */
    var sysMuted: Boolean
        get() = sp.getBoolean("sys_muted", false)
        set(v) = sp.edit().putBoolean("sys_muted", v).apply()

    /** 用 root 讀 Hi Rokid 寫在系統紀錄裡的眼鏡電量和充電狀態（比藍牙的數字準）。 */
    var rootBattery: Boolean
        get() = sp.getBoolean("root_battery", true)
        set(v) = sp.edit().putBoolean("root_battery", v).apply()

    /** 天氣跟著手機的大概位置走；關掉就用下面那格固定的地點。 */
    var weatherAuto: Boolean
        get() = sp.getBoolean("weather_auto", true)
        set(v) = sp.edit().putBoolean("weather_auto", v).apply()

    /** 上一次定到的大概位置（緯度,經度，取到小數兩位，約一公里）。還沒定到過是空的。 */
    var weatherAutoPlace: String
        get() = sp.getString("weather_auto_place", "") ?: ""
        set(v) = sp.edit().putString("weather_auto_place", v).apply()

    /** 天氣要查哪裡：緯度,經度（預設基隆）。 */
    var weatherPlace: String
        get() = sp.getString("weather_place", "25.13,121.74") ?: "25.13,121.74"
        set(v) = sp.edit().putString("weather_place", v.trim()).apply()

    /** 使用者按了「讓 Claude 看懂畫面」之後，到這個時間點為止紀錄會多記文字開頭。 */
    var logSnippetsUntil: Long
        get() = sp.getLong("log_snippets_until", 0L)
        set(v) = sp.edit().putLong("log_snippets_until", v).apply()

    /** 現在是否要在紀錄裡多記每段文字的開頭（設定裡長期打開，或剛按過那顆按鈕）。 */
    fun snippetsOn(): Boolean = logSnippets || System.currentTimeMillis() < logSnippetsUntil

    var speechRate: Float
        get() = sp.getFloat("speech_rate", 1.0f).coerceIn(0.5f, 2.0f)
        set(v) = sp.edit().putFloat("speech_rate", v.coerceIn(0.5f, 2.0f)).apply()

    var customPrompt: String
        get() = sp.getString("prompt", DEFAULT_PROMPT) ?: DEFAULT_PROMPT
        set(v) = sp.edit().putString("prompt", v).apply()

    var token: String
        get() = sp.getString("rokid_token", "") ?: ""
        set(v) = sp.edit().putString("rokid_token", v).apply()

    /** 依目前模式組出給 Claude 的系統提示。 */
    fun systemPrompt(): String {
        val m = mode
        val lang = m.langName ?: return customPrompt.ifBlank { DEFAULT_PROMPT }
        return "你是透過智慧眼鏡陪使用者練習${lang}會話的夥伴。使用者會用中文說話。" +
            "每一輪請固定輸出三行，每行都是完整的一句：\n" +
            "第一行：把使用者剛剛那句話翻成自然、口語的${lang}，讓他知道這句話用${lang}怎麼說。\n" +
            "第二行：扮演對話的另一方（例如店員、櫃檯人員、朋友，依情境判斷），" +
            "用${lang}自然地回應他，一到兩句，難度適合初學者。\n" +
            "第三行：用繁體中文寫出第二行的意思。\n" +
            "不要加「第一行」之類的標籤，不要使用 Markdown、括號註解、羅馬拼音、表情符號。" +
            "如果使用者明確用中文問你文法或單字問題，就改用繁體中文簡短回答。"
    }
}
