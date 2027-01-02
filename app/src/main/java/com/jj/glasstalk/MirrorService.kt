package com.jj.glasstalk

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView

/** 鏡像模式給手機畫面看的狀態。只在主執行緒讀寫。 */
object MirrorState {
    /** 無障礙服務目前有沒有在跑。 */
    var active = false

    /** 有沒有看過 Claude App 的畫面。 */
    var sawClaude = false

    /** 最近一次送到鏡片的文字。 */
    var lastText = ""

    /** 最近一次掃到幾段文字（診斷用）。 */
    var lastCount = 0

    /** 收到幾次 Claude App 的畫面變化（診斷用）。 */
    var events = 0

    /** 最近一次畫面變化來自哪個 App（診斷用，只記名稱，不讀內容）。 */
    var lastPackage = ""

    /** 認到的 Claude App 套件名稱。 */
    var claudePackage = ""

    /** 最近一次掃描卡在哪一步（診斷用）。 */
    var lastIssue = ""

    fun diagnostics(): String =
        "服務=${if (active) "開" else "關"} 事件=$events 文字=$lastCount" +
            (if (lastPackage.isNotEmpty()) " 畫面=$lastPackage" else "") +
            (if (lastIssue.isNotEmpty()) " 狀況=$lastIssue" else "")

    var listener: (() -> Unit)? = null

    fun changed() {
        listener?.invoke()
    }
}

/**
 * Claude 鏡像：讀 Claude App 畫面上剛出現或剛變動的文字，顯示在鏡片上。
 *
 * 對話本身完全在 Claude App 裡進行（用訂閱，不經過 API）。這裡只負責顯示。
 * 做法是每次畫面有變化就把看得到的文字掃一遍，和上一次比對，
 * 取「新出現或內容變了」的最後一段，也就是正在長出來的那則訊息。
 */
class MirrorService : AccessibilityService() {

    companion object {
        /** 0.86.6：通知上「叫 Claude」那顆按鈕按下去要做的事。服務在的時候才有。 */
        @Volatile var onButton: (() -> Unit)? = null
        /** 常駐通知重貼一次（控制中心的按鈕加進去之後，通知上就不用再問了）。 */
        @Volatile var onNote: (() -> Unit)? = null
        private const val ACT_MIC = "com.jj.glasstalk.MIC"
        /** 給控制中心那顆麥克風用：現在的狀態、按下去要做的事。 */
        @Volatile var micNow = MicTruth.Show.NONE
        @Volatile var onMic: (() -> Unit)? = null

        /** Claude App 的套件名稱開頭。只處理這個開頭的 App，其他 App 的事件直接丟掉。 */
        private const val CLAUDE_PKG_PREFIX = "com.anthropic"
        private const val SCAN_DELAY_MS = 250L
        private const val RECONNECT_INTERVAL_MS = 10_000L
        private const val MAX_NODES = 3000
        private const val STATUS = "Claude 鏡像"
        private const val SENTENCE_ENDS = "。！？!?\n"
        private const val REGION_MAX_CHARS = 160
        private const val POCKET_ONLY_BLANK = "\u0001pocket-only"
        private const val KIND_CLAUDE = 0
        private const val KIND_USER = 1
        private const val KIND_STEP = 2
        private const val KIND_HIDDEN = 3
        private const val SENTENCE_BREAKS = "。！？，、；：\n.!?,;"
        private const val POCKET_HINT = "口袋模式\n長按兩秒解除"
        private const val POCKET_DIM = 0xFF303030.toInt()
        private const val POCKET_LIT = 0xFF8A8A8A.toInt()
        private const val MS_PER_CHAR = 220L
        private const val MIN_PAGE_MS = 2500L

        /** 這麼短、又重複出現的字，當成畫面上的狀態標籤（聆聽中、思考中…），不當成對話。 */
        private const val LABEL_MAX_CHARS = 16
        private const val HISTORY_MAX = 600

        /** 超過這個長度的一段字不當字幕（語音對話每段都很短）。 */
        private const val BLOCK_MAX_CHARS = 1200

        /** 隔這麼久才來的字，算新的一批。 */
        /** 這麼久沒有新的字，下一次來的就當成全新的一段。 */
        private const val STALE_QUEUE_MS = 20_000L
        private const val COLUMN_CLAUDE = 0
        private const val COLUMN_USER = 1
        private const val COLUMN_OTHER = 2
        private const val COLUMN_TOLERANCE = 4

        /** 這麼久沒有新的字，就不再硬撐著螢幕。 */
        private const val SCREEN_HOLD_IDLE_MS = 180_000L
        private const val SNAPSHOT_INTERVAL_MS = 15_000L
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val WATCH_INTERVAL_MS = 2_000L
        private const val SYS_COVER_HOLD_MS = 15_000L
        private const val CALL_END_HOLD_MS = 20_000L
        private const val OFF_SCREEN_HINT_MS = 4_000L

        /** 就算系統沒通知畫面有變，也每隔這麼久自己去看一次。 */
        private const val POLL_INTERVAL_MS = 1_200L

        /** Claude App 這麼久沒動靜，就不再主動去看，省電。 */
        private const val POLL_ACTIVE_WINDOW_MS = 600_000L
        private const val POCKET_EXIT_HOLD_MS = 2_000L

        /** 口袋模式這麼久沒有新的字就自動解除，讓螢幕可以正常關掉。 */
        private const val POCKET_IDLE_MS = 600_000L

        /** 使用者有沒有在系統設定裡把這個服務打開。 */
        fun isEnabled(context: Context): Boolean {
            val me = ComponentName(context, MirrorService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var scanPosted = false
    private var previous: Set<String> = emptySet()
    private var primed = false
    private var lastConnectAt = 0L

    private val scanRunnable = Runnable {
        scanPosted = false
        try {
            scan()
        } catch (t: Throwable) {
            // 畫面剛好在切換時節點可能失效，下一次事件再掃就好
            issue("掃描出錯 ${t.javaClass.simpleName}")
        }
    }

    private fun issue(text: String) {
        if (MirrorState.lastIssue == text) return
        DiagLog.add("鏡像", "狀況：$text")
        MirrorState.lastIssue = text
        MirrorState.changed()
    }

    /** 認到 Claude App 之後，請系統之後只送它的事件過來。 */
    private fun narrowTo(pkg: String) {
        try {
            val info = serviceInfo ?: return
            // 0.90.1：12-27 15:29 JJ 手機上多了一個 Anthropic 的 App（com.anthropic.aibo）。先看到它，就只收它的，Claude 那邊的字全都不來了。
            // 所以 Claude 永遠要在裡面
            info.packageNames = setOf("com.anthropic.claude", pkg).toTypedArray()
            serviceInfo = info
        } catch (_: Throwable) {
        }
    }

    /** 找出 Claude App 的視窗。語音通話時它不一定是系統認定的「作用中視窗」，所以也逐一找。 */
    private var quietScan = false
    private var lastClaudeEventAt = 0L
    private var screenOn = true

    /**
     * 使用者發現：螢幕關掉再開之後字會卡住，要切到別的畫面再回來才恢復。
     * 看起來是螢幕重開後系統沒有再通知畫面變化。所以不只等通知，也定時自己去讀。
     */
    private val pollRunnable = object : Runnable {
        override fun run() {
            val nowPoll = System.currentTimeMillis()
            if (lastPollAt != 0L && nowPoll - lastPollAt > 8_000L && screenOn) {
                DiagLog.add("鏡像", "定時檢查停了 ${(nowPoll - lastPollAt) / 1000} 秒才又跑到（這段時間 App 被手機停住）")
            }
            lastPollAt = nowPoll
            val recent = System.currentTimeMillis() - lastClaudeEventAt < POLL_ACTIVE_WINDOW_MS
            // 剛啟動時還沒收過 Claude 的動靜，但只要手機正在語音通話中，也要去看
            if (screenOn && (recent || talking()) && !scanPosted) {
                quietScan = true
                try {
                    scan()
                    fixMuteIfCrossed()
                    noteMicState()
                } catch (_: Throwable) {
                } finally {
                    quietScan = false
                }
            }
            main.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    /** 螢幕重開或解鎖後：丟掉系統暫存的舊畫面資料，把鏡片上的字重送，再馬上讀一次。 */
    private fun onScreenBack() {
        screenOn = true
        needPrime = true
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                clearCache()
            } catch (_: Throwable) {
            }
        }
        lastClaudeEventAt = System.currentTimeMillis()
        GlassesLink.resend()
        main.postDelayed({
            try {
                scan()
            } catch (_: Throwable) {
            }
        }, 600L)
    }

    // 0.99.55：平常只認 Claude。說了「打開 ChatGPT」以後，字幕、口袋模式、口令看的「那個 App」就換成 ChatGPT，直到說「Hey Claude」或它的語音停了
    @Volatile private var gptOn = false
    // 0.99.83（JJ 01-02 15:34「然後我想加入 Hey Muse」）：除了 ChatGPT 再加 Muse。下面名字是 gpt 開頭的，都是「不是 Claude 的那一個」，現在是哪一個看 pal
    private class Pal(val name: String, val pkg: String)
    private val GPT = Pal("ChatGPT", "com.openai.chatgpt")
    private val MUSE = Pal("Muse", "com.facebook.aura")
    @Volatile private var pal = GPT
    private val isMuse get() = pal === MUSE
    private fun talkPkg(p: CharSequence?): Boolean { val t = p?.toString() ?: return false; return if (gptOn) t == pal.pkg else t.startsWith(CLAUDE_PKG_PREFIX) }

    private fun findClaudeRoot(): AccessibilityNodeInfo? {
        val active = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (talkPkg(active?.packageName)) return active
        try {
            for (window in windows) {
                val root = window.root ?: continue
                if (talkPkg(root.packageName)) return root
            }
        } catch (_: Throwable) {
        }
        // 最後一招：從剛剛那次畫面變化的來源往上爬到最上層
        val fallback = sourceRoot
        if (fallback != null) {
            try {
                if (fallback.refresh() && talkPkg(fallback.packageName)) {
                    return fallback
                }
            } catch (_: Throwable) {
            }
        }
        if (!quietScan) logWindowsOnce(active) else logQuietMiss(active)
        return null
    }

    private var lastQuietMissAt = 0L
    private var offScreenSince = 0L

    // 0.64.1：口袋模式中，手機系統自己的畫面（com.android.systemui）暫時把 Claude 蓋住，不算「離開 Claude App」。
    // 12-25 實際遇到：插上充電線，系統跳全螢幕充電動畫約 9 秒，那幾秒看不到 Claude 的視窗，
    // 舊規則立刻解除口袋模式；JJ 設的是「只在口袋模式顯示字幕」，所以鏡片跟著空掉，而且不會自己回來。
    // 手機放口袋裡接行動電源就會這樣，他不會知道為什麼字幕斷了。
    // 現在：在口袋模式、還在語音通話中、蓋上來的是系統畫面 → 最多撐 15 秒。Claude 回來就當沒事；超過才照舊離開。
    // 自己切去別的 App、掛掉通話、長按解除、螢幕被關掉，都不受這條影響，照舊馬上離開。
    private var sysCoverSince = 0L
    private var phoneHoldNoted = false
    private var callEndedAt = 0L
    private var micOnAtRing = false
    private var lastPhoneKeyAt = 0L
    private fun systemCoverHold(): Boolean {
        if (pocketView == null) { sysCoverSince = 0L; phoneHoldNoted = false; return false }
        // 0.68.0：我們自己去選照片的那幾秒，也不算離開 Claude
        if ((PhotoAttach.holding() || MsgDraft.holding())) { sysCoverSince = 0L; return true }
        // 0.66.0：一般電話進來、講電話、剛掛掉的那 20 秒，蓋在 Claude 上面的是來電／通話畫面或系統畫面，
        // 一樣不算「離開 Claude App」。12-25 實測：電話一結束口袋模式就被踢掉，鏡片空掉，要自己再進一次。
        if (GlassesLink.callShowing() || System.currentTimeMillis() - callEndedAt < CALL_END_HOLD_MS) {
            if (!phoneHoldNoted) {
                phoneHoldNoted = true
                DiagLog.add("口袋", "電話進來／講電話／剛掛掉：口袋模式先撐著（掛掉後最多再撐 ${CALL_END_HOLD_MS / 1000} 秒）")
            }
            sysCoverSince = 0L
            return true
        }
        phoneHoldNoted = false
        val pkg = try { rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
        if (pkg != "com.android.systemui" || !talking()) { sysCoverSince = 0L; return false }
        val now = System.currentTimeMillis()
        if (sysCoverSince == 0L) {
            sysCoverSince = now
            DiagLog.add("口袋", "系統畫面暫時蓋住 Claude（像充電動畫），還在通話中：口袋模式先撐著，最多 ${SYS_COVER_HOLD_MS / 1000} 秒")
            return true
        }
        if (now - sysCoverSince <= SYS_COVER_HOLD_MS) return true
        DiagLog.add("口袋", "系統畫面蓋了超過 ${SYS_COVER_HOLD_MS / 1000} 秒，當成真的離開")
        sysCoverSince = 0L
        return false
    }
    private var hintShown = false

    private fun audioMode(): Int = try {
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode
    } catch (_: Throwable) {
        -1
    }

    /** 手機是不是正在語音通話（Claude 的語音對話會讓手機進入通話音訊模式）。 */
    private fun callActive(): Boolean {
        val mode = audioMode()
        return mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL
    }

    /**
     * 跟 Claude 的語音開著沒（0.84.0）。以前只看聲音模式是不是「通話」，可是 Claude 的聲音出口走「Glasses」那條的時候，
     * 聲音模式是「一般」，語音照樣開著。所以再加一條：Claude 畫面上看得到麥克風鈕，之後聲音一直沒斷。
     */
    private fun talking(): Boolean = callActive() || AwayEar.voice

    /** 有沒有 App 正在收音（只看有沒有，聽不到內容）。Claude 的聲音走「Glasses」那條時，靠這個知道語音還沒停。 */
    private fun someoneRecording(): Boolean = try {
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager).activeRecordingConfigurations.any {
            it.clientAudioSource == android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION ||
                it.clientAudioSource == android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION ||
                it.clientAudioSource == android.media.MediaRecorder.AudioSource.MIC
        }
    } catch (_: Throwable) { false }

    /**
     * 語音對話在進行，但手機畫面不在 Claude App：這時讀不到字。
     * 與其讓鏡片停在舊的字，不如直接在鏡片上說清楚要做什麼。
     */
    private fun hintIfTalkingOffScreen() {
        val now = System.currentTimeMillis()
        if (offScreenSince == 0L) offScreenSince = now
        if (hintShown || now - offScreenSince < OFF_SCREEN_HINT_MS) return
        val talking = talking() || now - lastClaudeEventAt < 20_000L
        if (!talking || !screenOn || TalkState.running) return
        hintShown = true
        // 使用者說這個提示不用了：離開 Claude App 就把鏡片清空，回來自動接上
        DiagLog.add("鏡像", "手機畫面不在 Claude App，鏡片清空（回到 Claude App 會自動接上）。音訊模式=${audioMode()}")
        lastRegionBody = ""
        regionHidden = false
        transcriptShown = ""
        transcriptHidden = false
        GlassesLink.setStatusAndBody("", "")
    }

    // ── 手機上「會影響鏡像」的操作，記進診斷紀錄：切到哪個 App、音量變動。只記 App 名稱，別的 App 裡面的內容完全不讀。 ──
    private var lastForeground = ""
    private val foregroundWatch = object : Runnable {
        override fun run() {
            try {
                if (screenOn) {
                    val pkg = rootInActiveWindow?.packageName?.toString().orEmpty()
                    if (pkg.isNotEmpty() && pkg != lastForeground) {
                        lastForeground = pkg
                        val label = try {
                            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
                        } catch (_: Throwable) { "" }
                        val what = when {
                            pkg.startsWith(CLAUDE_PKG_PREFIX) -> "Claude App"
                            pkg == packageName -> "GlassTalk"
                            label.isNotEmpty() -> "$label（$pkg）"
                            else -> pkg
                        }
                        DiagLog.add("手機", "畫面最前面換成：$what" + (if (pkg == "android") "，上面寫：" + coverText() else ""))
                        if (PhoneLook.reading() && (pkg == "com.android.settings" || pkg == "com.google.android.gms"))
                            for (d in longArrayOf(1_500L, 6_000L, 14_000L)) main.postDelayed({ val t = settingsLabels(); if (t != lastLabels) { lastLabels = t; DiagLog.add("解鎖", "這一頁上的字：$t") } }, d)
                        if (PhoneLook.watching() && pkg.startsWith(CLAUDE_PKG_PREFIX)) PhoneLook.stateLater("回到 Claude")
                    }
                    if (!gptOn && (pkg == GPT.pkg || pkg == MUSE.pkg)) gptAdopt(if (pkg == GPT.pkg) GPT else MUSE)
                }
            } catch (_: Throwable) {
            }
            main.postDelayed(this, 2000L)
        }
    }

    private var lastNet = ""
    private fun noteNet(what: String) {
        if (what == lastNet) return
        lastNet = what
        DiagLog.add("手機", "網路：$what")
    }
    private val netCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
            val kind = when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "行動網路"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                else -> "其他"
            }
            val ok = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            noteNet("現在用 $kind" + if (ok) "（連得上網）" else "（連著，但系統還沒確認上得了網）")
        }
        override fun onLost(network: android.net.Network) {
            noteNet("斷線了（目前沒有網路）")
        }
    }
    private var lastRec = ""
    private val recCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<android.media.AudioRecordingConfiguration>?) {
            val list = configs ?: emptyList()
            val what = if (list.isEmpty()) "沒有 App 在收音" else list.joinToString("；") { c ->
                val src = when (c.clientAudioSource) {
                    android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "通話收音"
                    android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION -> "語音辨識收音"
                    android.media.MediaRecorder.AudioSource.MIC -> "一般收音"
                    else -> "收音（來源 ${c.clientAudioSource}）"
                }
                src + (if (c.isClientSilenced) "，被系統消音了" else "，正常") + "，從" + AudioSnap.deviceName(c.audioDevice)
            }
            if (what == lastRec) return
            lastRec = what
            DiagLog.add("麥克風", "系統說：${list.size} 個在收音。$what")
        }
    }

    private val commDeviceListener = AudioManager.OnCommunicationDeviceChangedListener { d ->
        DiagLog.add("手機", "通話的聲音出口換成：" + AudioSnap.deviceName(d))
        ClaudeLoud.changed(this)
    }
    private val audioModeListener = AudioManager.OnModeChangedListener { mode ->
        DiagLog.add("手機", "聲音模式變成：" + AudioSnap.modeName(mode))
        GlassesLink.onAudioModeChanged()
        onModeForPhoneCall(mode)
        ClaudeLoud.changed(this, if (mode == AudioManager.MODE_IN_COMMUNICATION) 2_500L else 200L)
        if (hushRedoStream >= 0) main.postDelayed({ redoHushRestore() }, 2500L)
        if (mode == AudioManager.MODE_IN_COMMUNICATION) main.postDelayed({ fixLowCall() }, 3_000L)
    }

    // 0.65.0 來電時讓開鏡片，改成也看「聲音模式」。
    // 12-25 實測：電話響了，系統的「電話狀態」廣播沒有送到 GlassTalk（紀錄裡沒有任何［來電］那一行），
    // 所以 12-23 做的「來電就把鏡片還給 Rokid」根本沒啟動：鏡片停在我們的畫面，鏡腿的點擊也被我們收走，JJ 接不了電話。
    // 但同一時間「聲音模式變成：響鈴中」有收到。所以現在：
    //   響鈴中 → 把我們的畫面收起來，鏡片跟鏡腿都還給 Rokid（跟點三下退下一樣是收畫面，但不動麥克風跟音量，免得電話變小聲）
    //   一般電話通話中 → 繼續讓開
    //   回到一般／網路語音通話（＝電話結束，Claude 的通話接回來）→ 1.5 秒後自己把字幕放回來（JJ：回來不用他點）
    // 還分不出來的：LINE 那種網路電話接起來之後，聲音模式跟 Claude 的通話是同一種，會被當成電話結束、字幕提早回來。
    private var ringSeen = false
    private fun onModeForPhoneCall(mode: Int) {
        when (mode) {
            AudioManager.MODE_RINGTONE -> {
                if (!Prefs.mirrorTranscript || TalkState.running) return
                ringSeen = true
                main.removeCallbacks(callEnd)
                if (!GlassesLink.callShowing()) {
                    micOnAtRing = GlassesLink.micOn && !GlassesLink.parked
                    DiagLog.add("來電", "聲音模式是響鈴中：鏡片跟鏡腿讓給 Rokid（電話狀態廣播沒先到，靠這條）")
                    GlassesLink.setCall("來電")
                }
            }
            AudioManager.MODE_IN_CALL -> {
                if (GlassesLink.callShowing()) {
                    ringSeen = true
                    main.removeCallbacks(callEnd)
                    DiagLog.add("來電", "電話接起來了：繼續讓開，等講完")
                }
            }
            else -> {
                if (ringSeen) {
                    ringSeen = false
                    main.postDelayed({ endCall("電話結束（聲音模式回到${AudioSnap.modeName(mode)}）") }, 1500L)
                }
            }
        }
    }

    private val lastVolume = HashMap<Int, Int>()
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val stream = intent?.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) ?: return
            val value = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
            val prev = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
            if (value < 0 || lastVolume[stream] == value) return
            lastVolume[stream] = value
            if (prev == value) return
            val name = when (stream) {
                0 -> "通話"
                3 -> "媒體"
                6 -> "藍牙通話"
                2 -> "鈴聲"
                4 -> "鬧鐘"
                5 -> "通知"
                else -> return
            }
            DiagLog.add("手機", "音量變了：$name $prev → $value")
        }
    }

    /** 定時檢查時讀不到 Claude 畫面：每半分鐘記一次當時手機前景是什麼，用來查「卡住」到底卡在哪。 */
    private fun logQuietMiss(active: AccessibilityNodeInfo?) {
        val now = System.currentTimeMillis()
        if (now - lastQuietMissAt < HEARTBEAT_INTERVAL_MS) return
        lastQuietMissAt = now
        val sb = StringBuilder("定時檢查讀不到 Claude 畫面。前景=").append(active?.packageName ?: "無")
        try {
            val list = windows
            sb.append(" 視窗數=").append(list.size)
            for (window in list.take(8)) {
                sb.append(" [型別").append(window.type).append(' ')
                    .append(window.root?.packageName ?: "無內容").append(']')
            }
        } catch (_: Throwable) {
        }
        sb.append(" 距上次 Claude 動靜=")
            .append(if (lastClaudeEventAt == 0L) "從未" else "${(now - lastClaudeEventAt) / 1000}秒")
        sb.append(" 通話中=").append(callActive()).append(" 音訊模式=").append(audioMode())
        DiagLog.add("鏡像", sb.toString())
    }

    private var sourceRoot: AccessibilityNodeInfo? = null
    private var lastWindowLogAt = 0L

    private fun topOf(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = node ?: return null
        var hops = 0
        while (hops < 60) {
            val parent = try {
                current.parent
            } catch (_: Throwable) {
                null
            } ?: break
            current = parent
            hops++
        }
        return current
    }

    /** 找不到 Claude 視窗時，記下系統給了哪些視窗，方便之後判斷原因。 */
    private fun logWindowsOnce(active: AccessibilityNodeInfo?) {
        val now = System.currentTimeMillis()
        if (now - lastWindowLogAt < SNAPSHOT_INTERVAL_MS) return
        lastWindowLogAt = now
        val sb = StringBuilder("找不到 Claude 視窗。作用中=").append(active?.packageName ?: "無")
        try {
            val list = windows
            sb.append(" 視窗數=").append(list.size)
            for (window in list.take(8)) {
                sb.append(" [型別").append(window.type).append(' ')
                    .append(window.root?.packageName ?: "無內容").append(']')
            }
        } catch (t: Throwable) {
            sb.append(" 讀視窗清單出錯 ").append(t.javaClass.simpleName)
        }
        sb.append(" 來源=").append(if (sourceRoot == null) "無" else "有")
        DiagLog.add("鏡像", sb.toString())
    }

    /**
     * 掛一則常駐通知，把鏡像變成「前景服務」。
     * 診斷紀錄顯示：手機一離開 Claude App，GlassTalk 大約一秒後就整個停住——連每 1.2 秒一次的定時檢查都沒跑，
     * 要等你打開 GlassTalk 那一刻才又動起來。這是小米會把背景 App 凍住的樣子。
     * 被凍住的時候回到 Claude，鏡像收不到畫面變化，字幕和口袋按鈕就都不出來。
     * 有常駐通知的 App 手機不會凍。
     */
    private var noted = false
    private fun keepAlive() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            // 0.86.6（JJ 12-27 12:30「這通知可以一直擺在最上面那一欄嗎，像現在 Claude 就被擺在最上面」）：
            // Android 只把「有底色的前景服務通知」排到最上面一區，而且重要性不能是最低。舊的類別是最低，建好之後程式不能調高，所以換一個新的。
            // 不出聲、不震動、不跳出來，也註明不要轉到眼鏡這類別的裝置。
            nm.createNotificationChannel(
                android.app.NotificationChannel("mirror_top", "叫 Claude 的按鈕（常駐）", android.app.NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(false)
                    setShowBadge(false)
                }
            )
            val open = android.app.PendingIntent.getActivity(
                this, 10, Intent(this, MainActivity::class.java),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            // 0.86.6（JJ 12-27 12:28「你在這個做一個按鈕，就像 Hey Claude 一樣」）：點通知、或點「叫 Claude」，跟說「Hey Claude」做同樣的事
            val hey = android.app.PendingIntent.getActivity(
                this, 11, Intent(this, HeyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            val add = android.app.PendingIntent.getActivity(
                this, 13, Intent(this, AddTileActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = android.app.Notification.Builder(this, "mirror_top")
                .setSmallIcon(R.drawable.ic_stat_talk)
                .setContentTitle("Claude 鏡像待命中")
                .setContentText(when (micShown) {
                    MicTruth.Show.ON -> "Claude 有在聽"
                    MicTruth.Show.OFF -> "靜音中，Claude 聽不到"
                    MicTruth.Show.NONE -> "點一下＝Hey Claude（開語音、進口袋模式）"
                })
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setLocalOnly(true)
                .setShowWhen(false)
                .setColor(0xFF1F5B3A.toInt())
                .setColorized(true)
                .setForegroundServiceBehavior(android.app.Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(hey)
                // 語音開著才有這一顆：照現在的狀態，寫「靜音」或「收音」
                .apply {
                    if (micShown != MicTruth.Show.NONE) addAction(android.app.Notification.Action.Builder(null, if (micShown == MicTruth.Show.ON) "靜音" else "收音",
                        android.app.PendingIntent.getBroadcast(this@MirrorService, 14, Intent(ACT_MIC).setPackage(packageName),
                            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)).build())
                }
                .addAction(android.app.Notification.Action.Builder(null, "叫 Claude", hey).build())
                .addAction(android.app.Notification.Action.Builder(null, "打開 GlassTalk", open).build())
                .apply { if (!Prefs.tileAdded) addAction(android.app.Notification.Action.Builder(null, "放進控制中心", add).build()) }
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(4102, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(4102, n)
            }
            try { nm.deleteNotificationChannel("mirror_keep") } catch (_: Throwable) {}
            if (!noted) { noted = true; DiagLog.add("鏡像", "常駐通知已掛上（防止手機凍住 GlassTalk）") }
        } catch (t: Throwable) {
            DiagLog.add("鏡像", "常駐通知掛不上：${t.javaClass.simpleName} ${(t.message ?: "").take(80)}")
        }
    }

    /** 定時檢查如果隔了很久才又跑到，代表這段時間 App 被手機停住了，記下來。 */
    private var lastPollAt = 0L

    override fun onServiceConnected() {
        startSoundWatch()
        super.onServiceConnected()
        MirrorState.active = true
        PhotoAttach.service = this
        PhotoVoice.onNote = { main.post { try { showTranscript() } catch (_: Throwable) {} } }
        PhotoVoice.claudeReady = { screenOn && claudeOnScreen() }
        LensVoice.onLeave = { main.post { voiceLeave() } }
        LensVoice.cutOk = { RokidTurn.justWoke() }
        LensVoice.onPair = { main.post { DiagLog.add("配對", if (HelperLink.pair()) "已請眼鏡自己打開配對碼那一頁" else "小幫手沒連著，沒辦法自己配") ; Temple.expectPair() } }
        HelperLink.onEar = { main.post { voiceBack() } }
        onButton = { main.post { buttonHey() } }
        onNote = { main.post { keepAlive() } }
        onMic = { main.post { buttonMic() } }
        try { restoreMic() } catch (_: Throwable) {}
        HelperLink.onRec = { main.post { voiceUnmute("收音") } }
        HelperLink.wantEar = { GlassesLink.parked || Prefs.micHold || AwayEar.on || RestEar.on }
        HelperLink.onCmd = { c -> main.post { helperCmd(c) } }
        main.removeCallbacks(awayWatch)
        main.postDelayed(awayWatch, 1500L)
        LensVoice.onMute = { main.post { voiceMute() } }
        LensVoice.onPocket = { main.post { voicePocket() } }
        LensVoice.onTrain = { w -> main.post { voiceTrain(w) } }
        LensVoice.onChat = { back -> main.post { if (gptOn && isMuse) museChat(back) else if (gptOn) gptLeave(if (back) "回上一個對話" else "開新對話") else newChat(back) } }
        LensVoice.onGpt = { main.post { openGpt(GPT) } }
        LensVoice.onMuse = { main.post { openGpt(MUSE) } }
        LensVoice.onHey = { main.post { ghostCall() } }
        RokidTurn.leave = { rokidLeave() }
        RokidTurn.back = { rokidBack() }
        RokidTurn.onPhone = { val m = audioMode(); m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_RINGTONE }
        LensVoice.onChange = { main.post { try { showTranscript() } catch (_: Throwable) {} } }
        EarTeach.begin = { teachBegin() }
        EarTeach.end = { teachEnd() }
        // 0.99.22：第二個模型只下載一次（JJ 說好才裝這一版的），開機的事忙完再抓
        main.postDelayed({ Ear2.fetch(applicationContext) }, 45_000L)
        DiagLog.add("鏡像", "無障礙服務已啟動")
        PhoneLook.check(applicationContext)
        LensRec.say = { t -> main.post { try { android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {} } }
        LensVoice.onRec = { on ->
            if (on) { LensRec.start(applicationContext); claudePocket("錄鏡片") }
            else if (LensRec.since == 0L) { DiagLog.add("錄鏡片", "現在沒有在錄；看看眼鏡裡有沒有上次沒拿到的"); LensRec.pick(applicationContext) }
            else LensRec.stop(applicationContext)
        }
        LensRec.resume(applicationContext)
        if (Prefs.recWant) main.postDelayed({ LensRec.pick(applicationContext) }, 25_000L)
        ProbeLook.once(applicationContext)
        MsgLook.once(applicationContext)
        LensVoice.onAsk = { main.post { if (pocketView == null) { askWhenBack = System.currentTimeMillis(); claudePocket("傳訊息") } else MsgDraft.ask(System.currentTimeMillis()) } }
        MsgTalk.go = { j -> startDraft(j) }
        LensVoice.onMessenger = { main.post { openMessenger("用講的") } }
        // 只這一次：JJ 14:12「我畫面開著，你試試吧，我現在畫面放在桌面上」
        if (Prefs.msgDemo != "1227m") { Prefs.msgDemo = "1227m"; main.postDelayed({ openMessenger("裝好之後示範一次") }, 6_000L) }
        keepAlive()
        // 0.62.2：重啟前是退下的（12 小時內），就繼續退下：鏡片不搶回來，聲音、麥克風也維持退下時的樣子。
        val pAt = Prefs.parkedAt
        if (pAt > 0L && System.currentTimeMillis() - pAt < 12 * 3600_000L) {
            GlassesLink.restoreParked()
            // 重啟的時候系統麥克風會先開回來（不能留著），人還在 Rokid 那邊就再關回去
            main.postDelayed({ if (GlassesLink.parked && !(screenOn && claudeOnScreen())) shutMic("讀不到", "GlassTalk 被重啟，人還在 Rokid 那邊") }, 1500L)
        }
        // 0.60.4：上次被重啟前如果把 Claude 的聲音壓小了還沒還原，現在補還原——只在「不是退下」的時候。
        if (hushStream >= 0 && !GlassesLink.parked) main.postDelayed({
            if (hushStream >= 0 && !GlassesLink.parked) DiagLog.add("鏡腿", "被重啟前壓小的聲音還沒還原，現在補：" + hushClaude(false))
        }, 3000L)
        maybeResumePocket()
        Temple.onKey = { key -> main.post { onTempleKey(key) } }
        Temple.onState = { main.post { GlassesLink.setTemple(Temple.connected) } }
        GlassesBattery.onPlugChanged = { main.post { batteryPeek() } }
        Temple.start(this)
        // 試驗：字幕改由小幫手畫（設定裡沒打開就完全不啟動）
        HelperLink.onKey = { key -> Temple.fromHelperLink(key) }
        HelperLink.onState = { main.post { GlassesLink.helperChanged() }; if (!HelperLink.connected) GlassCamera.linkLost() }
        HelperLink.onCam = { GlassCamera.fromHelper(it) }
        HelperLink.onBox = { boxHold(it); if (it) MsgLook.time(applicationContext) }
        HelperLink.onTriple = { main.postDelayed({ onHelperTriple() }, 250L) }
        HelperLink.onBack = { g -> main.post { onHelperBack(g) } }
        main.postDelayed({ fixLowCall() }, 6_000L)
        CoverLook.settings()
        HelperLink.filesDir = filesDir
        HelperLink.appCtx = applicationContext
        HelperLink.start()
        try {
            val filter = IntentFilter()
            filter.addAction(Intent.ACTION_SCREEN_OFF)
            filter.addAction(Intent.ACTION_SCREEN_ON)
            filter.addAction(Intent.ACTION_USER_PRESENT)
            registerReceiver(screenReceiver, filter)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(micBtnReceiver, IntentFilter(ACT_MIC), Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(micBtnReceiver, IntentFilter(ACT_MIC))
        } catch (_: Throwable) {
        }
        try {
            registerReceiver(callReceiver, IntentFilter("android.intent.action.PHONE_STATE"))
        } catch (_: Throwable) {
        }
        try {
            registerReceiver(volumeReceiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"))
        } catch (_: Throwable) {
        }
        main.postDelayed(foregroundWatch, 2000L)
        // 網路一變就記一筆（斷線、Wi-Fi 換成行動網路…），之後對得上「那一刻是不是剛好斷網」
        try {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).registerDefaultNetworkCallback(netCallback)
        } catch (_: Throwable) {
        }
        // 麥克風的使用狀況一變就記一筆（幾個在收音、有沒有被系統消音）
        try {
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager).registerAudioRecordingCallback(recCallback, main)
        } catch (_: Throwable) {
        }
        // 聲音出口或通話模式一變就記一筆（例如從眼鏡跳到手機喇叭、通話開始或結束）
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.addOnCommunicationDeviceChangedListener(mainExecutor, commDeviceListener)
            am.addOnModeChangedListener(mainExecutor, audioModeListener)
            DiagLog.add("手機", "聲音狀況：" + AudioSnap.text(this).replace("\n", "；"))
        } catch (_: Throwable) {
        }
        try {
            screenOn = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        } catch (_: Throwable) {
        }
        main.removeCallbacks(pollRunnable)
        main.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        MirrorState.changed()
        ensureGlasses()
    }

    private var micEvtAt = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        // 0.99.55：正在跟 ChatGPT 講話：它的畫面一變就去讀字幕
        if (gptOn) {
            if (pkg != pal.pkg) return
            lastClaudeEventAt = System.currentTimeMillis()
            if (!scanPosted) { scanPosted = true; sourceRoot = null; main.postDelayed(scanRunnable, SCAN_DELAY_MS) }
            return
        }
        if (!pkg.startsWith(CLAUDE_PKG_PREFIX)) {
            // 別的 App：只在還沒認到 Claude App 之前記下名稱供診斷，內容完全不讀
            if (MirrorState.claudePackage.isEmpty() && pkg != packageName && pkg != MirrorState.lastPackage) {
                MirrorState.lastPackage = pkg
                MirrorState.changed()
            }
            return
        }
        MirrorState.events++
        lastClaudeEventAt = System.currentTimeMillis()
        MirrorState.lastPackage = pkg
        MirrorState.sawClaude = true
        if (MirrorState.claudePackage != pkg) {
            DiagLog.add("鏡像", "認到 Claude App：$pkg")
            MirrorState.claudePackage = pkg
            narrowTo(pkg)
        }
        // 0.89.0：12-27 14:41 JJ 按完麥克風馬上切走，一秒看一次的那個沒看到，之後鏡片畫錯。按鈕的狀態一變，系統會說，馬上看一次
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && Build.VERSION.SDK_INT >= 30 &&
            event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION != 0) {
            val t = System.currentTimeMillis()
            if (t - micEvtAt > 150L) { micEvtAt = t; try { noteMicState() } catch (_: Throwable) {} }
        }
        if (scanPosted) return
        scanPosted = true
        sourceRoot = try {
            topOf(event.source)
        } catch (_: Throwable) {
            null
        }
        main.postDelayed(scanRunnable, SCAN_DELAY_MS)
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        if (PhotoAttach.service === this) PhotoAttach.service = null
        main.removeCallbacks(scanRunnable)
        main.removeCallbacks(pageRunnable)
        main.removeCallbacks(revealRunnable)
        stopSoundWatch()
        DiagLog.add("鏡像", "無障礙服務已停止")
        Temple.onKey = null
        Temple.onState = null
        GlassesLink.setTemple(false)
        if (hushStream >= 0) DiagLog.add("鏡腿", "服務停止，Claude 的聲音：" + hushClaude(false))
        Temple.stop()
        HelperLink.stop()
        onButton = null
        onNote = null
        onMic = null
        micNow = MicTruth.Show.NONE
        HelperLink.onKey = null
        HelperLink.onState = null
        HelperLink.onCam = null
        HelperLink.onBox = null
        HelperLink.onTriple = null
        HelperLink.onBack = null
        main.removeCallbacks(awayWatch)
        // 系統麥克風是我們關的話，GlassTalk 停掉之前一定要開回來，不能留著
        EarTeach.stop("鏡像關掉了"); EarTeach.begin = null; EarTeach.end = null
        if (sysMuted) { sysMute(false, "GlassTalk 停掉"); micHold = false }
        releaseScreen("服務停止")
        main.removeCallbacks(pocketResumeRunnable)
        exitPocket("服務停止")
        hideBubble()
        main.removeCallbacks(watchRunnable)
        main.removeCallbacks(pollRunnable)
        try {
            unregisterReceiver(screenReceiver)
            try { unregisterReceiver(micBtnReceiver) } catch (_: Throwable) {}
        } catch (_: Throwable) {
        }
        main.removeCallbacks(foregroundWatch)
        try {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(netCallback)
        } catch (_: Throwable) {
        }
        try {
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager).unregisterAudioRecordingCallback(recCallback)
        } catch (_: Throwable) {
        }
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.removeOnCommunicationDeviceChangedListener(commDeviceListener)
            am.removeOnModeChangedListener(audioModeListener)
        } catch (_: Throwable) {
        }
        ClaudeLoud.drop("GlassTalk 要重開")
        try {
            unregisterReceiver(volumeReceiver)
        } catch (_: Throwable) {
        }
        try {
            unregisterReceiver(callReceiver)
        } catch (_: Throwable) {
        }
        MirrorState.active = false
        MirrorState.changed()
        super.onDestroy()
    }

    private fun ensureGlasses() {
        if (GlassesLink.linkReady || GlassesLink.connecting) return
        if (Prefs.glassesOff) return
        val token = Prefs.token
        if (token.isBlank()) return
        val now = System.currentTimeMillis()
        if (now - lastConnectAt < RECONNECT_INTERVAL_MS) return
        lastConnectAt = now
        DiagLog.add("鏡像", "眼鏡沒連著，嘗試重新連線")
        GlassesLink.connect(this, token)
    }

    private var menuNoted = false
    private val MENU_SETS = listOf(
        listOf("相機", "照片", "檔案"), listOf("相机", "照片", "文件"), listOf("Camera", "Photos", "Files")
    )

    private fun scan() {
        // API 對話模式在跑的時候鏡片歸它用
        if (TalkState.running) return
        if (gptOn) { gptScan(); return }
        val root = findClaudeRoot()
        if (root == null) {
            needPrime = true
            // 0.64.1：系統自己的畫面暫時蓋上來（插充電線的全螢幕動畫）不算離開，先撐著，見 systemCoverHold()
            val hold = systemCoverHold()
            // 0.64.2：撐著的這幾秒，如果手機正插著電（＝充電動畫），鏡片上的字也先留著不清，不然會空一下像閃了一下。
            // 「讀不到 Claude 幾秒就清空鏡片」是 12-21 JJ 要的（離開 Claude 去看別的，舊字不要擋在眼前），那條照舊；
            // 這裡只幫充電動畫開例外：人沒離開，字還有用。
            if (!(hold && (GlassesLink.phoneCharging() || (PhotoAttach.holding() || MsgDraft.holding())))) hintIfTalkingOffScreen()
            if (quietScan) return
            issue("找不到 Claude 視窗")
            if (hold) return
            releaseScreen("Claude App 不在畫面上")
            if (!claudeOnScreen()) {
                hideBubble()
                exitPocket("Claude App 不在畫面上")
            }
            return
        }

        offScreenSince = 0L
        hintShown = false
        if (sysCoverSince != 0L) {
            DiagLog.add("口袋", "系統畫面收掉了，Claude 回來（蓋了 ${System.currentTimeMillis() - sysCoverSince} 毫秒），口袋模式沒中斷")
            sysCoverSince = 0L
        }

        val texts = ArrayList<String>()
        val tops = ArrayList<Int>()
        val lefts = ArrayList<Int>()
        val bottoms = ArrayList<Int>()
        val shape = StringBuilder()
        snippets = Prefs.snippetsOn()
        rights.clear()
        cards.clear()
        scanCard = null
        scanImage = null
        scanDraft = null
        scanPage = null
        draftTop = null
        collect(root, texts, tops, lefts, bottoms, shape, intArrayOf(0))
        noteCut(texts)
        handleLensCard()
        handleLensImage()
        handleDraft()
        handlePage()
        if (texts.isNotEmpty()) lastReadAt = System.currentTimeMillis()
        MirrorState.lastCount = texts.size
        MirrorState.lastIssue = if (texts.isEmpty()) "畫面上沒有可讀的文字" else ""
        ensureGlasses()
        showBubble()
        heartbeat(texts.size)

        // Claude 的加號選單打開時，畫面上會多出「相機、照片、檔案」這幾個選項，它們不是對話。
        // 上一版是「看到這三個詞就整輪不收」。結果選完檔案回到對話之後，這三個詞還留在畫面資料裡，
        // 於是之後每一輪都不收，字幕就整個卡住，要從 GlassTalk 重新打開 Claude 才恢復。
        // 現在改成：只把這三個詞拿掉，其他照收；拿掉之後畫面上什麼都不剩，才跳過這一輪。
        val menu = MENU_SETS.firstOrNull { set -> set.all { w -> texts.any { it == w } } }
        if (menu != null) {
            var i = texts.size - 1
            while (i >= 0) {
                if (texts[i] in menu) {
                    texts.removeAt(i); tops.removeAt(i); lefts.removeAt(i); bottoms.removeAt(i)
                    if (i < rights.size) rights.removeAt(i)
                    if (i < cards.size) cards.removeAt(i)
                }
                i--
            }
            if (!menuNoted) { menuNoted = true; DiagLog.add("鏡像", "畫面上有 Claude 選單的選項，已略過那幾個詞（其餘 ${texts.size} 段照收）") }
            if (texts.isEmpty()) return
        } else if (menuNoted) {
            menuNoted = false
            DiagLog.add("鏡像", "Claude 選單的選項不在畫面上了")
        }

        // 0.54.1：排隊中的那一則。Claude 在背景忙的時候，使用者剛講的那句會多一份「等著送出」的副本釘在畫面最下面，
        // 底下帶一個小標籤「等待中」（12-24 11:13 紀錄：TextView@1597,964-1314:5 下面跟著 @1767「等待中」）。
        // 它一直排在最後，GlassTalk 就一直把它當成「你最近那句」，之後講的新話蓋不上去（鏡片上你的話停在同一句）。
        // 同一句話在上面的對話裡本來就有一份正常的，所以把這份副本跟它的標籤都拿掉，不會少字。
        run {
            var dropped = 0
            var i = texts.size - 1
            while (i >= 0) {
                if (i < texts.size && texts[i] == "等待中") {
                    val labelTop = tops[i]
                    var best = -1
                    for (j in texts.indices) {
                        if (j == i || texts[j] == "等待中") continue
                        if (lefts[j] < 200) continue                       // 使用者的泡泡靠右，左緣不會貼邊
                        val gap = labelTop - bottoms[j]
                        if (gap < -20 || gap > 160) continue
                        if (best < 0 || bottoms[j] > bottoms[best]) best = j
                    }
                    val kill = if (best >= 0) listOf(i, best).sortedDescending() else listOf(i)
                    for (k in kill) {
                        texts.removeAt(k); tops.removeAt(k); lefts.removeAt(k); bottoms.removeAt(k)
                        if (k < rights.size) rights.removeAt(k)
                        if (k < cards.size) cards.removeAt(k)
                    }
                    if (best >= 0) dropped++
                    if (best in 0 until i) i--
                }
                i--
            }
            if (dropped != queuedNoted) {
                queuedNoted = dropped
                DiagLog.add("鏡像", if (dropped > 0) "畫面最下面有 $dropped 則「等待中」的排隊訊息，不當成你最近講的話" else "「等待中」的排隊訊息不在畫面上了")
            }
        }

        if (Prefs.mirrorTranscript) {
            // 字幕模式：鏡像只負責收字，鏡片上怎麼排由 GlassTalk 自己決定
            primed = true
            needPrime = true
            hideRegionMark()
            syncTranscript(texts, tops, lefts, bottoms, shape)
            return
        }

        if (Prefs.mirrorRegion) {
            // 區域模式：不猜哪一段是新的，手機螢幕中間是什麼字，鏡片就顯示什麼字
            primed = true
            needPrime = true
            renderRegion(texts, tops, lefts, bottoms, shape)
            return
        }

        hideRegionMark()
        if (!primed) {
            // 第一次看到畫面：上面全是舊內容，不顯示，只記下來當比對基準
            primed = true
            needPrime = false
            previous = texts.toHashSet()
            for (text in texts) remember(text)
            DiagLog.add("鏡像", "第一次看到 Claude 畫面，文字 ${texts.size} 段")
            logSnapshot(shape)
            GlassesLink.useMirrorLayout(true)
            GlassesLink.setStatusAndBody(STATUS, "已就緒，請在 Claude App 說話")
            MirrorState.changed()
            return
        }

        // 換了一個畫面（從別的 App 回來、從分享畫面進到聊天、螢幕重開）：
        // 這時畫面上一整片都是「沒看過」的舊對話，不能當成新講的話。只記下來，不顯示。
        var overlap = 0
        var unseen = 0
        for (text in texts) {
            if (text in previous) overlap++ else if (text !in history) unseen++
        }
        if (needPrime || (previous.isNotEmpty() && overlap == 0 && unseen >= 3)) {
            DiagLog.add(
                "鏡像",
                "換了畫面，重新認一次（${if (needPrime) "剛回到 Claude" else "內容整片不同"}），文字 ${texts.size} 段"
            )
            needPrime = false
            previous = texts.toHashSet()
            for (text in texts) remember(text)
            logSnapshot(shape)
            MirrorState.changed()
            return
        }

        learnClaudeLeft(texts, tops, lefts)

        // 這次才出現在畫面上的字：
        //   沒看過、位置在 Claude 那一欄  → Claude 新講的話。一次可能來好幾段，全部都要
        //   沒看過、靠右邊                → 使用者自己講的話。設定有開才顯示
        //   看過、而且很短                → 反覆出現的狀態字樣（聆聽中…），放狀態列
        //   其他                          → 捲動露出的舊訊息、底部的提示字，不理它
        var seenContentTop = Int.MIN_VALUE
        for (i in texts.indices) {
            if (texts[i] in previous && texts[i].length > LABEL_MAX_CHARS && tops[i] > seenContentTop) {
                seenContentTop = tops[i]
            }
        }
        val added = ArrayList<Pair<String, Int>>()
        var label: String? = null
        var anyNew = false
        var skippedUser = 0
        for (i in texts.indices) {
            val text = texts[i]
            if (text in previous) continue
            anyNew = true
            if (text in history) {
                if (text.length <= LABEL_MAX_CHARS) label = text
                continue
            }
            remember(text)
            // 新的對話一定出現在已經看過的對話下面。出現在上面的，是往回捲才露出來的舊訊息
            if (tops[i] < seenContentTop) continue
            // 語音對話每段都很短。這麼長的多半是以前的長篇文字，不拿來當字幕
            if (text.length > BLOCK_MAX_CHARS) continue
            if (!Prefs.mirrorOnlyClaude) {
                // 預設：兩邊講的話都顯示。寧可多顯示，也不要把 Claude 的話濾掉
                added.add(Pair(text, tops[i]))
                continue
            }
            when (columnOf(lefts[i])) {
                COLUMN_CLAUDE -> added.add(Pair(text, tops[i]))
                COLUMN_USER -> {
                    // 使用者講話了：之後 Claude 的回答是新的一輪
                    skippedUser++
                    pendingTurnReset = true
                }
                else -> if (text.length <= LABEL_MAX_CHARS) label = text
            }
        }
        previous = texts.toHashSet()
        if (!anyNew) {
            MirrorState.changed()
            return
        }
        logSnapshot(shape)
        lastFreshAt = System.currentTimeMillis()
        newSinceHeartbeat++
        holdScreen()
        if (skippedUser > 0) userSkippedSinceHeartbeat += skippedUser

        if (label != null && label != labelText) {
            labelText = label
            if (added.isEmpty() && pageText.isNotEmpty()) renderPage()
        }
        if (added.isEmpty()) return
        added.sortBy { it.second }
        appendBlocks(added)
    }

    // ───────────── 區域模式：鏡片顯示手機螢幕上某個高度開始的那一段字 ─────────────

    private var lastRegionBody = ""
    private var regionChangedAt = 0L
    private var regionHidden = false
    private var queuedNoted = 0
    private val rights = ArrayList<Int>()
    private val cards = ArrayList<Boolean>()
    private var lastRegionLogAt = 0L

    private fun screenHeight(): Int = try {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        metrics.heightPixels
    } catch (_: Throwable) {
        resources.displayMetrics.heightPixels
    }

    /**
     * 區域模式：手機螢幕上有一段固定的區域（畫一個綠色的框標出來）。
     * 落在區域裡的句子整句顯示，滑出去就整句消失，不再用字數去切。
     */
    private fun renderRegion(texts: List<String>, tops: List<Int>, lefts: List<Int>, bottoms: List<Int>, shape: StringBuilder) {
        // 區域模式不翻頁：之前排著的翻頁一律取消，免得舊頁碼又跳回來
        main.removeCallbacks(pageRunnable)
        val screen = screenHeight()
        val bandHeight = screen * Prefs.mirrorRegionHeight / 100
        val bandTop = (screen * Prefs.mirrorRegionPercent / 100 + regionShift).coerceIn(0, (screen - bandHeight).coerceAtLeast(0))
        val bandBottom = minOf(screen, bandTop + bandHeight)
        showRegionMark(bandTop, bandBottom)
        // 只在口袋模式顯示：手機螢幕亮著時使用者在看手機，鏡片上的綠字是多餘的
        if (Prefs.mirrorPocketOnly && pocketView == null) {
            if (lastRegionBody != POCKET_ONLY_BLANK) {
                lastRegionBody = POCKET_ONLY_BLANK
                regionHidden = false
                DiagLog.add("鏡像", "區域：不在口袋模式，鏡片保持空白")
                GlassesLink.useMirrorLayout(true)
                GlassesLink.setStatusAndBody("", "")
            }
            MirrorState.changed()
            return
        }
        // 分區：依照紀錄裡量到的版面，分出 Claude 的話、使用者的話、工作步驟、其他
        val width = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        // 不再「學」Claude 那一欄在哪：上一版看過打字畫面的條列之後學錯位置，回到語音畫面就把所有話都當成步驟藏掉了
        val base = width * 1157 / 10000
        val kinds = IntArray(texts.size)
        var nUser = 0
        var nStep = 0
        var nHidden = 0
        var lowest = -1
        for (i in 0 until texts.size) {
            val l = lefts[i]
            val rightGap = width - (rights.getOrNull(i) ?: width)
            kinds[i] = when {
                // 使用者的泡泡：靠右，右邊留的空隙固定
                l >= width * 17 / 100 && rightGap >= width * 80 / 1000 && rightGap <= width * 95 / 1000 -> KIND_USER
                // 語音對話時最底下那行：使用者正在講的話
                l >= width * 52 / 1000 && l <= width * 65 / 1000 && tops[i] > screen * 60 / 100 -> KIND_USER
                // 工作步驟（思考中、正在搜尋…）：比 Claude 的話偏右一點點
                l > base && l <= width * 155 / 1000 -> KIND_STEP
                // 貼著左邊的很短的字：零碎的標籤
                l < width * 10 / 100 && texts[i].length <= 8 -> KIND_HIDDEN
                else -> KIND_CLAUDE
            }
            when (kinds[i]) {
                KIND_USER -> nUser++
                KIND_STEP -> nStep++
                KIND_HIDDEN -> nHidden++
            }
            if (kinds[i] != KIND_HIDDEN && (lowest < 0 || tops[i] > tops[lowest]) && tops[i] <= screen * 90 / 100) lowest = i
        }
        // 「思考中…」「正在搜尋…」這類工作步驟不進字幕；正在進行的那一個放到最上面那行小字
        val step = if (lowest >= 0 && kinds[lowest] == KIND_STEP) TextChunker.clean(texts[lowest]).trim().take(16) else ""
        val status = if (step.isEmpty()) "$STATUS · 區域" else "$STATUS · $step"
        val order = (0 until texts.size)
            .filter { bottoms[it] > bandTop && tops[it] < bandBottom && (kinds[it] == KIND_CLAUDE || kinds[it] == KIND_USER) }
            .sortedWith(compareBy({ tops[it] }, { lefts[it] }))
        // 同一個高度、左右並排的字算同一列（表格、圖卡的一列）
        val rows = ArrayList<ArrayList<Int>>()
        for (i in order) {
            val last = rows.lastOrNull()
            val head = last?.first()
            if (head != null && tops[i] < (tops[head] + bottoms[head]) / 2 &&
                texts[i] != texts[head] && lefts[i] > lefts[last.last()]
            ) {
                last.add(i)
            } else {
                rows.add(arrayListOf(i))
            }
        }
        // 表格每一欄的寬度：取各列同一欄裡最寬的那個
        val colWidths = ArrayList<Int>()
        for (row in rows) {
            if (row.size < 2) continue
            for ((c, i) in row.withIndex()) {
                val w = displayWidth(TextChunker.clean(texts[i]).trim())
                if (c >= colWidths.size) colWidths.add(w) else if (w > colWidths[c]) colWidths[c] = w
            }
        }
        val sb = StringBuilder()
        var picked = 0
        var tableRows = 0
        var lastAdded = ""
        outer@ for (row in rows) {
            if (row.size >= 2) {
                val line = StringBuilder()
                for ((c, i) in row.withIndex()) {
                    val cell = TextChunker.clean(texts[i]).trim().replace('\n', ' ')
                    line.append(cell)
                    if (c < row.size - 1) {
                        // 用全形空白把欄位補齊，鏡片上才會對成一欄一欄
                        var pad = colWidths[c] - displayWidth(cell) + 2
                        while (pad >= 2) { line.append('\u3000'); pad -= 2 }
                        if (pad == 1) line.append(' ')
                    }
                }
                if (sb.isNotEmpty() && sb.length + line.length > REGION_MAX_CHARS) break@outer
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
                picked++
                tableRows++
                continue
            }
            val i = row[0]
            val text = TextChunker.clean(texts[i]).trim()
            if (text.isEmpty() || text == lastAdded) continue
            lastAdded = text
            val height = (bottoms[i] - tops[i]).coerceAtLeast(1)
            var blockStarted = false
            var from = 0
            while (from < text.length) {
                var to = from
                while (to < text.length && SENTENCE_ENDS.indexOf(text[to]) < 0) to++
                while (to < text.length && SENTENCE_ENDS.indexOf(text[to]) >= 0) to++
                // 照字數比例估計這一句在畫面上的高度範圍
                val y0 = tops[i] + (height.toLong() * from / text.length).toInt()
                val y1 = tops[i] + (height.toLong() * to / text.length).toInt()
                if (y1 > bandTop && y0 < bandBottom) {
                    val sentence = text.substring(from, to).trim()
                    if (sentence.isNotEmpty()) {
                        if (sb.isNotEmpty() && sb.length + sentence.length > REGION_MAX_CHARS) break@outer
                        if (sb.isNotEmpty() && !blockStarted) sb.append('\n')
                        if (!blockStarted && kinds[i] == KIND_USER) sb.append("我：")
                        // 卡片只有標題和一行預覽，全文要在手機上點開；鏡片上標出來，才知道這不是完整的話
                        if (!blockStarted && cards.getOrNull(i) == true) sb.append("📄 ")
                        sb.append(sentence)
                        blockStarted = true
                        picked++
                    }
                }
                from = to
            }
        }
        // 單獨一句就超過鏡片放得下的量，才不得已截斷
        val body = if (sb.length > REGION_MAX_CHARS) sb.substring(0, REGION_MAX_CHARS) + "…" else sb.toString()
        val now = System.currentTimeMillis()
        if (now - lastRegionLogAt > 10_000L) {
            lastRegionLogAt = now
            DiagLog.add("鏡像", "區域：畫面 ${texts.size} 段，範圍 $bandTop–$bandBottom，取 $picked 句（其中表格 $tableRows 列），共 ${body.length} 字；分區：使用者 $nUser 步驟 $nStep 隱藏 $nHidden 步驟界線=$base")
        }
        if (status + "\n" + body == lastRegionBody) {
            // 一陣子沒有新的字：把鏡片清空（黑色在鏡片上就是透明），有新的字再出現
            val idle = Prefs.mirrorAutoHide
            if (idle > 0 && !regionHidden && now - regionChangedAt > idle * 1000L) {
                regionHidden = true
                DiagLog.add("鏡像", "區域：$idle 秒沒有新的字，鏡片清空")
                GlassesLink.setStatusAndBody("", "")
            }
            MirrorState.changed()
            return
        }
        lastRegionBody = status + "\n" + body
        regionChangedAt = now
        if (regionHidden) {
            regionHidden = false
            DiagLog.add("鏡像", "區域：有新的字，鏡片恢復顯示")
        }
        GlassesLink.useMirrorLayout(true)
        if (body.isEmpty()) {
            GlassesLink.setStatusAndBody(status, "（綠框裡沒有對話，請滑動畫面）")
            MirrorState.changed()
            return
        }
        lastFreshAt = now
        newSinceHeartbeat++
        holdScreen()
        logSnapshot(shape)
        MirrorState.lastText = body
        GlassesLink.setStatusAndBody(status, body)
        MirrorState.changed()
    }

    /** 一段字在鏡片上大約佔幾個半形字寬：中日韓文字算 2，其他算 1。 */
    private fun displayWidth(text: String): Int {
        var w = 0
        for (c in text) w += if (c.code >= 0x2E80) 2 else 1
        return w
    }

    // ───────────── 量 Claude 講話的速度：看手機什麼時候在出聲、什麼時候停 ─────────────

    private var soundPlaying = false
    private var soundStartedAt = 0L
    private var soundTransitions = 0
    private var claudeCharsAtLastStop = -1
    private var playbackCallback: android.media.AudioManager.AudioPlaybackCallback? = null

    private fun claudeChars(): Int = transcript.entries.sumOf { if (!it.user && !it.card) it.text.length else 0 }

    private fun effectiveRate(): Int {
        val measured = Prefs.measuredRateX10
        return if (Prefs.mirrorAutoRate && measured > 0) ((measured + 5) / 10).coerceIn(2, 12) else Prefs.mirrorRevealRate
    }

    private fun startSoundWatch() {
        if (playbackCallback != null) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val cb = object : android.media.AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
                    onSoundChanged((configs?.size ?: 0) > 0, configs?.size ?: 0)
                    if (audioMode() == AudioManager.MODE_IN_COMMUNICATION) ClaudeLoud.changed(this@MirrorService)
                }
            }
            am.registerAudioPlaybackCallback(cb, main)
            playbackCallback = cb
            DiagLog.add("語速", "開始留意手機有沒有在出聲（目前 ${am.activePlaybackConfigurations.size} 個）")
            ClaudeLoud.changed(this, 6_000L)
        } catch (t: Throwable) {
            DiagLog.error("語速", "沒辦法留意手機出聲", t)
        }
    }

    private fun stopSoundWatch() {
        val cb = playbackCallback ?: return
        playbackCallback = null
        try {
            (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).unregisterAudioPlaybackCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun onSoundChanged(playing: Boolean, count: Int) {
        if (playing == soundPlaying) return
        soundPlaying = playing
        soundTransitions++
        val now = System.currentTimeMillis()
        if (playing) {
            soundStartedAt = now
            if (claudeCharsAtLastStop < 0) claudeCharsAtLastStop = claudeChars()
            DiagLog.add("語速", "出聲開始（$count 個來源）")
            return
        }
        val seconds = (now - soundStartedAt) / 1000.0
        val total = claudeChars()
        val chars = if (claudeCharsAtLastStop >= 0) total - claudeCharsAtLastStop else 0
        claudeCharsAtLastStop = total
        val rate = if (seconds > 0) chars / seconds else 0.0
        var note = "不採用"
        // 夠長的一段、算出來的速度也合理，才拿來用；跟之前量的平均一下，不要一次就大變
        if (Prefs.mirrorTranscript && seconds >= 4.0 && chars >= 20 && rate >= 2.5 && rate <= 9.0) {
            val old = Prefs.measuredRateX10
            val fresh = (rate * 10).toInt()
            Prefs.measuredRateX10 = if (old <= 0) fresh else (old * 2 + fresh) / 3
            note = "採用，之後用每秒 ${Prefs.measuredRateX10 / 10.0} 個字"
        }
        DiagLog.add("語速", "出聲結束：${"%.1f".format(seconds)} 秒，這段 Claude 的字 $chars 個，每秒 ${"%.1f".format(rate)} 個（$note）")
        // 聲音停了：還沒放出來的字不用再等（訊息框還在鏡片上的話就照停）
        if (boxUntil <= System.currentTimeMillis() && Prefs.mirrorTranscript && Prefs.mirrorAutoRate && transcript.pending()) {
            main.removeCallbacks(revealRunnable)
            revealWaiting = false
            transcript.revealAll()
            showTranscript()
        }
    }

    // ───────────── 字幕模式：自己記一份對話，鏡片上的字由這裡排 ─────────────

    private val transcript = Transcript()
    private val stuckGuard = StuckGuard()
    private val STUCK_GUARD = false
    private var transcriptBack = 0
    private var transcriptLive = ""
    private var transcriptStep = ""
    private var transcriptShown = ""
    private var transcriptStatusShown = ""
    private var transcriptChangedAt = 0L
    private var transcriptHidden = false
    private var transcriptLogAt = 0L
    private var boxUntil = 0L

    /** 訊息框跳出來／收掉。收掉就馬上接著放。 */
    private fun boxHold(on: Boolean) {
        main.post {
            boxUntil = if (on) System.currentTimeMillis() + 30_000L else 0L
            if (!on && revealWaiting) {
                main.removeCallbacks(revealRunnable)
                main.postDelayed(revealRunnable, 300L)
            }
        }
    }

    private var revealWaiting = false
    private val revealRunnable = Runnable {
        revealWaiting = false
        revealStep()
    }

    private fun syncTranscript(texts: List<String>, tops: List<Int>, lefts: List<Int>, bottoms: List<Int>, shape: StringBuilder) {
        val screen = screenHeight()
        val width = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val base = width * 1157 / 10000
        // 對話清單在畫面結構裡是由上往下一路排下來的；排完之後才是標題列、按鈕這些不屬於對話的東西。
        // 紀錄顯示：把標題列也收進來的話，它每次捲動都會插進不同位置，字幕就整個亂掉。
        var listEnd = texts.size
        for (i in 1 until texts.size) {
            if (tops[i] < tops[i - 1] - dp(12)) {
                listEnd = i
                break
            }
        }
        val order = (0 until listEnd).toList()
        val blocks = ArrayList<Transcript.Block>()
        val flowAll = ArrayList<Pair<Int, Transcript.Block>>()        // 0.76.0：只給口令用（上緣, 那一段）
        val stepTops = ArrayList<Int>()
        var live = ""
        var step = ""
        var lowestTop = -1
        var lowestIsStep = false
        var lastText = ""
        for (i in order) {
            val l = lefts[i]
            val rightGap = width - (rights.getOrNull(i) ?: width)
            val text = TextChunker.clean(texts[i]).trim()
            if (text.isEmpty()) continue
            val isUserBubble = l >= width * 17 / 100 && rightGap >= width * 80 / 1000 && rightGap <= width * 95 / 1000
            val isLive = l >= width * 52 / 1000 && l <= width * 65 / 1000 && tops[i] > screen * 60 / 100
            val isStep = !isUserBubble && !isLive && l > base && l <= width * 155 / 1000
            // 零碎的字：貼左邊的短標籤，或是靠右邊的短標籤（像釘在最下面那顆旁邊的三個字）
            val isJunk = !isUserBubble && !isLive && !isStep && text.length <= 8 &&
                (l < width * 10 / 100 || l > width * 60 / 100)
            if (isLive) {
                live = text
                continue
            }
            if (isJunk) continue
            // 打字畫面最底下那行固定的免責說明，不是對話
            if (text.startsWith("Claude 是 AI") || text.startsWith("Claude is AI")) continue
            if (tops[i] <= screen * 90 / 100 && tops[i] > lowestTop) {
                lowestTop = tops[i]
                lowestIsStep = isStep
                if (isStep) step = text.take(16)
            }
            if (isStep) { stepTops.add(tops[i]); continue }
            // 連說兩次「靜音」、中間 Claude 沒回，是兩顆一樣的泡泡；高度不一樣就是兩顆
            if (text != lastText || (isUserBubble && tops[i] - (flowAll.lastOrNull()?.first ?: 0) > dp(20))) flowAll.add(tops[i] to Transcript.Block(isUserBubble, text, false))
            if (text == lastText) continue
            lastText = text
            blocks.add(Transcript.Block(isUserBubble, text, cards.getOrNull(i) == true))
        }
        if (!lowestIsStep) step = ""
        val countBefore = transcript.entries.size
        var changed = transcript.sync(blocks, captionsOn())
        // JJ 12-26 21:25：「那不用改了」。這道保險先關著，等他說要才打開（改成 true）
        if (STUCK_GUARD && stuckGuard.stuck(System.currentTimeMillis(), pocketView != null, transcript.entries, blocks)) {
            DiagLog.add("鏡像", "字幕卡住了：新的話一直排到舊話前面（共 ${transcript.entries.size} 筆）。重新接上")
            transcript.entries.clear()
            transcript.sync(blocks, captionsOn())
            changed = true
        }
        if (transcript.lastSyncAboveFresh > 0) {
            DiagLog.add("鏡像", "字幕：有 ${transcript.lastSyncAboveFresh} 段新的字長在卡片上面，當成剛講的話慢慢放，不跳過")
        }
        if (transcript.lastSyncFresh) {
            DiagLog.add("鏡像", "字幕：畫面整個換成新的字（${blocks.size} 段），當成剛講的話接著放，不跳過")
        }
        val now = System.currentTimeMillis()
        if (transcript.lastSyncReset) {
            transcriptBack = 0
            DiagLog.add("鏡像", "字幕：重新開始記（畫面上 ${blocks.size} 段都當成看過了）")
            logSnapshot(shape)
        }
        if (transcript.lastSyncNewUser) {
            // 使用者開口了：Claude 剩下還沒放出來的就不用再慢慢放，也回到最新
            transcript.revealAll()
            transcriptBack = 0
        }
        if (changed) {
            newSinceHeartbeat++
            lastFreshAt = now
            holdScreen()
            val added = transcript.entries.size - countBefore
            if (added > 0) {
                DiagLog.add(
                    "鏡像",
                    "字幕：多記 $added 筆（共 ${transcript.entries.size}），還沒放出 " +
                        "${transcript.entries.count { it.shown < it.text.length }} 筆，使用者新講話=${transcript.lastSyncNewUser}"
                )
            }
        }
        transcriptLive = live
        transcriptStep = step
        // 0.68.0：只是旁聽，不改字幕。聽到指定那句就去帶照片（見 PhotoVoice）
        // 0.69.3：對話沒停在最底時，清單最下面那一段會比「正在講的那一行」還低，上面切清單的規矩就把那一行切掉了，等於沒聽到。
        // 這裡只給旁聽跟捲動用，另外找一次；字幕用的 live 不動。
        val spoken = live.ifEmpty { spokenLine(texts, tops, lefts, listEnd, screen, width) }
        MsgDraft.spoke(spoken)
        if (chatWait && MsgDraft.answer(spoken) == false) chatStop("字幕")
        MsgTalk.live(spoken)
        PhotoVoice.heard(spoken, blocks, transcript.lastSyncReset, talking(), wasAtEnd)
        // 0.76.0：「正在做事」那一排右半邊的字（跟左半邊同一個高度）不是對話，聽口令的時候拿掉。字幕照舊
        val flow = flowAll.filter { (top, b) -> b.user || stepTops.none { kotlin.math.abs(it - top) <= 4 } }.map { it.second }
        MsgDraft.heard(this, flow, draftTop?.let { y -> flowAll.filter { (top, b) -> b.user && top > y }.map { it.second.text } }, { endState() == true })
        MsgTalk.heard(this, flow, pocketView != null, talking()) { endState() == true }
        LensVoice.heard(spoken, blocks, transcript.lastSyncReset, talking(), pocketView != null, flow, wasAtEnd)
        // 0.78.0：不在口袋模式的時候，記住這次對話是不是停在最底，下次多出一句口令時用得到。畫面有變才去看
        // 0.80.0：在口袋模式的時候把上次的記號也清掉。12-26 19:02 他剛離開口袋模式，畫面沒變，就一直沿用「不在最底」，
        // 說「顯示鏡片」明明看到了卻不做，要說第二次。還不在最底的時候每次都重看，不再沿用舊的
        if (pocketView != null) { wasAtEnd = false; endMark = "" }
        else if (talking()) {
            val mark = flowAll.joinToString("|") { "${it.first}:${it.second.text.length}" }
            if (mark != endMark || !wasAtEnd) { endMark = mark; wasAtEnd = conversationAtEnd() }
        }
        if (now - transcriptLogAt > 10_000L) {
            transcriptLogAt = now
            logSnapshot(shape)
            DiagLog.add(
                "鏡像",
                "字幕：畫面 ${blocks.size} 段（清單到第 $listEnd 個為止，共 ${texts.size} 個），共記 ${transcript.entries.size} 筆，" +
                    "還沒放出 ${transcript.entries.count { it.shown < it.text.length }} 筆，往回翻 $transcriptBack 句，" +
                    "鏡片上 ${transcriptShown.length} 字（上限 ${Prefs.mirrorChars}），放字速度每秒 ${effectiveRate()}"
            )
        }
        if (transcript.pending() && !revealWaiting) revealStep() else showTranscript()
        followBottom()
    }

    /** 鏡片現在要不要放字幕：口袋模式，或 JJ 說了「顯示鏡片」（0.70.0）。 */
    // 0.99.14（JJ 12-27 20:51「不是口袋模式的時候是不顯示字的，這是原本的。那我現在有顯示鏡片和關閉鏡片來區隔」
    // 「我看手機的時候那一行字會干擾我」）：0.98.0 改成語音開著就有字幕，是錯的，改回原本的。
    private fun captionsOn() = pocketView != null || LensVoice.showing
    // 0.99.27（JJ 12-28 12:51「對，只在口袋模式的時候才往下拉」）：不在口袋模式，一律不動 Claude 的畫面，他要往上看就往上看。
    // 以前還有兩種會拉：說過「顯示鏡片」的時候（0.70.0），跟他一開口的時候（0.69.3，followSpeech）。都拿掉了。
    // 往上看的時候，口令從「正在講的那一行」認（見 blindWhy）。
    private fun followOn() = pocketView != null

    /** 「正在講的那一行」左右兩邊留的空一樣寬（像 84 跟 1356），浮在麥克風上面，不跟著對話捲。清單以外的那些裡面找。 */
    private fun spokenLine(texts: List<String>, tops: List<Int>, lefts: List<Int>, from: Int, screen: Int, width: Int): String {
        val near = width * 52 / 1000..width * 65 / 1000
        for (i in from until texts.size) {
            if (tops[i] <= screen * 60 / 100 || lefts[i] !in near) continue
            if (width - (rights.getOrNull(i) ?: width) !in near) continue
            val t = TextChunker.clean(texts[i]).trim()
            if (t.isNotEmpty()) return t
        }
        return ""
    }

    private var wasAtEnd = false
    private var endMark = ""

    /** 對話清單已經不能再往下捲，就是停在最底。找不到清單就當作不是。 */
    private fun conversationAtEnd(): Boolean = endState() ?: false

    /** true＝停在最底，false＝下面還有，null＝找不到清單。 */
    private fun endState(): Boolean? = try {
        val best = arrayOfNulls<AccessibilityNodeInfo>(1)
        findClaudeRoot()?.let { findScroller(it, best, 0) }
        best[0]?.let { s -> s.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } }
    } catch (_: Throwable) { null }

    private var lastFollowAt = 0L
    private var followLogAt = 0L

    /**
     * 口袋模式下讓 Claude App 的對話一直停在最底。
     * 紀錄顯示：對話畫面如果不是停在最底，Claude App 不會自己往下捲，新講的話都在螢幕外面，
     * GlassTalk 讀不到，鏡片就卡在舊的那幾句。手機在口袋裡沒有人會去滑，所以由 GlassTalk 幫忙捲。
     */
    private fun followBottom() {
        if (!followOn() || transcriptBack != 0) return
        if (pocketView == null && ((PhotoAttach.holding() || MsgDraft.holding()) || GlassCamera.on)) return
        val now = System.currentTimeMillis()
        if (now - lastFollowAt < 700L) return
        lastFollowAt = now
        try {
            val root = findClaudeRoot() ?: return
            val best = arrayOfNulls<AccessibilityNodeInfo>(1)
            findScroller(root, best, 0)
            val scroller = best[0] ?: return
            val canForward = scroller.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
            if (!canForward) return
            val ok = scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            if (now - followLogAt > 5_000L) {
                followLogAt = now
                DiagLog.add("口袋", "對話不在最底，幫忙往下捲（成功=$ok）")
            }
            if (ok) main.postDelayed({ scan() }, 350L)
        } catch (_: Throwable) {
        }
    }

    /** 放出下一句，並排好再過多久放下一句（大約是這一句唸完的時間）。 */
    private fun revealStep() {
        // 0.85.0：Rokid 的訊息框正在鏡片上，字幕先停住，框收掉再接著放（最多停 30 秒，免得沒收到「收掉了」就一直停著）
        val hold = boxUntil - System.currentTimeMillis()
        if (hold > 0) {
            revealWaiting = true
            main.removeCallbacks(revealRunnable)
            main.postDelayed(revealRunnable, hold)
            return
        }
        val wait = transcript.revealNext(effectiveRate())
        showTranscript()
        if (transcript.pending()) {
            revealWaiting = true
            main.removeCallbacks(revealRunnable)
            main.postDelayed(revealRunnable, maxOf(300L, wait))
        }
    }

    private var lastTurnDebug = ""

    private var batteryPeekUntil = 0L
    private val batteryPeekEnd = Runnable { showTranscript() }

    /** 眼鏡接上或拔掉充電：鏡片如果是清空的，亮起來一下讓使用者看電量。之後照平常的規則自己清空。 */
    private fun batteryPeek() {
        if (!Prefs.mirrorTranscript || TalkState.running || GlassesLink.parked) return
        batteryPeekUntil = System.currentTimeMillis() + 15_000L
        DiagLog.add("電量", "充電狀態變了，鏡片亮起來給你看電量")
        transcriptHidden = false
        transcriptShown = ""
        showTranscript()
        main.removeCallbacks(batteryPeekEnd)
        main.postDelayed(batteryPeekEnd, 15_300L)
    }

    private fun showTranscript() {
        main.removeCallbacks(pageRunnable)
        val now = System.currentTimeMillis()
        val peek = now < batteryPeekUntil
        if (Prefs.mirrorPocketOnly && !captionsOn() && !peek) {
            // 0.69.5：不在口袋模式，鏡片照舊空白、右下角那排暗暗的圖示照舊，只多一句照片的提示（等照片傳過來／照片好了，問吧）。
            // 12-26 10:05 JJ：「不是在口袋模式的时候，照片传好了，我没有办法知道。」對話的字一樣不放。
            val only = PhotoVoice.freshLine()
            val want = POCKET_ONLY_BLANK + only
            if (transcriptShown != want) {
                transcriptShown = want
                transcriptHidden = false
                DiagLog.add("鏡像", if (only.isEmpty()) "字幕：不在口袋模式，鏡片保持空白" else "字幕：不在口袋模式，只顯示照片提示（${only.length} 字）")
                GlassesLink.useMirrorLayout(true)
                GlassesLink.setUserText("")
                GlassesLink.setCardText("")
                GlassesLink.setPrompt(only.isNotEmpty())
                GlassesLink.setStatusAndBody("", only)
            }
            MirrorState.changed()
            return
        }
        GlassesLink.setPrompt(false)
        // 鏡片放得下的字有限。塞超過的話，被切掉的是最下面最新的那幾行，
        // 看起來就像「新的字沒出來、字從中間冒出來」。所以總量照設定的「鏡像每頁字數」來，寧可少放。
        val liveText = if (transcriptBack == 0) transcriptLive.takeLast(30) else ""
        val budget = (Prefs.mirrorChars - (if (liveText.isEmpty()) 0 else liveText.length + 10)).coerceAtLeast(30)
        // 「一問一答」的排法（照 Hi Rokid）：你最近那句放右上，Claude 的回答放下面。往回翻的時候先用原本的排法。
        val chat = Prefs.mirrorChatStyle && transcriptBack == 0
        var userLine = ""
        var cardLine = ""
        var body: String
        if (chat) {
            // 卡片（文件、檔案的名稱）不混在回答裡：先用一個看不見的記號標出來，下面再把那幾行挑出去另外放小字
            val turn = transcript.renderTurn(Prefs.mirrorChars, "\u0001")
            // 你正在講、還沒變成泡泡的那一行優先放在右上。
            // Claude 的回答不因為你開口就收掉（你常常邊聽邊插話，回音也會被當成你在講），等新的回答出來才換。
            // 右上那一塊固定每行 20 個字、最多兩行，字是從左往右填。
            // 上一版是「永遠取最後 30 個字、靠右排」，每多一個字整塊就重排一次，所以看起來一直跳，
            // 而且第二行只掛著三五個字。現在是填滿一行才換行，超過兩行就整行往上捲一行。
            val liveAll = if (transcriptBack == 0) transcriptLive.trim() else ""
            userLine = userBlock(if (liveAll.isNotEmpty()) liveAll else turn.first)
            val plain = ArrayList<String>()
            val cardLines = ArrayList<String>()
            for (line in turn.second.split('\n')) {
                if (line.startsWith("\u0001")) cardLines.add("📄 " + line.substring(1).trim().take(28)) else plain.add(line)
            }
            body = plain.joinToString("\n").replace("\u0001", "").trim('\n', ' ')
            cardLine = cardLines.takeLast(2).joinToString("\n")
            // 0.68.0：帶照片的提示，接在回答的最後一行
            val photoLine = PhotoVoice.line()
            if (photoLine.isNotEmpty()) body = if (body.isEmpty()) photoLine else body + "\n" + photoLine
            // 查「字不更新」用：只記筆數和位置（第幾筆、多長、放出幾個字），不記任何對話內容
            val dbg = transcript.debugTurn()
            if (dbg != lastTurnDebug) {
                lastTurnDebug = dbg
                DiagLog.add("鏡像", "排字：$dbg，鏡片回答 ${body.length} 字")
            }
        } else {
            body = transcript.render(budget, transcriptBack, "📄 ", "我：", 8)
            if (liveText.isNotEmpty()) {
                // 使用者正在講、還沒變成泡泡的那一行，放在最下面
                body = (if (body.isEmpty()) "" else body + "\n") + "我：" + liveText
            }
        }
        // 字幕模式只放對話。「正在執行指令」這類工作步驟不顯示：
        // 它一出現、一消失，字幕上面就多一行、少一行，看起來像跳行。
        var clock = if (Prefs.mirrorClock) java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(now)) else ""
        if (Prefs.mirrorWeather) {
            val w = Weather.current()
            // 時間放最右邊，天氣在它左邊
            // 一問一答的排法照 Hi Rokid：時間在前、天氣在後
            if (w.isNotEmpty()) clock = if (clock.isEmpty()) w else if (Prefs.mirrorChatStyle) "$clock  $w" else "$w  $clock"
        }
        // 眼鏡電量：Hi Rokid 沒給的話，跟手機的藍牙要；都沒有這一段就不出現
        val batt = GlassesBattery.state()
        if (batt != null && clock.isNotEmpty()) {
            // 電池用畫的時候（直立小電池，照 Rokid 自己的樣子），數字寫在電池右邊，充電時電池裡面是閃電；
            // 不是這個排法才用符號加趴數
            clock = if (Prefs.mirrorChatStyle) clock   // 一問一答的排法：電量數字在右下角，另外放
            else if (GlassesLink.drawsBattery()) "${batt.num}  $clock"
            else (if (batt.charging) "🔋⚡" else "🔋") + "${batt.text}  $clock"
        }
        // 最底下固定兩行小字：上面那行是 Claude 正在做的事（正在執行指令、思考中…），下面那行是電量、天氣、時間。
        // 上面那行沒事的時候留空白、不拿掉，這樣它出現或消失的時候字幕不會跟著跳一行。
        val line1 = if (transcriptBack > 0) "往回看（音量下鍵回到最新）" else transcriptStep
        val status = if (line1.isEmpty() && clock.isEmpty()) "" else "$line1\n$clock"
        // 時間每分鐘會變，但那不算「有新的字」，不能讓它把自動清空的倒數重新算
        val key = (if (transcriptBack > 0) status else "") + "\n" + userLine + "\n" + body + "\n" + cardLine
        // 鏡片已經自動清空、而且沒有新的字的時候，右上那句不能再放回去。
        // 之前是每一輪都先把它交給鏡片，結果清空之後只要電量或時間一更新，它就跟著被畫回來，變成只剩你那句留在鏡片上。
        val stayHidden = key == transcriptShown && transcriptHidden
        GlassesLink.setUserText(if (stayHidden) "" else userLine)
        GlassesLink.setCardText(if (stayHidden) "" else cardLine)
        GlassesLink.setBattery(if (batt != null && clock.isNotEmpty() && !stayHidden) batt.num else "", batt?.charging == true)
        // 0.62.1：淡淡那一排要用「現在」的眼鏡電量，不是最後一次有字幕時的（JJ：放久了會一直以為它很有電）。
        if (batt != null) GlassesLink.setLiveBattery(batt.num, batt.charging)
        if (key == transcriptShown) {
            if (!transcriptHidden && status != transcriptStatusShown && (body.isNotEmpty() || userLine.isNotEmpty())) {
                transcriptStatusShown = status
                GlassesLink.setStatusAndBody(status, body)
            }
            val idle = Prefs.mirrorAutoHide
            // 量得到聲音起停的話，還在出聲就先不清空（Claude 還在唸）
            val stillTalking = Prefs.mirrorAutoRate && soundTransitions >= 2 && soundPlaying && now - soundStartedAt < 120_000L
            if (idle > 0 && !transcriptHidden && !transcript.pending() && !stillTalking && now - transcriptChangedAt > idle * 1000L) {
                transcriptHidden = true
                DiagLog.add("鏡像", "字幕：$idle 秒沒有新的字，鏡片清空")
                GlassesLink.setUserText("")
                GlassesLink.setStatusAndBody("", "")
            }
            MirrorState.changed()
            return
        }
        transcriptShown = key
        transcriptChangedAt = now
        transcriptHidden = false
        MirrorState.lastText = body
        GlassesLink.useMirrorLayout(true)
        transcriptStatusShown = status
        // 沒有字幕的時候連時間也不顯示，鏡片才是乾淨的
        GlassesLink.setStatusAndBody(if (body.isEmpty() && userLine.isEmpty() && cardLine.isEmpty() && !peek) "" else status, body)
        MirrorState.changed()
    }

    /** 把使用者的話排成每行固定字數、最多兩行；太長就留最後兩行（整行整行捲，不是一個字一個字移）。 */
    private fun userBlock(text: String, perLine: Int = 20, maxLines: Int = 2): String {
        val t = text.replace('\n', ' ').trim()
        if (t.isEmpty()) return ""
        val lines = t.chunked(perLine)
        return lines.takeLast(maxLines).joinToString("\n")
    }

    // ───────────── 鏡腿操作 ─────────────
    // 探測量到的：點一下鏡腿送 KEY_ENTER；滑一下會連送兩三個方向鍵（例如 RIGHT、RIGHT、DOWN）。
    // 所以滑動只認一串裡的第一個方向，半秒內其他的不算。長按是叫 Hi Rokid 助手的，不碰。
    private var lastSwipeAt = 0L
    private var lastTempleLogAt = 0L

    /** 這次的靜音是不是我們按的。使用者自己先靜音的，回來時不要替他打開。 */
    private var mutedByUs: Boolean
        get() = Prefs.mutedByUs
        set(v) { if (Prefs.mutedByUs != v) Prefs.mutedByUs = v }
    private var lastMuteFixAt = 0L
    private var muteWatchUntil = 0L
    private var lastMicSeen = ""
    /** 這次的靜音是按通知的鈕關的（小幫手斷線也開得回來，不用替他打開）。 */
    private var mutedByBtn = false
    private var micKept = ""
    private var micKeptAt = 0L
    private var micShown = MicTruth.Show.NONE
    private fun showMic(s: MicTruth.Show) {
        GlassesLink.setStatusIcons(mic = s == MicTruth.Show.ON, micOff = s == MicTruth.Show.OFF)
        if (s != micShown) { micShown = s; micNow = s; keepAlive(); MicTile.refresh(this) }      // 通知上那顆「靜音／收音」跟著換
    }

    private val micBtnReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { main.post { try { buttonMic() } catch (t: Throwable) { DiagLog.error("麥克風", "通知的按鈕出錯", t) } } }
    }

    /**
     * 0.88.0（JJ 12-27 13:33「因為點不到啊，除非整個拉去點」13:35「可以加，因為我覺得手機上操作也是需要的」）：
     * 通知上的「靜音／收音」。在別的 App 也能按，不用回到 Claude。
     * 按不到 Claude 那顆鈕的時候，關開的是整支手機的麥克風；回到 Claude 再換成按那顆鈕（見 awayTick）。
     */
    private fun buttonMic() {
        val live = AwayEar.voice && (callActive() || someoneRecording())
        if (!live || TalkState.running || GlassesLink.parked || GlassesLink.callShowing()) {
            DiagLog.add("麥克風", "按了麥克風鈕，現在不能動（語音開著=$live 在 Rokid 那邊=${GlassesLink.parked}）")
            noteMicState()
            return
        }
        if (gptOn) { if (micHold || sysMuted || MicTruth.buttonOff) voiceUnmute("收音（按的）") else voiceMute(); return }
        if (sysMuted || MicTruth.buttonOff) {
            DiagLog.add("麥克風", "按了「收音」")
            micHold = false
            main.removeCallbacks(muteWatch)
            if (sysMuted) sysMute(false, "按了「收音」")
            if (MicTruth.buttonOff) {
                // 是在 Claude 裡面關的，要回到 Claude 才開得了：把它叫回來，看得到那顆鈕就按開
                mutedByUs = true
                val r = setCallMute(false)
                if (mutedByUs && asleep()) claudePocket("按了「收音」")
                else if (mutedByUs && screenOn && !claudeOnScreen()) { DiagLog.add("麥克風", "那次是按 Claude 的鈕關的，要回到 Claude 才開得了：叫它回來")
                    // 通知欄還蓋著的話看不到那顆鈕，先收起來
                    try { performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) } catch (_: Throwable) {}
                    bringClaude(pocket = false)
                }
                else DiagLog.add("麥克風", r)
            }
            if (!AwayEar.on) HelperLink.ear(false)
        } else {
            micHold = true
            micHoldAt = System.currentTimeMillis()
            micGoneAt = 0L
            val r = if (screenOn && claudeOnScreen()) setCallMute(true) else "讀不到 Claude 畫面"
            DiagLog.add("麥克風", "按了「靜音」：$r")
            mutedByBtn = true
            if (!mutedByUs) sysMute(true, "現在按不到 Claude 的麥克風鈕")
            if (HelperLink.canHearRec()) HelperLink.ear(true)
        }
        noteMicState()
    }

    /** GlassTalk 剛被重開、手機正好停在別的 App：把重開前十分鐘內最後看到的麥克風狀態接回來。 */
    private fun restoreMic() {
        val c = Prefs.micCount.split("/")
        MicTruth.reset(c.getOrNull(0)?.toIntOrNull() ?: 0, c.getOrNull(1)?.toIntOrNull() ?: 0)
        val p = Prefs.micSeen.split("|")
        val at = p.getOrNull(1)?.toLongOrNull() ?: return
        val now = System.currentTimeMillis()
        if (now - at !in 0..600_000L || audioMode() != AudioManager.MODE_IN_COMMUNICATION || !someoneRecording()) return
        MicTruth.restore(p[0] == "1")
        AwayEar.sawClaudeMic(now)
        DiagLog.add("麥克風對照", "重開前最後看到的是「" + (if (p[0] == "1") "收音" else "靜音") + "」，接回來")
    }

    /** 手機螢幕關著：讀不到 Claude 那顆鈕，照最後看到的、加上系統的麥克風有沒有被我們關著來畫。語音不在的時候不動（那時本來就不畫）。 */
    private fun micWhileDark() {
        if (!AwayEar.voice || !(callActive() || someoneRecording())) return
        val was = micShown
        showMic(MicTruth.away(System.currentTimeMillis(), true, sysMuted))
        if (micShown != was) DiagLog.add("麥克風", "手機螢幕關著，麥克風圖跟著換：$was → $micShown（系統的麥克風${if (sysMuted) "關著" else "開著"}）")
    }

    /**
     * 只看不按：把 Claude 通話畫面那顆麥克風鈕目前的狀態記下來，有變才記一行。
     * 用來對照「它顯示開／關」跟「Claude 實際聽不聽得到」是不是一致（例如 Claude 自己在講話時會不會顯示成關）。
     */
    private fun noteMicState() {
        if (gptOn) { gptMic(); return }
        val root = findClaudeRoot() ?: run {
            // 0.86.9（JJ 12-27「把那個畫面移開去做別的事情的時候，那個麥克風就會消失，但其實你還是在通話模式啊」「這個狀態不正確」）：
            // 以前 Claude 一不在畫面上就當成沒在收音。其實只是看不到那顆鈕，Claude 還在聽。
            // 那顆鈕只有在 Claude 畫面上才按得到，所以離開期間就照最後看到的；語音真的停了才熄掉。
            // 0.87.0：畫哪一種、準不準，見 MicTruth
            val live = AwayEar.voice && (callActive() || someoneRecording())
            showMic(MicTruth.away(System.currentTimeMillis(), live, sysMuted))
            return
        }
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || hit != null) return
            val label = (n.contentDescription ?: n.text)?.toString()?.trim().orEmpty()
            if (label.length in 1..24 && n.isCheckable && muteKind(label) == 3) { hit = n; return }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1)
        }
        walk(root, 0)
        val n = hit ?: run {   // 畫面上沒有那顆鈕＝沒在語音通話
            AwayEar.noClaudeMic(System.currentTimeMillis(), callActive() || someoneRecording())
            try { noteBottom(root) } catch (_: Throwable) {}
            // 在 Claude App 裡面看別的頁面，也看不到那顆鈕，可是語音還在：一樣照最後看到的畫
            showMic(if (AwayEar.voice && (callActive() || someoneRecording())) MicTruth.away(System.currentTimeMillis(), true, sysMuted) else MicTruth.noVoice())
            if (micHold) {
                if (micGoneAt == 0L) micGoneAt = System.currentTimeMillis()
                else if (System.currentTimeMillis() - micGoneAt > 20_000L) releaseHold("語音已經結束", stillMuted = false)
            }
            return
        }
        micGoneAt = 0L
        AwayEar.sawClaudeMic()
        try { noteVoice(root) } catch (_: Throwable) {}
        fresh(n)
        val nowSeen = System.currentTimeMillis()
        val awayFor = MicTruth.awayFor(nowSeen)
        val (show, line) = MicTruth.seen(nowSeen, n.isChecked, sysMuted)
        showMic(show)
        if (line != null) {
            DiagLog.add("麥克風對照", line)
            Prefs.micCount = "${MicTruth.same}/${MicTruth.diff}"
        }
        val keep = if (n.isChecked) "1" else "0"
        if (keep != micKept || nowSeen - micKeptAt > 30_000L) { micKept = keep; micKeptAt = nowSeen; Prefs.micSeen = "$keep|$nowSeen" }
        // 0.99.46：17:00:57 關著離開 Claude，17:03:41 回來第一眼就是開著。那顆鈕只有在 Claude 畫面上才按得到，所以不是他按的，
        // 是 Claude 自己打開的（多半是斷線重接）。以前當成「你自己在手機上打開了」，靜音就沒了。不是他叫的，就照原本的關回去
        if (n.isChecked && mutedByUs && awayFor >= 2_000L && nowSeen - pressedAt > 3_000L && (micHold || GlassesLink.parked && !handOpen)) {
            DiagLog.add("麥克風", "離開 ${awayFor / 1000} 秒回來，Claude 的麥克風自己打開了，不是你按的：關回去，" + setCallMute(true))
            return
        }
        if (micHold && n.isChecked && mutedByUs && System.currentTimeMillis() - micHoldAt > 3_000L) { if (GlassesLink.parked) { handOpen = true; loudAgain() }; releaseHold("你自己在手機上打開了", stillMuted = false) }
        if (n.isChecked && mutedByUs && GlassesLink.parked && !handOpen && nowSeen - pressedAt > 3_000L) {
            handOpen = true; mutedByUs = false
            if (sysMuted) sysMute(false, "你自己在手機上打開了")
            DiagLog.add("麥克風", "人在 Rokid 那邊，你自己在手機上打開了：照你的")
            loudAgain()
        }
        val seen = (if (n.isChecked) "開著" else "關著") + "（狀態=" +
            (try { n.stateDescription?.toString() } catch (_: Throwable) { null } ?: "無") + " 可按=" + n.isEnabled + "）"
        if (seen != lastMicSeen) {
            lastMicSeen = seen
            DiagLog.add("麥克風", "Claude 的麥克風鈕現在顯示：$seen" + (if (GlassesLink.parked) "，鏡片已退出" else ""))
        }
        // 0.99.41：應該關著，回到 Claude 看到那顆鈕本來就關著（之前他自己用手關的）：就當成是關那顆，系統的麥克風還給手機。
        // 不這樣做的話，他自己用手按開，我們會以為是沒關好又關回去（電腦上的模型走出來的）
        if (n.isChecked || !n.isEnabled || mutedByUs || !(micHold || GlassesLink.parked && !RokidTurn.mine)) offSince = 0L
        else if (offSince == 0L) offSince = nowSeen
        else if (nowSeen - offSince > 2_000L) {
            offSince = 0L
            mutedByUs = true
            pressedAt = nowSeen
            DiagLog.add("麥克風", "Claude 那顆鈕本來就關著，就當成是關那顆")
            if (sysMuted) sysMute(false, "Claude 那顆鈕已經關著，不用再關系統的")
        }
        // 0.99.30（JJ 12-28 13:17「我剛才說的收音兩三次，他都聽不到」）：麥克風是他自己用手按掉的，以前不歸我們管，沒有人在等「收音」。
        // 跟說「靜音」一樣，請小幫手等「收音」。連續兩秒都關著才算，語音剛接上閃一下的不算。
        // 0.99.37：以前只有口袋模式才這樣。Claude 聽不到的時候一定要有人在聽，不管畫面在哪裡、是誰關的。
        if (n.isChecked || !n.isEnabled || nowSeen - openedAt < 5_000L || micHold || mutedByUs || sysMuted || GlassesLink.parked) handOffAt = 0L
        else if (handOffAt == 0L) handOffAt = nowSeen
        else if (nowSeen - handOffAt > 2_000L && HelperLink.canHearRec() && !TalkState.running && !GlassesLink.callShowing()) {
            handOffAt = 0L
            micHold = true; micHoldAt = nowSeen; mutedByUs = true
            DiagLog.add("麥克風", "麥克風關著，不是我們關的：一樣請小幫手等「收音」「Hey Claude」")
            HelperLink.ear(true)
        }
    }
    private var handOffAt = 0L
    private var offSince = 0L

    // ── 0.75.0：說「靜音」只關麥克風，鏡片留在 Claude 這邊；說「收音」（或 Hey Claude）開回來 ──
    // JJ 12-26 12:20：「如果我想现在不收音的话，我可不可以讲静音？」
    // 麥克風關了 Claude 就聽不到，所以「收音」由眼鏡上的小幫手聽，跟「回 Claude」同一招。
    private var micHold: Boolean
        get() = Prefs.micHold
        set(v) { if (Prefs.micHold != v) Prefs.micHold = v }
    private var micHoldAt = 0L
    private var micGoneAt = 0L

    private fun voiceMute() {
        if (TalkState.running || GlassesLink.callShowing()) return
        // 0.99.77：12-30 17:29:03 人在 Rokid 那邊、自己開著麥克風跟 Claude 講話，說「靜音」，字幕有認到卻沒做；再說兩次，小幫手聽到才關
        if (GlassesLink.parked) { shutHere("靜音"); return }
        if (micHold) { lockMic("已經靜音了又說一次"); return }
        if (!HelperLink.canHearRec()) {
            DiagLog.add("麥克風", "小幫手沒連上或太舊，關了就不能用講的開回來，所以這次不關")
            return
        }
        micHold = true
        micHoldAt = System.currentTimeMillis()
        micGoneAt = 0L
        // 0.79.0：停在別的 App 或螢幕關著的時候按不到 Claude 那顆鈕，改從手機系統關（回到 Claude 再換過來，見 awayTick）。
        // Claude 在畫面上就照舊按那顆鈕
        val r = if (screenOn && claudeOnScreen()) setCallMute(true) else "讀不到 Claude 畫面"
        DiagLog.add("麥克風", "你說「靜音」：$r。說「收音」或「Hey Claude」開回來")
        if ((!mutedByUs || !MicTruth.buttonOff) && r.startsWith("讀不到")) sysMute(true, "現在按不到 Claude 的麥克風鈕")
        HelperLink.ear(true)
        main.removeCallbacks(muteWatch)
        if (!mutedByUs && !sysMuted) {
            muteWatchUntil = micHoldAt + 40_000L
            main.postDelayed(muteWatch, 1000L)
        }
    }

    private fun voiceUnmute(how: String) {
        if (GlassesLink.callShowing()) { DiagLog.add("麥克風", "聽到「$how」，不動：正在講電話或響鈴"); return }
        if (gptOn && GlassesLink.parked) { DiagLog.add("麥克風", "聽到「$how」，不動：人在 Rokid 那邊，要回來點三下或說「Hey Claude」"); return }
        if (gptOn) {
            val shut = micHold || sysMuted || MicTruth.buttonOff
            micHold = false
            main.removeCallbacks(muteWatch)
            DiagLog.add("麥克風", "聽到「$how」：" + (if (shut) setCallMute(false) else "${pal.name} 的麥克風本來就開著"))
            if (MicTruth.buttonOff) { gptWantOn = true; gptBtnAt = 0L; if (asleep()) gptOr("收音") }
            if (!AwayEar.on) HelperLink.ear(false)
            return
        }
        if (!micHold) {
            // 0.99.37：不是用說的關、可是真的關著，一樣要開。以前這裡什麼都不做，也沒有記
            val no = if (GlassesLink.parked) "人在 Rokid 那邊，要回來說「Hey Claude」" else if (!AwayEar.voice) "語音沒開" else if (!(MicTruth.buttonOff || sysMuted || mutedByUs)) "麥克風本來就開著" else null
            if (no != null) { DiagLog.add("麥克風", "聽到「$how」，不動：$no"); return }
        }
        micHold = false
        main.removeCallbacks(muteWatch)
        if (sysMuted) {
            sysMute(false, "聽到「$how」")
            // Claude 自己那顆鈕也關著的話（先用手關、離開以後又說靜音），兩個都要開
            if (!MicTruth.buttonOff && !mutedByUs) {
                if (!GlassesLink.parked && !AwayEar.on) HelperLink.ear(false)
                return
            }
        }
        mutedByUs = true      // 是我們關的，才肯開
        DiagLog.add("麥克風", "聽到「$how」：" + setCallMute(false))
        if (!GlassesLink.parked && !AwayEar.on) HelperLink.ear(false)
        // 在 Claude 那邊按掉的，要回到 Claude 畫面才按得回來。
        // 0.99.39：手機螢幕關著、鎖著的時候以前就停在這裡（12-28 15:57 說了兩次「收音」都沒按到），改成先叫亮、進口袋模式
        if (mutedByUs) { if (asleep()) claudePocket(how) else if (!claudeOnScreen()) bringClaude(pocket = false) }
    }

    // ── 0.79.0：手機停在別的 App，讀不到字幕，換小幫手聽（什麼時候聽，見 AwayEar） ──

    private var sysMuted: Boolean
        get() = Prefs.sysMuted
        set(v) { if (Prefs.sysMuted != v) Prefs.sysMuted = v }
    private var sysMuteAt = 0L
    private var battAskAt = 0L
    private var deafSince = 0L
    private var deafSaid = false
    private var quietSince = 0L
    private var backTryAt = 0L

    /** 從手機系統關／開麥克風。停在別的 App 的時候按不到 Claude 那顆鈕，又不想把他正在看的畫面切走，才用這個。 */
    /** 0.99.46：應該關著、可是看不到 Claude 那顆鈕，它又可能自己打開：連手機系統的一起關，回到 Claude 再換回來。 */
    private fun lockMic(why: String) {
        if (sysMuted || !AwayEar.voice || (screenOn && claudeOnScreen())) return
        val mode = audioMode()
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) return
        if (mode != AudioManager.MODE_IN_COMMUNICATION && !someoneRecording()) return
        sysMute(true, why)
    }

    private fun shutMic(r: String, why: String) {
        if ((mutedByUs && MicTruth.buttonOff) || sysMuted || !r.startsWith("讀不到")) return
        val mode = audioMode()
        // 沒有在跟 Claude 語音就不要關整支手機的麥克風；電話中更不行
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) return
        if (mode != AudioManager.MODE_IN_COMMUNICATION && !(AwayEar.voice && someoneRecording())) return
        sysMute(true, why)
    }

    private fun sysMute(off: Boolean, why: String) {
        if (!off) mutedByBtn = false
        val r = try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.isMicrophoneMute = off
            "讀回來：" + (if (am.isMicrophoneMute) "關著" else "開著")
        } catch (t: Throwable) { "出錯 " + t.javaClass.simpleName }
        sysMuted = off
        MicTruth.touched(System.currentTimeMillis())
        if (off) sysMuteAt = System.currentTimeMillis()
        DiagLog.add("麥克風", "$why：手機系統的麥克風" + (if (off) "關掉" else "打開") + "（$r）")
    }

    /** 小幫手聽到的口令。只有字幕沒出來、或說了「靜音」（Claude 聽不到，字幕也不會有）的時候才照做。 */
    private fun helperCmd(c: String) {
        // 0.81.0：在 Rokid 那邊（或剛叫醒 Rokid 助理）說「進口袋」：一路做到底，見 allIn
        if (c == "pocket" && (GlassesLink.parked || RestEar.on)) { allIn("進口袋"); return }
        // 人已經在 Rokid 那邊：說「去 Rokid 那邊」就留著，說「靜音」也一樣，麥克風要是開著就關掉
        if (GlassesLink.parked && (c == "leave" || c == "mute")) { if (c == "leave" && RokidTurn.mine) RokidTurn.stay(); shutHere(if (c == "leave") "去 Rokid 那邊" else "靜音"); return }
        // 0.99.41：語音沒開的時候說「去 Rokid 那邊」，以前聽到了也不動；跟點三下一樣，去就是了
        if (c == "leave" && RestEar.on && !GlassesLink.callShowing()) { LensVoice.fromHelper(LensVoice.Cmd.LEAVE, pocketView != null); return }
        // 0.93.1：錄鏡片不用 Claude 在畫面上，手機鎖著、停在別的 App、在 Rokid 那邊都照做
        if (c == "recon") { LensVoice.fromHelper(LensVoice.Cmd.REC_ON, pocketView != null); return }
        if (c == "recoff") { LensVoice.fromHelper(LensVoice.Cmd.REC_OFF, pocketView != null); return }
        // 0.96.0（JJ 12-27 15:57「很多功能都要在 Claude 上面，你就先呼叫吧」、17:35「畫面不用在 Claude 吧，自己會回 Claude 吧」）
        if (c == "msgr") { LensVoice.fromHelper(LensVoice.Cmd.MESSENGER, pocketView != null); return }
        // 0.99.19：每句都要教小幫手（JJ 12-27 16:46），補上漏掉的這兩句
        if (c == "pair") { LensVoice.fromHelper(LensVoice.Cmd.PAIR, pocketView != null); return }
        // 0.99.20：「練習口令」「練習收音」。小幫手直接說是哪一句
        if (c == "train" || c.startsWith("train-")) { DiagLog.add("練習", "聽到「練習口令」（小幫手聽到的），" + c.substringAfter('-', "全部")); voiceTrain(c.substringAfter('-', "").ifEmpty { null }); return }
        if (c == "look") {
            val said = "我現在看到的這是什麼"
            if (!GlassesLink.parked) ownMic(said)
            // 先把 Claude 叫回來（語音沒開就一起打開），相機同時開；照片到了、Claude 也在畫面上，就帶進去
            // 0.99.38：靜音的時候也一樣叫回來、打開麥克風。以前什麼都不做
            if (GlassesLink.parked || RestEar.on || micHold) allIn(said) else if (!(screenOn && claudeOnScreen())) claudePocket(said)
            main.postDelayed({ PhotoVoice.fromHelper() }, 500L)
            return
        }
        // 0.99.0：有草稿在等的時候才理這兩句
        if (c == "edit") { MsgTalk.edit(); return }
        if (c == "nosend" && chatStop("小幫手聽到的")) return
        if (c == "muse") { LensVoice.fromHelper(LensVoice.Cmd.MUSE, pocketView != null); return }
        if (c == "gpt") { LensVoice.fromHelper(LensVoice.Cmd.GPT, pocketView != null); return }
        if (c == "newchat" || c == "backchat") { LensVoice.fromHelper(if (c == "newchat") LensVoice.Cmd.NEW_CHAT else LensVoice.Cmd.BACK_CHAT, pocketView != null); return }
        if (c == "send" || c == "nosend") { MsgDraft.fromHelper(this, c == "send"); return }
        // 0.99.37（JJ 12-28 15:24「我在隨便的畫面講傳訊息，但是沒有反應呢，他也沒有回到你這裡，然後照用口袋模式」）：
        // 在哪裡講、有沒有靜音，都跟「Hey Claude」一樣做到底：Claude 在最前面、麥克風打開、口袋模式，再問傳給誰。以前靜音的時候聽到了也不動
        if (c == "msg" || c == "msgq") {
            // 那時候 Claude 沒在聽：傳給誰、說什麼它都沒聽到，回來要再問一次
            val deaf = GlassesLink.parked || RestEar.on || micHold || sysMuted || mutedByUs || (AwayEar.voice && MicTruth.buttonOff)
            if (!deaf && !AwayEar.on) return
            askWhenBack = System.currentTimeMillis()
            askQuiet = c == "msg" && !deaf
            DiagLog.add("訊息", "聽到「傳訊息」（小幫手聽到的）：把 Claude 叫到最前面、進口袋模式" + (if (deaf) "，Claude 那時候沒在聽，回來再問一次" else ""))
            if (GlassesLink.parked || RestEar.on || gptOn || !(screenOn && claudeOnScreen())) callStart("聽到「傳訊息」", "Claude", plain = true)
            if (!GlassesLink.parked) ownMic("傳訊息")
            if (GlassesLink.parked || RestEar.on) { allIn("傳訊息"); return }
            if (micHold) {
                micHold = false
                main.removeCallbacks(muteWatch)
                if (sysMuted) sysMute(false, "聽到「傳訊息」") else mutedByUs = true
            }
            claudePocket("傳訊息")
            return
        }
        if (!AwayEar.on && !micHold) return
        if (GlassesLink.parked || GlassesLink.callShowing() || TalkState.running || Prefs.glassesOff) return
        val front = screenOn && claudeOnScreen()
        if (c == "pocket" && !front) callStart("聽到「進口袋」", if (gptOn) pal.name else "Claude", plain = true)
        when (c) {
            "mute" -> LensVoice.fromHelper(LensVoice.Cmd.MUTE, pocketView != null)
            "hide" -> LensVoice.fromHelper(LensVoice.Cmd.HIDE, pocketView != null)
            // 0.99.40：跟點三下出去完全一樣，手機停在哪裡都不用動。按不到 Claude 那顆鈕就關系統的麥克風（0.88.6 起點三下就是這樣）。
            // 以前要先把手機叫亮、把 Claude 叫回來，手機鎖著要密碼的時候就去不了
            "leave" -> LensVoice.fromHelper(LensVoice.Cmd.LEAVE, pocketView != null)
            "show" -> {
                LensVoice.fromHelper(LensVoice.Cmd.SHOW, pocketView != null)
                // 停在別的 App 的時候沒有字幕可以放，要把 Claude 叫回來才有
                if (!front) { if (asleep()) claudePocket("顯示鏡片") else bringClaude(pocket = false) }
            }
            "pocket" -> if (front) LensVoice.fromHelper(LensVoice.Cmd.POCKET, pocketView != null)
                else if (!AwayEar.voice) allIn("進口袋")
                else if (asleep()) claudePocket("進口袋")      // 語音開著：只進口袋模式，麥克風不動
                else { DiagLog.add("口袋", "聽到「口袋模式」（小幫手聽到的）：先把 Claude 叫回最前面"); bringClaude(pocket = true) }
        }
    }

    // 手機現在讀不讀得到字幕
    private var lastReadAt = 0L

    /** 為什麼讀不到字幕；讀得到就是 null。 */
    // 0.99.74（JJ 12-30 17:06 附圖「剛剛在這個畫面的時候無法通話了」）：Claude 的語音斷線，上面跳一條「連線錯誤／無法連接 Claude／重試」，
    // 麥克風鈕跟叉叉都還在，所以以前當成語音還開著。17:04:38 喊「Hey Claude」只把麥克風按開就停了，接不回去。
    // 現在看到那一條就當成斷線：小幫手開始聽口令；喊「Hey Claude」或點三下回來，先結束這通再開新的（他自己 17:06:24 就是這樣接回來的）。
    private var cutAt = 0L
    private var cutSaid = false
    private fun noteCut(texts: List<String>) {
        val cut = texts.any { it == "連線錯誤" } && texts.any { it == "重試" }
        if (cut) { if (cutAt == 0L) { cutAt = System.currentTimeMillis(); cutSaid = false; DiagLog.add("斷線", "Claude 畫面上寫「連線錯誤」：這通語音斷了") } }
        else if (cutAt != 0L) { DiagLog.add("斷線", "「連線錯誤」不在畫面上了（${System.currentTimeMillis() - cutAt} 毫秒）"); cutAt = 0L }
    }
    private fun lineCut(k: List<Knob>) = k.any { it.name == "連線錯誤" } && k.any { it.name == "重試" }
    /** 結束語音的那顆，只認右下角。上面那條橫條也有一個叉叉，按到它，橫條不見、語音照樣是斷的。 */
    private fun cutKnob(k: List<Knob>) = k.filter { it.tap && ChatButton.hang(it.name) && it.y > 80 && it.x > 60 }.maxByOrNull { it.x }
    /**
     * 0.99.75（JJ 12-30 17:19 附圖「這個圖你也參考一下吧。如果有時候按到的話」）：不小心按到，跳出「模型」那一張（Fable、Opus、Sonnet⋯、投入程度），或「＋」的相機、照片、檔案。
     * 這時候底下的麥克風鈕、叉叉、對話全部讀不到，喊什麼都找不到鈕。先用返回鍵收掉，裡面的選項一個都不按。
     */
    private fun sheetOn(k: List<Knob>): Boolean {
        val t = k.map { it.name }
        return t.any { it == "投入程度" } || t.any { it == "模型" } && t.any { it.startsWith("Opus") || it.startsWith("Sonnet") } || MENU_SETS.any { m -> m.all { w -> t.any { it == w } } }
    }
    private fun sheetNow() = !gptOn && screenOn && try { findClaudeRoot()?.let { sheetOn(knobs(it)) } == true } catch (_: Throwable) { false }
    private fun cutNow() = cutAt != 0L && !gptOn && screenOn && claudeOnScreen()

    private fun blindWhy(now: Long): String? {
        if (!screenOn) return "手機螢幕關著"
        if (gptOn) return "手機上是 ${pal.name}，口令都給小幫手聽"
        if (!claudeOnScreen()) return "手機停在別的 App"
        if (now - lastReadAt > 6_000L) return "Claude 畫面 6 秒讀不到字"
        if (cutAt != 0L) return "Claude 斷線了"
        // 0.99.28：拿掉「對話沒停在最底」那一種（0.79.0 加的）。0.99.27 起不在口袋模式不往下拉，他往上看的時候這裡就會一直成立，
        // 小幫手一直開著眼鏡的麥克風。12-28 12:53 到 12:59 JJ 說 Claude 講話的時候「啵啵啵」，兩段都是它開著的時候；關著就沒有。
        // Claude 就在畫面上，他正在講的那一行浮在麥克風上面，往上捲也看得到（spokenLine），口令從那裡認。
        return null
    }

    private val awayWatch = object : Runnable {
        override fun run() {
            try { if (gptOn) gptTick() else if (gptLinger > 0L) gptLingerTick() } catch (t: Throwable) { DiagLog.error(pal.name, "看它還在不在的時候出錯", t) }
            try { awayTick() } catch (t: Throwable) { DiagLog.error("麥克風", "看要不要小幫手聽的時候出錯", t) }
            // 0.80.0：右下角暗暗的眼鏡電量，不管手機停在哪裡都要是現在的。以前只有口袋模式會更新
            try {
                val t = System.currentTimeMillis()
                if (t - battAskAt > 20_000L && Prefs.mirrorTranscript && !Prefs.glassesOff) {
                    battAskAt = t
                    GlassesBattery.state()?.let { GlassesLink.setLiveBattery(it.num, it.charging) }
                }
            } catch (t: Throwable) { DiagLog.error("電量", "更新眼鏡電量的時候出錯", t) }
            // 0.99.12（JJ 12-27 20:36「為什麼現在右下角是沒有麥克風？」）：手機螢幕關著的時候沒有人去看麥克風，那顆圖就停在關螢幕前的樣子。
            // 那次是關著螢幕從 Rokid 那邊回來：系統的麥克風 20:36:18 打開了，鏡片還畫著斜線。只改圖，不動麥克風。
            try { if (!screenOn) micWhileDark() } catch (t: Throwable) { DiagLog.error("麥克風", "螢幕關著更新麥克風圖的時候出錯", t) }
            // 語音開著、小幫手還沒在聽的時候看勤一點，一離開 Claude 就換它聽
            main.postDelayed(this, if (AwayEar.voice && !AwayEar.on) 350L else 1000L)
        }
    }

    private fun awayTick() {
        val now = System.currentTimeMillis()
        val mode = audioMode()
        // 0.84.0：聲音走「Glasses」那條時聲音模式是「一般」，改看 Claude 還有沒有在收音
        val comm = mode == AudioManager.MODE_IN_COMMUNICATION || (mode == AudioManager.MODE_NORMAL && AwayEar.voice && someoneRecording())
        val phone = mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL || GlassesLink.callShowing()
        // 0.99.17：小幫手聽力的練習、測試在做：電話來了或去 Rokid 那邊就停，不然這裡全部先不動
        if (EarTeach.on) {
            if (phone) EarTeach.stop("電話來了") else if (GlassesLink.parked) EarTeach.stop("Rokid 被叫醒了") else return
        }
        if (cutNow() && !cutSaid && now - cutAt > 3_000L && !phone && !GlassesLink.parked && pocketView != null && callAt == 0L) {
            cutSaid = true
            chatNote("Claude 斷線了", "喊 Hey Claude 接回來", 8_000L)
        }
        val was = AwayEar.on
        var why = ""
        val want = AwayEar.tick(now, comm, phone,
            GlassesLink.parked || TalkState.running || Prefs.glassesOff || !Prefs.mirrorTranscript || GlassCamera.on || !HelperLink.canHearCmd()) {
            blindWhy(now)?.also { why = it }
        }
        if (want != was) {
            if (want) {
                DiagLog.add("聽一句", "字幕讀不到（$why）：口令先交給小幫手聽")
                HelperLink.ear(true)
            } else {
                if (!GlassesLink.parked && !micHold) HelperLink.ear(false)
                DiagLog.add("聽一句", "字幕讀得到了（或語音停了），小幫手不用再聽口令" + (if (micHold) "（還在靜音，繼續等「收音」）" else ""))
            }
        }
        // 語音開著、可是聲音模式不是通話：記一行，也讓鏡片下面那排照「語音開著」畫
        // 語音剛關掉的那幾秒也是「一般」，所以要連續 5 秒才算
        if (AwayEar.voice && mode == AudioManager.MODE_NORMAL) { if (byBtnSince == 0L) byBtnSince = now } else byBtnSince = 0L
        val byBtn = byBtnSince != 0L && now - byBtnSince >= 5_000L
        if (byBtn != voiceByBtn) {
            voiceByBtn = byBtn
            DiagLog.add("麥克風", if (byBtn) "語音還開著，只是聲音模式不是通話（Claude 的聲音走「Glasses」那條，用手機的麥克風收音）：口令照樣聽" else "聲音模式跟語音又對上了（或語音停了）")
        }
        GlassesLink.setVoice(byBtn)
        restTick(now, mode)
        // 0.99.40 guard：人在 Rokid 那邊、或說過「靜音」，Claude 就不可以聽得到。還開著（講完電話、Claude 講太久才開、按不到）就再關，沒有時間限制
        if ((GlassesLink.parked && !handOpen || micHold) && AwayEar.voice && comm && !phone && !mutedByUs && !sysMuted &&
            now - guardAt > 3_000L && now - lastToggleAt > 2_000L && now - micHoldAt > 2_000L) {
            guardAt = now
            val wasQuiet = quietScan
            quietScan = true
            val r = try { setCallMute(true) } catch (_: Throwable) { "出錯" } finally { quietScan = wasQuiet }
            if (mutedByUs) DiagLog.add("麥克風", "應該關著卻還開著，再關一次：$r") else shutMic(r, "應該關著，現在按不到 Claude 的麥克風鈕")
        }
        if (!sysMuted) return
        // 系統麥克風關著的時候，下面這幾種一定要開回來，不能一直關著
        // 電話要用麥克風，系統的先開回來；他說過「靜音」的記號留著，講完電話 guard 會再關
        if (phone) { sysMute(false, "電話來了"); return }
        if (!comm) { if (quietSince == 0L) quietSince = now } else quietSince = 0L
        if (quietSince != 0L && now - quietSince > 10_000L) { quietSince = 0L; micHold = false; sysMute(false, "語音已經結束"); HelperLink.ear(false); return }
        if (!HelperLink.canHearRec()) { if (deafSince == 0L) deafSince = now } else deafSince = 0L
        // 0.99.40：以前小幫手斷線 20 秒、或關滿一小時會自己打開。他說了「靜音」就不能自己打開；要開可以按通知上的「收音」，或到 Claude 裡按
        if (deafSince != 0L && now - deafSince > 20_000L && !deafSaid) { deafSaid = true; DiagLog.add("麥克風", "小幫手斷線了，聽不到「收音」；麥克風照樣關著，要開就按通知上的「收音」") }
        if (deafSince == 0L) deafSaid = false
        if (!micHold && !GlassesLink.parked) { sysMute(false, "已經不用靜音"); return }
        // 他自己回到 Claude 了：換成按 Claude 那顆麥克風鈕，系統的開回來
        if (screenOn && now - backTryAt > 900L && claudeOnScreen()) {
            backTryAt = now
            val r = setCallMute(true)
            if (mutedByUs) { micHoldAt = now; sysMute(false, "回到 Claude 了，換成按 Claude 的麥克風鈕（$r）") }
        }
    }

    // 0.99.17：小幫手聽力的練習、測試。跟 Claude 的語音開著的話，先關掉手機系統的麥克風，免得 Claude 以為在跟它講話
    private var trainAt = 0L
    /** 用講的開始練習。人在 Rokid 那邊就先回來。 */
    private fun voiceTrain(code: String?) {
        val now = System.currentTimeMillis()
        if (EarTeach.on || now - trainAt < 6_000L) return
        trainAt = now
        val w = if (code == "msg") "msgq" else code
        if (GlassesLink.parked) { lastToggleAt = now; tapTimes.clear(); doTripleToggle(false, now); main.postDelayed({ EarTeach.startVoice(w) }, 1_200L) }
        else EarTeach.startVoice(w)
    }

    private var teachMuted = false
    private var teachHush = false
    private fun teachBegin(): String? {
        val mode = audioMode()
        val no = when {
            !HelperLink.canTeach() -> "小幫手沒連上，或還是舊版"
            TalkState.running -> "GlassTalk 自己的對話開著，先結束它"
            GlassesLink.parked -> "鏡片在 Rokid 那邊，先喊「Hey Claude」回來"
            GlassesLink.callShowing() || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE -> "正在講電話或響鈴"
            GlassCamera.on || PhotoAttach.running -> "正在拍照"
            else -> null
        }
        if (no != null) return no
        teachMuted = false
        if (AwayEar.voice && !sysMuted) { teachMuted = true; sysMute(true, "小幫手聽力在做") }
        // Claude 可能還在回話，它的聲音從眼鏡放出來會被當成 JJ 講的：先壓小聲，做完還原
        teachHush = false
        if (AwayEar.voice && hushStream < 0) { teachHush = true; DiagLog.add("練習", "Claude 的聲音：" + hushClaude(true)) }
        return null
    }

    private fun teachEnd() {
        if (teachMuted) { teachMuted = false; if (sysMuted && !micHold && !GlassesLink.parked) sysMute(false, "小幫手聽力做完了") }
        if (teachHush) { teachHush = false; if (!GlassesLink.parked) DiagLog.add("練習", "Claude 的聲音：" + hushClaude(false)) }
        HelperLink.ear(HelperLink.wantEar())
    }

    private var voiceByBtn = false
    private var byBtnSince = 0L
    private var restAskAt = 0L

    /** 語音沒開的時候要不要請小幫手聽「Hey Claude」（條件見 RestEar）。 */
    private fun restTick(now: Long, mode: Int) {
        val was = RestEar.on
        val on = RestEar.tick(now, Prefs.restEar && HelperLink.canRestEar(), mode == AudioManager.MODE_NORMAL && !AwayEar.voice && !GlassesLink.callShowing(),
            GlassesLink.parked || TalkState.running || Prefs.glassesOff || !Prefs.mirrorTranscript || GlassCamera.on || PhotoAttach.running || micHold || AwayEar.on,
            GlassesLink.battLevel())
        if (on != was) {
            if (on) DiagLog.add("聽一句", "語音沒開：請小幫手等「Hey Claude」或「進口袋」")
            else {
                DiagLog.add("聽一句", "先不等「Hey Claude」了：${RestEar.why}")
                if (!GlassesLink.parked && !micHold && !AwayEar.on) HelperLink.ear(false)
            }
        }
        // 剛開始、聽滿一小時、或中間被別的流程關掉：再叫它聽。最多五秒叫一次
        if (on && !HelperLink.earOn && now - restAskAt > 5_000L) { restAskAt = now; HelperLink.ear(true) }
    }

    /**
     * 只看不改：小米自己多管的一個權限「背景彈出介面」（代號 10021）有沒有開。
     * 沒開的時候，GlassTalk 不在畫面上就叫不出別的 App，而且系統不會說出錯（12-26 20:24 兩次「Hey Claude」都聽到了，Claude 卻沒出來）。
     */
    private fun popAllowed(): String = try {
        val ops = getSystemService(Context.APP_OPS_SERVICE)
        val m = android.app.AppOpsManager::class.java.getMethod("checkOpNoThrow", Integer.TYPE, Integer.TYPE, String::class.java)
        when (val r = m.invoke(ops, 10021, android.os.Process.myUid(), packageName) as Int) { 0 -> "有開"; 1 -> "沒開"; else -> "沒開（$r）" }
    } catch (t: Throwable) { "問不到（" + t.javaClass.simpleName + "）" }

    /** 把 Claude 叫回最前面。pocket＝順便進口袋模式（JJ 12-26 16:25 要的）。then＝Claude 出來之後要做的事。 */
    private fun bringClaude(pocket: Boolean, then: (() -> Unit)? = null) {
        try {
            val it = packageManager.getLaunchIntentForPackage(if (gptOn) pal.pkg else "com.anthropic.claude") ?: return
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            DiagLog.add("口袋", (if (gptOn) "叫 ${pal.name} 出來" else "叫 Claude 出來") + "（小米的「背景彈出介面」權限：" + popAllowed() + "）")
            startActivity(it)
        } catch (t: Throwable) { DiagLog.error("口袋", "叫不回 Claude", t); callFail("叫不出來"); return }
        if (!pocket && then == null) return
        // 0.99.41（JJ 12-28 15:44、16:03 點三下回來，沒有進口袋模式）：手機暗著叫亮的時候，有時候被一個系統的畫面（android）蓋住十幾秒，
        // Claude 其實已經叫出來了，只是在它下面。以前 8 秒就放棄，現在等到 25 秒，它一讓開就接著做
        val from = System.currentTimeMillis()
        var until = from + 25_000L
        var told = false
        // 0.99.71：被系統那一層蓋住的時候最多等兩分鐘，它一讓開就接著做（12-30 14:35:36 拿起手機 Claude 就在那裡，可是我們 25 秒就放棄了，要再喊一次）
        var cover = 0L
        var gone = 0L
        // 0.99.79：叫 Claude 的路上手機螢幕又暗掉（12-31 16:29:08，鎖剛過去兩秒就暗了），以前就在那裡乾等 25 秒。
        // 現在再叫亮一次、不用密碼就滑開、再叫一次 Claude。只做一次：又暗掉就是他自己按的，不跟他搶
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        var litAt = 0L
        var slid = 0
        var slidAt = 0L
        var again = false
        main.postDelayed(object : Runnable {
            override fun run() {
                if (pocket && pocketView != null || GlassesLink.parked) return
                val t = System.currentTimeMillis()
                if (litAt == 0L) {
                    if (!pm.isInteractive) {
                        litAt = t; until = maxOf(until, t + 12_000L)
                        DiagLog.add("口袋", "叫 Claude 的路上手機螢幕暗掉了：再叫亮一次")
                        lightUp(pm)
                    }
                } else if (!again && pm.isInteractive && t - litAt > 700L) {
                    if (km.isKeyguardLocked) {
                        if (!km.isDeviceLocked && slid < 3 && t - slidAt > 2_000L) { slid++; slidAt = t; PhoneLook.slideOpen(if (slid == 1) null else screenSize()) }
                    } else {
                        again = true
                        if (!claudeOnScreen()) try {
                            packageManager.getLaunchIntentForPackage(if (gptOn) pal.pkg else "com.anthropic.claude")?.let {
                                startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                                DiagLog.add("口袋", "螢幕亮回來了，再叫一次")
                            }
                        } catch (e: Throwable) { DiagLog.error("口袋", "再叫一次沒成", e) }
                    }
                }
                val sys = try { rootInActiveWindow?.packageName?.toString() == "android" } catch (_: Throwable) { false }
                if (sys) {
                    gone = 0L
                    if (cover == 0L && t - from > 2_500L) {
                        cover = t
                        until = from + 120_000L
                        // 0.99.72：看那一層的名字，不看上緣那個感應器。12-30 16:25 到 16:42 五次都蓋著，感應器卻說「沒有被遮住」
                        CoverLook.windows { guard ->
                            if (callAt != 0L && gone == 0L) {
                                callLong = true
                                callCover = System.currentTimeMillis()
                                callTop = if (guard) "手機被蓋住了" else "手機停在系統的畫面"
                                callBig = if (guard) "從口袋拿出來一下" else "看一下手機"
                            }
                        }
                        CoverLook.near(this@MirrorService) { near ->
                            DiagLog.add("擋住", "叫了 Claude，被系統的畫面蓋住。手機上緣：" + (if (near == true) "被遮住（像在口袋裡或蓋著）" else if (near == false) "沒有被遮住" else "問不到"))
                        }
                    }
                } else if (cover != 0L) {
                    if (gone == 0L) { gone = t; until = minOf(until, t + 6_000L); if (callAt != 0L) { callBig = ""; callCover = 0L; callTop = "好了，接著做" }; DiagLog.add("擋住", "系統那一層讓開了（擋了 ${t - from} 毫秒）") }
                }
                if (!told && System.currentTimeMillis() - from > 8_000L) { told = true; DiagLog.add("口袋", "叫了 Claude，8 秒還沒看到，繼續等。擋在前面的：" + coverText()) }
                if (claudeOnScreen()) { main.postDelayed({ if (claudeOnScreen()) { if (then != null) then() else enterPocket() } }, 700L); return }
                if (System.currentTimeMillis() < until) main.postDelayed(this, 400L)
                else { DiagLog.add("口袋", "叫了 Claude，等了 ${(System.currentTimeMillis() - from) / 1000} 秒沒出現。鎖著=" + (getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked + "，小米的「背景彈出介面」權限：" + popAllowed()); callFail(if (cover != 0L && gone == 0L) "手機一直被蓋住" else "手機畫面叫不出來") }
            }
        }, 600L)
    }

    /** 擋在前面的是什麼。只有系統自己的畫面（android）才記上面的字，別的 App 只記名字。 */
    private fun coverText(): String {
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return "看不到"
        val pkg = root.packageName?.toString().orEmpty()
        if (pkg != "android") return pkg
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 20 || sb.length > 80) return
            (n.text ?: n.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append(it).append("｜") }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1)
        }
        walk(root, 0)
        return "android「" + sb.toString().take(80) + "」"
    }

    private fun releaseHold(why: String, stillMuted: Boolean) {
        if (!micHold) return
        micHold = false
        if (sysMuted) sysMute(false, why)
        mutedByUs = stillMuted
        main.removeCallbacks(muteWatch)
        DiagLog.add("麥克風", "不用再等「收音」了：$why")
        if (!GlassesLink.parked && !AwayEar.on) HelperLink.ear(false)
    }

    /** 退出鏡片那一下沒靜到音（Claude 正在講話、或畫面一時讀不到）：接下來 40 秒每秒再看一次，麥克風一開就按掉。 */
    private val muteWatch = object : Runnable {
        override fun run() {
            if ((!GlassesLink.parked && !micHold) || mutedByUs || sysMuted) return
            if (System.currentTimeMillis() > muteWatchUntil) {
                DiagLog.add("鏡腿", "退出後 40 秒內麥克風都沒有變成開著，不再盯（可能本來就是你自己關的）")
                return
            }
            val wasQuiet = quietScan
            quietScan = true
            val r = try { setCallMute(true) } catch (_: Throwable) { "出錯" } finally { quietScan = wasQuiet }
            if (mutedByUs) {
                DiagLog.add("鏡腿", "補按靜音成功：$r")
                return
            }
            // 還沒按到就離開 Claude 了：從手機系統關
            shutMic(r, "還沒關到就離開 Claude 的畫面")
            if (sysMuted) return
            main.postDelayed(this, 1000L)
        }
    }

    /**
     * 兩邊對不上的時候補救：鏡片已經回來（沒退出），可是麥克風還停在我們上次幫忙關的狀態。
     * 會發生在 GlassTalk 中途被關掉重開、或回來那一下剛好讀不到 Claude 畫面。看得到 Claude 畫面時就把它開回去。
     */
    private fun fixMuteIfCrossed() {
        if (gptOn) return
        if (!mutedByUs || GlassesLink.parked || micHold) return
        val now = System.currentTimeMillis()
        if (now - lastMuteFixAt < 3000L) return
        lastMuteFixAt = now
        val r = setCallMute(false)
        if (!mutedByUs) DiagLog.add("鏡腿", "鏡片在、麥克風卻還關著，補開：$r")
    }

    private fun muteKind(label: String): Int {
        val l = label.lowercase()
        val un = listOf("unmute", "取消靜音", "取消静音", "解除靜音", "解除静音", "開啟麥克風", "开启麦克风", "打開麥克風", "打开麦克风", "turn on mic")
        val mu = listOf("mute", "靜音", "静音", "關閉麥克風", "关闭麦克风", "turn off mic")
        val mic = listOf("麥克風", "麦克风", "microphone")
        return when {
            un.any { l.contains(it) } -> 2      // 現在是靜音中，按下去會打開
            mu.any { l.contains(it) } -> 1      // 現在開著，按下去會靜音
            mic.any { l.contains(it) } || l == "mic" -> 3   // 只寫麥克風，看不出狀態
            else -> 0
        }
    }

    private fun clickUp(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 5) {
            if (n.isClickable) return try { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
            n = n.parent
            hops++
        }
        return false
    }

    /**
     * 連點三下退出時，順便按 Claude 通話畫面的麥克風靜音；回來時按回去。
     * 只找按鈕的名稱（靜音／麥克風這類字），不讀對話內容。找不到時把畫面上短短的按鈕名稱記下來，之後好對照。
     */
    // 0.99.37（JJ 12-28 15:29「你剛剛又沒有把靜音鍵打開？」「為什麼那時候麥克風是關著？」）：
    // 系統會把畫面上每顆鈕的樣子先存著，Claude 那顆麥克風鈕變了卻不一定會通知，存著的就變成舊的。
    // 15:19:15 從 Rokid 那邊回來，存的還是「開著」，就沒有按，其實是關的；15:28:16 喊 Hey Claude 按開了，存的還是「關著」，
    // 15:28:25 再喊一次又按一下，反而關掉。所以看之前一定要叫它去問 Claude 現在真正的樣子。
    private var staleSaidAt = 0L
    private var staleSaid: Boolean? = null
    private fun fresh(n: AccessibilityNodeInfo) {
        val was = n.isChecked
        val ok = try { n.refresh() } catch (_: Throwable) { false }
        val now = System.currentTimeMillis()
        // 0.99.44：人在 Rokid 那邊、畫面停在 Claude 的時候，每兩秒多就記一次一樣的，把別的紀錄擠掉。一樣的十分鐘記一次就好
        if (ok && was != n.isChecked && (staleSaid != n.isChecked || now - staleSaidAt > 600_000L)) {
            staleSaidAt = now; staleSaid = n.isChecked
            DiagLog.add("麥克風", "存著的樣子是舊的：存的是" + (if (was) "開著" else "關著") + "，真正是" + (if (n.isChecked) "開著" else "關著"))
        }
    }
    private var openedAt = 0L
    private var guardAt = 0L
    private var pressedAt = 0L
    /** 人在 Rokid 那邊，他自己到手機上把麥克風按開：照他的，不要再關。 */
    private var handOpen = false
    /** 按完隔一下，再問一次真正的樣子。沒有變成要的樣子就再補，不會盲按。 */
    private fun recheck(n: AccessibilityNodeInfo, mute: Boolean) {
        pressedAt = System.currentTimeMillis()
        if (!mute) openedAt = pressedAt
        main.postDelayed({
            val ok = try { n.refresh() } catch (_: Throwable) { false }
            if (!ok) return@postDelayed
            val good = n.isChecked != mute
            DiagLog.add("麥克風", "按完再看一次：" + (if (n.isChecked) "開著" else "關著") + (if (good) "，對了" else "，沒有變，再補"))
            if (good) return@postDelayed
            if (!mute) { if (!micHold && !GlassesLink.parked) { mutedByUs = true; lastMuteFixAt = 0L; fixMuteIfCrossed() } }
            else if (micHold || GlassesLink.parked) { mutedByUs = false; muteWatchUntil = System.currentTimeMillis() + 40_000L; main.removeCallbacks(muteWatch); main.post(muteWatch) }
        }, 1_200L)
    }

    private fun setCallMute(mute: Boolean): String {
        // 0.99.64（JJ 12-29 19:39「ChatGPT 也有靜音鍵，該怎麼處理呢？也可以說靜音嗎？」）：以前這裡只回一句話、什麼都沒關，鏡片卻畫成靜音。
        // ChatGPT 這邊「關」一律關手機系統的麥克風：關了讀得回來，手機暗著、停在別的 App 都有效。它自己那顆鈕只有他用手按（見 gptLook）
        if (gptOn) {
            mutedByUs = false
            if (mute) {
                gptWantOn = false
                if (!gptTalking()) return "${pal.name} 沒有在通話"
                if (sysMuted) return "${pal.name}：本來就關著"
                sysMute(true, pal.name); return "${pal.name}：從手機系統關掉了"
            }
            if (!sysMuted) return "${pal.name}：系統的本來就開著"
            sysMute(false, pal.name); return "${pal.name}：打開了"
        }
        if (!mute && !mutedByUs) return "不是我們關的，不動"
        MicTruth.touched(System.currentTimeMillis())
        val root = findClaudeRoot() ?: return "讀不到 Claude 畫面（要停在通話畫面、螢幕亮著），沒按到"
        val found = ArrayList<Pair<AccessibilityNodeInfo, Int>>()
        val names = ArrayList<String>()
        // 紀錄顯示 Claude 通話畫面的麥克風鈕沒有帶「靜音／麥克風」這類名稱，所以多留一條路：用位置認。
        // 截圖上它是畫面正中間偏下的一顆圓鈕（橫向置中、高度約在 88%），下面那排（加號、叉叉）在 96%。
        val screen = android.graphics.Rect()
        root.getBoundsInScreen(screen)
        var byPlace: AccessibilityNodeInfo? = null
        var byPlaceNote = ""
        val r = android.graphics.Rect()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (n.isClickable && screen.width() > 0 && screen.height() > 0) {
                n.getBoundsInScreen(r)
                val cx = (r.centerX() - screen.left).toFloat() / screen.width()
                val cy = (r.centerY() - screen.top).toFloat() / screen.height()
                val ratio = if (r.height() > 0) r.width().toFloat() / r.height() else 0f
                if (cx in 0.40f..0.60f && cy in 0.80f..0.93f && ratio in 0.7f..1.4f &&
                    r.width() < screen.width() * 0.3f && r.width() > screen.width() * 0.06f && n.text.isNullOrEmpty()
                ) {
                    byPlace = n
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    byPlaceNote = "名稱「" + d.take(30) + "」 選取=" + n.isSelected + " 勾選=" + n.isChecked +
                        " 位置=" + (cx * 100).toInt() + "%," + (cy * 100).toInt() + "%"
                }
            }
            val label = (n.contentDescription ?: n.text)?.toString()?.trim().orEmpty()
            if (label.isNotEmpty() && label.length <= 24) {
                val k = muteKind(label)
                if (k != 0) found.add(n to k)
                else if (n.isClickable && label.length <= 12 && names.size < 14) names.add(label)
            }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1)
        }
        walk(root, 0)
        val canMute = found.firstOrNull { it.second == 1 }?.first
        val canUnmute = found.firstOrNull { it.second == 2 }?.first
        // 紀錄確認：Claude 通話畫面那顆就叫「麥克風」，而且帶勾選狀態：勾選=開著，沒勾選=靜音中。
        // 有勾選狀態就照狀態做，不會把使用者自己先關的麥克風反過來打開。
        val toggle = (found.firstOrNull { it.second == 3 && it.first.isCheckable }?.first)
            ?: byPlace?.takeIf { it.isCheckable }
        if (toggle != null) {
            fresh(toggle)
            val on = toggle.isChecked
            val state = "（勾選=" + on + " 可按=" + toggle.isEnabled + " 狀態=" +
                (try { toggle.stateDescription?.toString() } catch (_: Throwable) { null } ?: "無") + "）"
            if (mute) {
                // 紀錄顯示：沒勾選不一定是靜音，Claude 自己在講話的時候這顆也會顯示沒勾選，
                // 那時不按，等它講完麥克風又開了，就漏音。所以這裡先不動，外面會每秒再看一次，一變成開著就按。
                if (!on) { mutedByUs = false; return "麥克風現在顯示關著，先不動，繼續盯" + state }
                mutedByUs = clickUp(toggle)
                if (mutedByUs) recheck(toggle, true)
                return if (mutedByUs) "已靜音（麥克風鈕，原本開著）" else "找到麥克風鈕但按不下去"
            }
            if (on) { mutedByUs = false; return "麥克風已經是開的，不動" }
            val ok = clickUp(toggle)
            if (ok) { mutedByUs = false; recheck(toggle, false) }
            return if (ok) "已取消靜音（麥克風鈕）" else "找到麥克風鈕但按不下去"
        }
        val plain = if (callActive()) found.firstOrNull { it.second == 3 }?.first else null
        if (mute) {
            if (canMute != null) { mutedByUs = clickUp(canMute); return if (mutedByUs) "已按靜音" else "找到靜音鈕但按不下去" }
            if (canUnmute != null) { mutedByUs = false; return "本來就靜音了，不動" }
            if (plain != null) { mutedByUs = clickUp(plain); return if (mutedByUs) "按了麥克風鈕（看不出狀態，當成已靜音）" else "找到麥克風鈕但按不下去" }
            val bp = byPlace
            if (bp != null) { mutedByUs = clickUp(bp); return (if (mutedByUs) "用位置找到中間那顆並按下（當成已靜音）" else "用位置找到中間那顆但按不下去") + "：" + byPlaceNote }
            return "找不到靜音鈕。畫面上的按鈕：" + names.joinToString("、").ifEmpty { "（沒有短名稱的按鈕）" }
        }
        mutedByUs = false
        if (canUnmute != null) return if (clickUp(canUnmute)) "已取消靜音" else "找到取消靜音鈕但按不下去"
        if (canMute != null) return "麥克風已經是開的，不動"
        if (plain != null) return if (clickUp(plain)) "按了麥克風鈕（當成已打開）" else "找到麥克風鈕但按不下去"
        val bp = byPlace
        if (bp != null) return (if (clickUp(bp)) "用位置找到中間那顆並按下（當成已打開）" else "用位置找到中間那顆但按不下去") + "：" + byPlaceNote
        return "找不到取消靜音鈕。畫面上的按鈕：" + names.joinToString("、").ifEmpty { "（沒有短名稱的按鈕）" }
    }

    private val tapTimes = ArrayList<Long>()
    private var lastToggleAt = 0L

    /**
     * 連點三下：每一下觸碰都會送一個 KEY_DASHBOARD。0.6 秒內接著來的算同一串，湊滿三下就切換。
     * 滑動也會先送 KEY_DASHBOARD，所以一看到方向鍵就把這串作廢，免得連滑三次被當成連點三下。
     */
    private fun tripleTap(key: String, now: Long): Boolean {
        if (key == "KEY_LEFT" || key == "KEY_UP" || key == "KEY_RIGHT" || key == "KEY_DOWN") {
            tapTimes.clear()
            return false
        }
        if (key != "KEY_DASHBOARD") return false
        // 你在手機上按了「中斷眼鏡」的時候，鏡腿怎麼點都不算。
        // 不然你在眼鏡自己的選單裡點來點去（每碰一下都會送這個鍵），湊滿三下就會被當成「回到鏡片」，又連回去。
        if (Prefs.glassesOff) {
            tapTimes.clear()
            return false
        }
        // 剛切換完的兩秒內不再算，免得一直點就來回切
        // 0.99.70：在 Rokid 那邊只等 1.2 秒。12-30 13:55:22 剛出去 1.8 秒就要回來，三下都沒算
        if (now - lastToggleAt < (if (GlassesLink.parked) 1200L else 2000L)) {
            tapTimes.clear()
            return false
        }
        // 0.99.69：人在 Rokid 那邊要回來的時候，第三下放寬到 0.85 秒。12-30 08:58:02 JJ 點三下，第三下離第二下 603 毫秒，差 3 毫秒沒算到，要再點一次。
        // 只放寬最後一下、只放寬「回來」；出去的那邊不動（那時候點兩下、點一下都有別的用處）。
        val gap = if (GlassesLink.parked && tapTimes.size == 2) 850L else 600L
        if (tapTimes.isNotEmpty() && now - tapTimes.last() > gap) tapTimes.clear()
        tapTimes.add(now)
        if (tapTimes.size < 3) return false
        lastTripleGaps = "${tapTimes[1] - tapTimes[0]}、${tapTimes[2] - tapTimes[1]} 毫秒"
        tapTimes.clear()
        lastToggleAt = now
        return true
    }

    // 0.56.0：連點三下退下時，連 Claude 的聲音也關掉；回來時調回原本的音量。
    // 0.60.4：這三個改成存在手機上，GlassTalk 被重啟（例如自動裝新版）也不會忘。
    // 12-24 19:00 量到：點三下把通話音量 15 壓到 1 → 19:01 裝新版、GlassTalk 重啟、忘了原本是 15
    // → 之後每次點三下都把「1」當成原本的音量，還原也還原成 1，聲音就一直很小。
    private var hushStream: Int
        get() = Prefs.hushStream
        set(v) { Prefs.hushStream = v }
    private var hushSaved: Int
        get() = Prefs.hushSaved
        set(v) { Prefs.hushSaved = v }
    private var hushMuted: Boolean
        get() = Prefs.hushMuted
        set(v) { Prefs.hushMuted = v }

    /** 把 Claude 現在出聲的那一條音量關掉（關不到零就壓到最小），回來時還原。回傳一句給紀錄看的話。 */
    private fun hushClaude(hush: Boolean): String {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (!hush) {
                if (hushStream < 0) return "沒有動過音量，不用還原"
                val st = hushStream; val back = hushSaved
                if (hushMuted) try { am.adjustStreamVolume(st, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Throwable) {}
                try { am.setStreamVolume(st, back, 0) } catch (_: Throwable) {}
                hushStream = -1; hushSaved = -1; hushMuted = false
                // 0.60.2：12-24 17:38 量到——通話中點三下把藍牙通話壓到 1，之後通話先結束了才點回來，
                // 這時「還原」設不進去（通話那條線不在，系統讀回來還說是 15），下一通電話一開就是 1，很小聲。
                // 所以通話那兩條還原時多記一筆：下次進入通話、音量還停在我們壓的 1 以下，就再補設一次。
                if (st != AudioManager.STREAM_MUSIC && back > 1) { hushRedoStream = st; hushRedoTo = back }
                return "音量還原，現在 ${am.getStreamVolume(st)}（原本 $back）靜音=${try { am.isStreamMute(st) } catch (_: Throwable) { false }}"
            }
            if (hushStream >= 0) return "已經關著了"
            val inCall = am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_IN_CALL
            val stream = if (!inCall) AudioManager.STREAM_MUSIC else if (am.isBluetoothScoOn) 6 else AudioManager.STREAM_VOICE_CALL
            val name = when (stream) { AudioManager.STREAM_MUSIC -> "媒體"; 6 -> "藍牙通話"; else -> "通話" }
            val before = am.getStreamVolume(stream)
            // 0.99.70：12-30 13:30:40 通話剛開，上一次壓低的還沒補回來就又點三下，把「1」當成原本的音量，之後 Claude 一直很小聲
            val real = stream != AudioManager.STREAM_MUSIC && before <= 1
            if (stream != AudioManager.STREAM_MUSIC && before > 1) Prefs.callGood = before
            hushStream = stream; hushSaved = if (real) goodCall(am, stream) else before
            // 先試「靜音」；系統不給就試設成 0；再不行就壓到最小的 1（通話那條很多手機不准到 0）
            try { am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0) } catch (_: Throwable) {}
            val muted = try { am.isStreamMute(stream) } catch (_: Throwable) { false }
            hushMuted = muted
            var how = if (muted) "靜音成功" else "系統不讓這一條靜音"
            if (!muted) {
                try { am.setStreamVolume(stream, 0, 0) } catch (_: Throwable) {}
                if (am.getStreamVolume(stream) > 0) try { am.setStreamVolume(stream, 1, 0) } catch (_: Throwable) {}
                how += "，改成調音量"
            }
            "$name：$how，$before → ${am.getStreamVolume(stream)}（最小能到 ${try { if (android.os.Build.VERSION.SDK_INT >= 28) am.getStreamMinVolume(stream) else 0 } catch (_: Throwable) { -1 }}）靜音=$muted"
        } catch (t: Throwable) {
            "關聲音失敗：" + t.javaClass.simpleName
        }
    }

    private fun goodCall(am: AudioManager, stream: Int): Int { val max = am.getStreamMaxVolume(stream); return if (Prefs.callGood > 1) Prefs.callGood.coerceAtMost(max) else max }

    /**
     * 0.99.76（JJ 12-30 17:25「你大聲一點好不好？」）：人在 Rokid 那邊，他自己在手機上把麥克風打開，就是要跟 Claude 講話。
     * 以前只照他的打開麥克風，點三下出去時壓到 1 的音量沒有還，17:15 到 17:25 都幾乎聽不到。
     */
    private fun loudAgain() {
        DiagLog.add("鏡腿", "你自己打開麥克風，聲音也還你：" + hushClaude(false))
        main.postDelayed({ fixLowCall() }, 1_200L)
        main.postDelayed({ fixLowCall() }, 5_000L)
    }

    /** 0.99.70：在通話、鏡片在我們這邊、沒有壓低音量，通話音量卻停在我們壓的 1：補回來。 */
    private fun fixLowCall() {
        if (hushStream >= 0 || GlassesLink.parked && !handOpen || (!AwayEar.voice && !gptOn)) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) return
            val st = if (am.isBluetoothScoOn) 6 else AudioManager.STREAM_VOICE_CALL
            val cur = am.getStreamVolume(st)
            if (cur > 1) return
            am.setStreamVolume(st, goodCall(am, st), 0)
            DiagLog.add("鏡腿", "Claude 的聲音：通話音量停在 $cur，沒有人要壓低它，補回 ${am.getStreamVolume(st)}")
        } catch (_: Throwable) {
        }
    }

    private var hushRedoStream = -1
    private var hushRedoTo = -1

    /** 進入通話後叫一次：之前還原沒設進去的通話音量，這時補設。 */
    private fun redoHushRestore() {
        val st = hushRedoStream; val to = hushRedoTo
        if (st < 0 || hushStream >= 0) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.mode != AudioManager.MODE_IN_COMMUNICATION && am.mode != AudioManager.MODE_IN_CALL) return
            val real = if (am.isBluetoothScoOn) 6 else AudioManager.STREAM_VOICE_CALL
            val cur = am.getStreamVolume(real)
            hushRedoStream = -1; hushRedoTo = -1
            if (cur <= 1) {
                am.setStreamVolume(real, to.coerceAtMost(am.getStreamMaxVolume(real)), 0)
                DiagLog.add("鏡腿", "Claude 的聲音：通話音量還停在 $cur（上次點三下壓的，還原沒設進去），現在補回 ${am.getStreamVolume(real)}")
            }
        } catch (_: Throwable) {
        }
    }

    // ── 0.99.38 麥克風只有一套規矩（JJ 12-28 15:50「我們是有區分人按的還是誰按的嗎？」、15:51「我想點三下通通回來應該是比較合理啦」）──
    // 一、他把 Claude 叫回來（Hey Claude、收音、傳訊息、我現在看到的這是什麼、點三下回來、叫 Claude 的按鈕）→ 一定打開，不分是誰關的。
    // 二、他要 Claude 別聽（靜音、點三下出去、去 Rokid 那邊、自己按那顆鈕）→ 關。
    // 三、只是看東西的（進口袋、顯示鏡片、關掉鏡片、錄鏡片、打開 Messenger）→ 麥克風不動。
    // 四、不是他叫的（Rokid 助理自己醒、自己結束、來電、時間到、小幫手斷線、換畫面）→ 維持原本的樣子，不可以自己打開。
    // 0.99.40（JJ 12-28 16:02「把所有的情況都列出來，不要讓我漏掉了」）：這四條在電腦上寫成一個模型，把畫面、誰關的、在哪一邊、口令全部組合走過一遍，
    // 找到的洞一次補完。改這裡以前，先改模型再跑一次（踩坑紀錄六十）。
    /** 他叫 Claude 回來了：不管是誰關的，都算我們的，看得到那顆鈕就按開（fixMuteIfCrossed）。 */
    private fun ownMic(how: String) {
        if (!AwayEar.voice || !MicTruth.buttonOff) return
        if (gptOn) { gptWantOn = true; gptBtnAt = 0L; return }        // ChatGPT 自己那顆被按掉了：gptLook 看得到就按開
        if (!mutedByUs) DiagLog.add("麥克風", "「$how」：麥克風關著，不管是誰關的都打開")
        mutedByUs = true
    }

    private fun doTripleToggle(park: Boolean, now: Long, auto: Boolean = false) {
        handOpen = false
        if (!park && !auto) ownMic("回到 Claude")
        if (!auto) RokidTurn.handsOff()
        GlassesLink.setParked(park)
        // JJ 說過「靜音」、又是 Rokid 助理自己醒來那種自動讓開：麥克風照他說的一直關著，回來也不開
        if (auto && micHold) {
            HelperLink.ear(true)
            lockMic("你說了靜音")
            DiagLog.add("鏡腿", "Claude 通話麥克風：你說了靜音，照樣關著")
        } else {
            HelperLink.ear(park)
            val held = micHold
            if (held) { micHold = false; mutedByUs = !gptOn && MicTruth.buttonOff }      // 那次關的是系統的麥克風，就不是按 Claude 那顆
            val r = if (held && park) "本來就關著（你說的靜音）" else setCallMute(park)
            DiagLog.add("鏡腿", "Claude 通話麥克風：$r")
            // 0.88.6：12-27 14:20:34 JJ 點三下的時候手機停在 Messenger，按不到 Claude 那顆鈕，麥克風就一直開著，
            // 他跟同事講的話全收進來。按不到就跟說「靜音」一樣，改從手機系統關；回來再打開。
            if (park) { if (!held) shutMic(r, "點三下的時候按不到 Claude 的麥克風鈕") else lockMic("去 Rokid 那邊，看不到 Claude 那顆鈕") }
            else if (sysMuted) sysMute(false, "回到 Claude 這邊")
        }
        DiagLog.add("鏡腿", "Claude 的聲音：" + hushClaude(park))
        if (!park) { main.postDelayed({ fixLowCall() }, 400L); main.postDelayed({ fixLowCall() }, 3_500L) }
        // 0.99.70：還在叫 Claude 就點三下出去：後面開語音、進口袋模式那幾步不要再做（12-30 13:55:20 人已經出去了，語音還是在後面被打開）
        else if (!auto && callAt != 0L && callWho == "Claude") { callStop("你點三下出去了"); voiceJob++ }
        main.removeCallbacks(muteWatch)
        if (park && !mutedByUs && !sysMuted) {
            muteWatchUntil = now + 40_000L
            main.postDelayed(muteWatch, 1000L)
        }
        if (!park) {
            transcriptBack = 0
            transcriptHidden = false
            transcriptShown = ""
            if (Prefs.mirrorTranscript) showTranscript() else GlassesLink.resend()
        }
    }

    /**
     * 0.55.2：小幫手自己認到連點三下（它用眼鏡上的時間算，最準），把畫面收了。
     * 12-24 12:02 量到：三下的訊號經過無線傳到手機時擠在一起，手機這邊只數到兩下，
     * 結果鏡片收了、手機卻沒靜音也沒「退下」。所以小幫手說是三下、手機這邊又沒在剛剛切過，就照小幫手的算。
     */
    private fun onHelperTriple() {
        val now = System.currentTimeMillis()
        if (TalkState.running || Prefs.glassesOff) return
        if (now - lastToggleAt < 1500L) return        // 手機這邊自己也數到了，已經切過
        if (GlassesLink.parked) return
        lastToggleAt = now
        tapTimes.clear()
        DiagLog.add("鏡腿", "連點三下（小幫手認到的，手機這邊沒湊滿三下）：退出鏡片，交還給 Rokid")
        doTripleToggle(true, now)
    }

    /**
     * 0.99.67（JJ 12-30 08:08「剛剛我點了好幾次，點三下都沒有回到這邊來」）：人在 Rokid 那邊，小幫手數到三下，就照它的回來。
     * 它用眼鏡自己的時間算，把「點亮鏡片」的那一下也算進去；手機自己數的照舊留著，哪一邊先數到都行。
     */
    private fun onHelperBack(gaps: String) {
        val now = System.currentTimeMillis()
        val wait = now - lastToggleAt
        DiagLog.add("鏡腿", "小幫手也數到三下（$gaps）" + (if (!GlassesLink.parked) "，已經在鏡片這邊，不用動" else if (wait < 1000L) "，剛切過 $wait 毫秒，不算" else ""))
        if (TalkState.running || Prefs.glassesOff || !GlassesLink.parked) return
        if (wait < 1000L) return
        if (GlassesLink.callShowing() || GlassCamera.on) return
        lastToggleAt = now
        tapTimes.clear()
        DiagLog.add("鏡腿", "連點三下（小幫手數的，$gaps）：回到鏡片")
        doTripleToggle(false, now)
        tripleBack()
    }

    /**
     * 點三下回來以後：Claude 不在眼前、或語音沒開，要等三四秒，鏡片先說「回來了，正在呼叫 Claude」（0.99.70）。
     * 12-30 13:55 JJ「你能幫我看一下剛剛點三下畫面是怎樣」：13:55:16 點三下回來，鏡片三秒多沒東西，他以為沒成又點三下，就又跑出去了。13:30 也一樣。
     */
    private fun tripleBack() {
        if (!Prefs.mirrorTranscript) return
        val mode = audioMode()
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) return
        if (gptOn) { if (!screenOn || !claudeOnScreen()) callStart("回來了", pal.name, plain = true) }
        else if (!AwayEar.voice || !screenOn || !claudeOnScreen() || cutNow()) { callStart(if (cutNow()) "剛剛斷線了" else "回來了", "Claude"); callFront = true; ghostCall() }
        openVoice("連點三下回來")
    }

    /** 0.71.0：說「去 Rokid 那邊」。跟連點三下退出走同一段，差別只在是用講的。 */
    private fun voiceLeave() {
        val now = System.currentTimeMillis()
        if (GlassesLink.parked && RokidTurn.mine) { RokidTurn.stay(); shutHere("去 Rokid 那邊"); return }
        if (TalkState.running || Prefs.glassesOff || GlassesLink.parked) return
        if (GlassesLink.callShowing() || GlassCamera.on || now - lastToggleAt < 1500L) return
        lastToggleAt = now
        tapTimes.clear()
        DiagLog.add("鏡腿", "用講的退出鏡片，交還給 Rokid（回來：說「回 Claude」或連點三下）")
        doTripleToggle(true, now)
    }

    /** 人在 Rokid 那邊，麥克風卻開著：關掉。 */
    private fun shutHere(how: String) {
        if (!AwayEar.voice || sysMuted || !gptOn && MicTruth.buttonOff) return
        val loud = handOpen
        handOpen = false; mutedByUs = false
        val r = setCallMute(true)
        if (loud) DiagLog.add("鏡腿", "Claude 的聲音：" + hushClaude(true))      // 他自己開麥克風的時候把聲音還給他了（loudAgain），關回去就再壓小
        DiagLog.add("麥克風", "聽到「$how」，人已經在 Rokid 那邊，麥克風還開著：$r")
        shutMic(r, "現在按不到 Claude 的麥克風鈕")
    }

    private var claudeWasFront = false

    /** 0.74.0：在 Claude 這邊把 Rokid 助理叫醒了，鏡片讓給它（見 RokidTurn）。 */
    private fun rokidLeave(): Boolean {
        val now = System.currentTimeMillis()
        if (!Prefs.mirrorTranscript || TalkState.running || Prefs.glassesOff || GlassesLink.parked) return false
        if (GlassesLink.callShowing() || GlassCamera.on || PhotoAttach.running || now - lastToggleAt < 1500L) return false
        lastToggleAt = now
        tapTimes.clear()
        claudeWasFront = try { claudeOnScreen() } catch (_: Throwable) { false }
        doTripleToggle(true, now, auto = true)
        return true
    }

    private fun rokidBack(): Boolean {
        if (!GlassesLink.parked) return false
        val now = System.currentTimeMillis()
        lastToggleAt = now
        tapTimes.clear()
        doTripleToggle(false, now, auto = true)
        // 叫 Rokid 打電話的話，手機上會停在通話畫面或桌面。讓出去之前 Claude 在最前面，就把它叫回來，麥克風才開得回去（fixMuteIfCrossed 會補開）
        if (claudeWasFront) main.postDelayed({
            try {
                if (!GlassesLink.parked && !claudeOnScreen()) packageManager.getLaunchIntentForPackage("com.anthropic.claude")?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    startActivity(it)
                    DiagLog.add("Rokid 助理", "Claude 不在最前面，叫它回來")
                }
            } catch (_: Throwable) {}
        }, 1000L)
        return true
    }

    // ── 0.99.15：喊「Hey Claude」，鏡片跳出小幽靈「我在聽」（JJ 12-27 20:45 想的，20:53 選的樣子）──
    // 只有 Claude 真的聽得到了才出來：語音開著、麥克風沒關。還沒好（語音沒開、麥克風還關著）就等到好了才出來，最多等 20 秒。
    // 出來之後至少轉一輪（2.1 秒）；Claude 有新的字、或你又開始講話，就讓開；都沒有就五秒自己走。
    private var ghostAskAt = 0L
    private var ghostAt = 0L
    private var ghostSeen = 0
    private var ghostBot = false         // 0.99.62：這次出來的是 ChatGPT 的小機器人（JJ 12-29 19:13 選的），不是小幽靈
    private fun ghostLines() = if (ghostBot) transcript.entries.size else claudeLines()

    /** ChatGPT 接好了：小機器人出來說「ChatGPT 在聽」。什麼時候走，跟小幽靈同一套。小幫手太舊就回 false。 */
    private fun robotCall(): Boolean {
        if (!HelperLink.canRobot() || !Prefs.mirrorTranscript) return false
        if (ghostAt != 0L) ghostStop("換小機器人")
        ghostBot = true
        ghostAskAt = System.currentTimeMillis()
        main.removeCallbacks(ghostTick)
        main.postDelayed(ghostTick, 60L)
        return true
    }
    private fun claudeLines() = transcript.entries.count { !it.user }
    private fun claudeHears() = AwayEar.voice && (callActive() || someoneRecording()) && !sysMuted && !micHold && !MicTruth.buttonOff

    private fun ghostCall() {
        val now = System.currentTimeMillis()
        if (!HelperLink.canGhost() || !Prefs.mirrorTranscript) return
        if (now - ghostAskAt < 8_000L || ghostAt != 0L) return        // 同一句，小幫手跟字幕都會看到
        ghostAskAt = now
        ghostBot = false
        main.removeCallbacks(ghostTick)
        main.postDelayed(ghostTick, 60L)      // 等這一句該做的（從 Rokid 回來、開麥克風）先做
    }

    // ── 0.99.68：小幫手一聽到，鏡片馬上說「聽到了，正在呼叫 Claude」，接上了才換成「我在聽」──
    // JJ 12-30 08:53「能不能在我講 Hey Claude 之後，顯示一下提示正在呼叫 Claude 啊？因為我並不知道小幫手已經聽到，在幫我做事了」。
    // 那天 08:52:47 聽到、08:52:55 才出來「我在聽」，中間 8 秒鏡片什麼都沒有。版面用練習口令那一頁（上面小字、中間大字、一排點）。
    // 沒叫成就說沒叫成跟為什麼，不可以默默不見。別的提示（手機鎖了、Claude 還在忙）在的時候先讓它。
    private var callAt = 0L
    private var callWho = ""
    private var callTop = ""
    private var callPlain = false        // 不是要叫誰來聽（傳訊息、進口袋）：進了口袋模式就算好
    private var callJob = -1
    private var callWas = 0
    private var callShown = 0L
    private var callHid = false
    private var callBusy = false
    private var callVoiceAt = 0L
    private var callN = 0
    private var callLong = false         // 被系統的畫面蓋住，可以等久一點
    private var callCover = 0L           // 什麼時候開始提醒「從口袋拿出來」
    private var callBig = ""             // 不是空的就換掉「正在呼叫 誰」那一行
    private var callFront = false        // 點三下回來：要等 Claude 真的在最前面才算接上（語音本來就開著、手機停在別的 App 的時候）

    private fun callStart(top: String, who: String, plain: Boolean = false) {
        if (!HelperLink.canTeach() || !Prefs.mirrorTranscript) return
        val now = System.currentTimeMillis()
        if (callAt != 0L && callWho == who && now - callAt < 8_000L) { callJob = -1; return }      // 又喊了一次：接著等
        main.removeCallbacks(callTick)
        if (callShown == 0L) callN = 0
        callAt = now; callTop = top; callWho = who; callPlain = plain
        callJob = -1; callWas = voiceJob; callHid = false; callBusy = false; callVoiceAt = 0L; callFront = false; callLong = false; callBig = ""; callCover = 0L
        main.postDelayed(callTick, 250L)      // 本來就接著的，馬上就是「我在聽」，不用閃一下這一頁
    }

    private fun callStop(why: String, off: Boolean = true) {
        if (callAt == 0L) return
        if (callShown != 0L) {
            if (off) HelperLink.ghost(false)
            DiagLog.add("小幽靈", "「正在呼叫 $callWho」收掉：$why（從聽到算 ${System.currentTimeMillis() - callAt} 毫秒）")
        }
        callAt = 0L; callShown = 0L
        main.removeCallbacks(callTick)
    }

    /** 沒叫成：鏡片說為什麼。沒有在叫的時候什麼都不做。 */
    private fun callFail(why: String) {
        if (callAt == 0L) return
        val who = callWho
        callStop("沒叫成，$why")
        chatNote("沒有叫到 $who", why, 6_000L)
    }

    private fun callHears() = if (callWho != "Claude") gptOn && callWho == pal.name && gptReady && gptTalking() && !sysMuted && !micHold else !gptOn && claudeHears() && (!callFront || claudeOnScreen())

    private val callTick = object : Runnable {
        override fun run() {
            if (callAt == 0L) return
            val now = System.currentTimeMillis()
            val age = now - callAt
            if (callJob < 0) callJob = voiceJob else if (voiceJob != callJob) { callStop("換做別的事"); return }
            if (GlassesLink.parked || GlassesLink.callShowing() || TalkState.running || Prefs.glassesOff || GlassCamera.on ||
                PhotoAttach.holding() || MsgDraft.holding() || HelperLink.imageLive()) { callStop("鏡片給別的用"); return }
            if (callPlain) { if (pocketView != null && claudeOnScreen() && age > 1_200L) { callStop("進口袋模式了"); return } }
            else if (callHears() && age > 2_500L) { callStop("接上了"); return }      // 平常是 ghostTick 先換成「我在聽」，這裡是保險
            if (callVoiceAt != 0L && now - callVoiceAt > 12_000L) { if (callPlain) callStop("語音開了") else callFail(if (cutNow()) "連不上，可能是網路" else "語音開了，麥克風沒開"); return }
            val most = if (callBusy) 185_000L else if (callLong) 140_000L else if (callWho != "Claude") 90_000L else if (callJob == callWas) 27_000L else 70_000L
            // 語音開著就能講話，提醒 15 秒就好，不要一直佔著鏡片；bringClaude 自己會繼續等，一讓開就進口袋模式
            if (callCover != 0L && now - callCover > 15_000L && claudeHears()) { callStop("提醒過了，還蓋著"); return }
            if (age > most) { callFail("等太久了，再喊一次"); return }
            if (GlassesLink.noticeLive()) {
                if (callShown != 0L && !callHid) HelperLink.ghost(false)
                callHid = true
            } else {
                callHid = false
                HelperLink.ghostPage(callTop, callBig.ifEmpty { "正在呼叫 $callWho" }, callN % 3 + 1, 3, 3_000L, callWho != "Claude" && HelperLink.canRobot())
                callN++
                if (callShown == 0L) { callShown = now; DiagLog.add("小幽靈", "出來：正在呼叫 $callWho（聽到以後 $age 毫秒）") }
            }
            main.postDelayed(this, 450L)
        }
    }

    private fun ghostStop(why: String) {
        if (ghostAt != 0L) { HelperLink.ghost(false); DiagLog.add("小幽靈", "走了：$why（${System.currentTimeMillis() - ghostAt} 毫秒）") }
        ghostAt = 0L
        main.removeCallbacks(ghostTick)
    }

    private val ghostTick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val no = GlassesLink.parked || GlassesLink.callShowing() || TalkState.running || Prefs.glassesOff || GlassCamera.on ||
                PhotoAttach.holding() || MsgDraft.holding() || HelperLink.imageLive()
            if (ghostAt == 0L) {
                if (no) { DiagLog.add("小幽靈", "這次不出來（鏡片現在給別的用）"); return }
                if (now - ghostAskAt > (if (callAt != 0L) 190_000L else 20_000L)) { DiagLog.add("小幽靈", "等了 20 秒 Claude 還聽不到，不出來"); return }
                if (ghostBot && !gptOn) return
                if (if (ghostBot) gptReady && gptTalking() && !sysMuted && !micHold else !gptOn && claudeHears() && (callAt == 0L || !callFront || claudeOnScreen())) {
                    if (callShown != 0L && now - callShown < 900L) { main.postDelayed(this, 150L); return }      // 剛出來的「正在呼叫」至少看得到
                    callStop("接上了", off = false)
                    ghostAt = now
                    ghostSeen = ghostLines()
                    if (ghostBot) HelperLink.robot(6_000L, pal.name) else HelperLink.ghost(true, 6_000L)
                    DiagLog.add("小幽靈", "出來：" + (if (ghostBot) "小機器人，${pal.name} 在聽" else "我在聽") + "（喊完 ${now - ghostAskAt} 毫秒）")
                }
            } else {
                val age = now - ghostAt
                val live = transcriptLive.trim()
                if (no) { ghostStop("鏡片要給別的用"); return }
                if (age > 5_000L) { ghostStop("時間到"); return }
                if (ghostBot && !gptOn) { ghostStop("離開 ${pal.name}"); return }
                if (age > 2_100L && ghostLines() > ghostSeen) { ghostStop("有新的字"); return }
                if (age > 2_100L && live.isNotEmpty() && LensVoice.parse(live) != LensVoice.Cmd.HEY) { ghostStop("你在講話"); return }
            }
            main.postDelayed(this, 150L)
        }
    }

    /** 0.73.0：人在 Rokid 那邊，小幫手聽到「回 Claude」。跟連點三下回來走同一段。 */
    private fun voiceBack() {
        val now = System.currentTimeMillis()
        callStart("聽到了", "Claude")
        // 0.99.72（JJ 12-30 16:32「我剛剛把手機拿出來，你才跳口袋模式」、16:43「但是他沒有回，哦，有回來了」）：
        // 語音本來就開著、Claude 不在最前面的時候，以前馬上寫「我在聽」，其實畫面還沒回來。現在等 Claude 真的在最前面才算接上（跟點三下回來一樣）
        if (!screenOn || !claudeOnScreen()) callFront = true
        if (gptOn) { ghostCall(); gptLeave("Hey Claude"); return }
        // 0.99.30：12-28 13:22 喊了兩次都叫回來了，麥克風卻還關著（他自己用手關的）
        if (!GlassesLink.parked) ownMic("Hey Claude")
        ghostCall()
        // 0.82.0：語音沒開、小幫手在等這一句：一路做到底
        if (RestEar.on && !GlassesLink.parked) { allIn("Hey Claude"); return }
        if (!GlassesLink.parked && (cutNow() || sheetNow())) { allIn("Hey Claude"); return }
        // 0.99.11：手機螢幕關著、或停在鎖定畫面。12-27 19:45 JJ 關著螢幕喊了兩次，小幫手都聽到了，這裡卻沒有這一條，什麼都沒做
        if (!GlassesLink.parked && (AwayEar.on || micHold) && asleep()) { allIn("Hey Claude"); return }
        // 0.79.0：手機停在別的 App 的時候說「回 Claude」：把 Claude 叫回最前面，順便進口袋模式
        if (!GlassesLink.parked && screenOn && !claudeOnScreen() && (AwayEar.on || micHold)) {
            DiagLog.add("口袋", "聽到「回 Claude」：手機停在別的 App，把 Claude 叫回最前面，進口袋模式")
            if (micHold) {
                micHold = false
                main.removeCallbacks(muteWatch)
                if (sysMuted) sysMute(false, "聽到「回 Claude」") else mutedByUs = true      // 按鈕那種，回到 Claude 之後由 fixMuteIfCrossed 按開
            }
            if (AwayEar.voice) bringClaude(pocket = true) else openVoice("Hey Claude")      // 靜音以後語音自己停了：要連語音一起開
            return
        }
        // 0.99.13（JJ 12-27 20:43「這 Hey Claude 應該都要這樣啊」）：靜音中、Claude 就在畫面上，以前只打開麥克風；現在一樣做到底，進口袋模式
        if (!GlassesLink.parked && micHold) { allIn("Hey Claude"); return }
        // Claude 就在畫面上、可是字幕卡住：進口袋模式，它會自己把對話捲到最底
        if (!GlassesLink.parked && screenOn && AwayEar.on && pocketView == null && !TalkState.running && !GlassesLink.callShowing()) {
            DiagLog.add("口袋", "聽到「回 Claude」：字幕沒出來，進口袋模式")
            enterPocket()
            return
        }
        if (!GlassesLink.parked || TalkState.running || Prefs.glassesOff || now - lastToggleAt < 1500L) return
        val mode = audioMode()
        if (GlassesLink.callShowing() || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
            DiagLog.add("鏡腿", "聽到「回 Claude」，可是正在講電話或響鈴，不動")
            return
        }
        lastToggleAt = now
        tapTimes.clear()
        DiagLog.add("鏡腿", "用講的回來：小幫手聽到「回 Claude」（跟連點三下回來一樣）")
        doTripleToggle(false, now)
        // 0.82.2（JJ 12-26 19:56「统一这样子，就不用再管我这边是不是语音模式啊」）：
        // 不管語音本來有沒有開，說了這句最後都一樣：Claude 在最前面、語音開著、口袋模式。已經好的那幾步 openVoice 會自己跳過
        openVoice("Hey Claude")
    }

    /** 0.86.6：按了通知上的「叫 Claude」。跟「Hey Claude」一樣做到底；人在 Rokid 那邊、說過靜音、手機停在別的 App 都算。 */
    private fun openMessenger(how: String) {
        val mode = audioMode()
        val no = when {
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE -> "正在講電話或響鈴"
            else -> null
        }
        DiagLog.add("叫App", "叫 Messenger（$how）" + (no?.let { "：$it，這次不叫" } ?: ""))
        if (no != null) return
        val go: () -> Unit = { exitPocket("打開 Messenger"); OpenApp.messenger() }
        if (asleep()) wakeThen("打開 Messenger", ++voiceJob, go) else go()
    }

    private fun buttonHey() {
        val how = "叫 Claude 的按鈕"
        if (TalkState.running || Prefs.glassesOff) {
            DiagLog.add("口袋", "按了「叫 Claude」，可是" + (if (Prefs.glassesOff) "眼鏡在 GlassTalk 裡被中斷了" else "GlassTalk 自己的對話開著") + "：只把 Claude 叫出來")
            bringClaude(pocket = false)
            return
        }
        if (!GlassesLink.parked && micHold && !claudeOnScreen()) {
            // 說過「靜音」、Claude 又不在畫面上：先記下是我們關的，回到 Claude 之後 fixMuteIfCrossed 會按開
            micHold = false
            main.removeCallbacks(muteWatch)
            if (sysMuted) sysMute(false, "按了「叫 Claude」") else mutedByUs = true
        }
        allIn(how)
    }

    // ── 0.81.0：一句話從頭做到底：叫回 Claude、開語音、進口袋模式 ──
    // JJ 12-26 19:34「每次都还要一直去调拿手机进到口袋模式…Cloud 语音模式有开没开，然后我自己去点，很麻烦。应该可以叫你点一点吧。」
    // 19:36「我讲进口袋的话，如果手机画面是在别的 APP，就有办法调到 Cloud，然后帮我打开语音模式，然后进口袋模式，这样吗？」
    // 語音沒開的時候小幫手平常不聽（不一直開著麥克風），所以先叫「Hi Rokid」：Rokid 自己的喚醒詞本來就一直在聽，它一醒，小幫手就開始聽。

    private var voiceJob = 0
    private var bottomSeen = HashSet<String>()

    private fun allIn(how: String) {
        val now = System.currentTimeMillis()
        val mode = audioMode()
        if (TalkState.running || Prefs.glassesOff || GlassCamera.on || now - lastToggleAt < 1500L) return
        if (GlassesLink.callShowing() || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
            DiagLog.add("口袋", "聽到「$how」，可是正在講電話或響鈴，不動"); return
        }
        lastToggleAt = now
        tapTimes.clear()
        if (!GlassesLink.parked) ownMic(how)
        if (GlassesLink.parked) doTripleToggle(false, now) else if (micHold) voiceUnmute(how)
        openVoice(how)
    }

    /**
     * 0.94.1（JJ 12-27 17:00「錄鏡片應該就要自動處理到那個啊，口袋模式啊」）：說「錄鏡片」就自己把 Claude 叫出來、進口袋模式。
     * 人在 Rokid 那邊就不動，錄的就是 Rokid 的畫面。靜音中的話照樣靜音，不幫他打開（所以不走 allIn）。
     */
    /** 說了「傳訊息」、正在叫 Claude 回來：進了口袋模式就在鏡片上問一句。 */
    private var askWhenBack = 0L
    private var askQuiet = false      // 0.99.43：「傳訊息給誰⋯」他已經在講了，不用再問，回來直接看他講了什麼
    private fun askNow() {
        if (askWhenBack == 0L) return
        val t0 = askWhenBack
        val quiet = askQuiet
        askWhenBack = 0L; askQuiet = false
        if (System.currentTimeMillis() - t0 < 40_000L) main.postDelayed({ MsgDraft.ask(t0, quiet) }, 700L)
    }

    private fun claudePocket(how: String) {
        if (gptOn) { gptOr(how); return }
        val mode = audioMode()
        if (GlassesLink.parked || TalkState.running || Prefs.glassesOff || GlassCamera.on || GlassesLink.callShowing() ||
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) return
        if (pocketView != null && claudeOnScreen()) { askNow(); return }
        lastToggleAt = System.currentTimeMillis()
        openVoice(how)
    }

    /** 手機亮起來 → 解鎖了 → Claude 在最前面 → 語音開著 → 口袋模式。哪一步本來就好了就跳過。 */
    private fun openVoice(how: String) {
        if (gptOn) { gptOr(how); return }
        val my = ++voiceJob
        if (callWho == "Claude") callJob = -1      // 還是在叫 Claude（例如先掛掉 ChatGPT 才走到這裡），「正在呼叫」不要當成換了別的事
        wakeThen(how, my) { if (claudeOnScreen()) pressVoice(my) else bringClaude(pocket = false) { pressVoice(my) } }
    }

    /** 手機螢幕關著，或停在鎖定畫面（要不要密碼都算）。 */
    private fun asleep(): Boolean = !screenOn || try { (getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked } catch (_: Throwable) { false }

    /** 螢幕叫亮、等鎖定畫面過去，才做 then。不用密碼就替他滑開；要密碼就在鏡片提示按指紋，30 秒內按了就接著做。 */
    private fun wakeThen(how: String, my: Int, then: () -> Unit) {
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        val dark = !pm.isInteractive
        DiagLog.add("口袋", "「$how」：開始做（螢幕=" + (if (dark) "暗" else "亮") + " 鎖著=" + km.isKeyguardLocked + " 要密碼=" + km.isDeviceLocked + " Claude在前面=" + claudeOnScreen() + " 聲音模式=" + AudioSnap.modeName(audioMode()) + "）")
        if (dark) lightUp(pm)
        val from = System.currentTimeMillis()
        var until = from + 30_000L
        var told = false
        var slid = 0
        var slidAt = 0L
        // 0.99.79：等指紋的時候螢幕會自己暗掉（12-31 16:28:55）。暗著滑沒有用，先叫亮再滑
        var lit = 0
        var litAt = 0L
        var free = false
        main.postDelayed(object : Runnable {
            override fun run() {
                if (my != voiceJob) return
                val now = System.currentTimeMillis()
                if (km.isKeyguardLocked) {
                    // 0.99.10（JJ 12-27 19:39「可以啊」）：連著眼鏡、不用密碼的時候，只差往上滑那一下，替他滑開。要密碼的一律不碰，等他按指紋
                    if (!km.isDeviceLocked) {
                        if (!free) { free = true; until = maxOf(until, now + 10_000L) }
                        if (!pm.isInteractive) {
                            if (lit < 2 && now - litAt > 2_500L) {
                                lit++; litAt = now
                                DiagLog.add("解鎖", "不用密碼了，可是螢幕暗著：先叫亮再滑（第 $lit 次）")
                                lightUp(pm)
                            }
                        } else if (now - litAt < 700L) {
                            // 剛叫亮，等它真的亮起來
                        } else if (slid < 3 && now - slidAt > 2_000L) { slid++; slidAt = now; PhoneLook.slideOpen(if (slid == 1) null else screenSize()) }
                    } else if (!told) {
                        told = true
                        // 0.95.0（JJ 12-27 16:23「手機鎖了，叫我去解鎖。那沒有鎖的話，不用提示的」）：要密碼才算鎖了；鏡片寫一句，解開就收掉
                        DiagLog.add("口袋", "手機鎖著：等你按指紋，30 秒內解鎖就接著做（鏡片有提示）")
                        GlassesLink.showNotice(GlassesLink.Notice("", "手機鎖了，按一下指紋", "按完就接著做"), 30_000L)
                    }
                    if (now < until) main.postDelayed(this, 300L) else { DiagLog.add("口袋", "30 秒內沒有解鎖，這次不做了"); callFail("手機沒有解鎖") }
                    return
                }
                if (told) GlassesLink.showNotice(null)
                if (slid > 0) DiagLog.add("口袋", "鎖定畫面過去了（${now - from} 毫秒，滑了 $slid 次），接著做")
                then()
            }
        }, if (dark) 900L else 100L)
    }

    /** 把手機螢幕叫亮，撐八秒。 */
    private fun lightUp(pm: android.os.PowerManager) {
        try {
            @Suppress("DEPRECATION")
            pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "glasstalk:voice").acquire(8_000L)
        } catch (t: Throwable) { DiagLog.error("口袋", "叫不亮手機螢幕", t) }
    }

    private fun screenSize(): IntArray {
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(m)
        return intArrayOf(m.widthPixels, m.heightPixels)
    }

    // ── 0.99.53 說一句「開新對話」就整套做完（JJ 12-29 07:53「我新任務就可以直接開新對話，不用手動去調」）──
    // 先等 2.5 秒讓他可以說「不要」（一開，現在這通就斷了）→ 手機亮、Claude 在最前面 → 結束語音 → 打開對話清單 → 新增對話（或點回上一個）→ 語音 → 口袋模式。
    // 每一步都看到該看到的才往下走，認不到名字就停，不亂按；那一步畫面上有哪些鈕寫進紀錄（只寫鈕的名字，不寫對話標題）。
    private var chatAt = 0L
    private var chatJob = 0
    @Volatile private var chatWait = false

    private fun chatNote(big: String, small: String, ms: Long) {
        GlassesLink.showNotice(GlassesLink.Notice("", big, small), ms)
        try { android.widget.Toast.makeText(this, "$big。$small", android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
    }

    private fun newChat(back: Boolean) {
        val now = System.currentTimeMillis()
        val mode = audioMode()
        val said = if (back) "回上一個對話" else "開新對話"
        if (now - chatAt < 6_000L) return
        val no = when {
            TalkState.running || Prefs.glassesOff -> "GlassTalk 自己的對話開著，或鏡片關著"
            GlassCamera.on || PhotoAttach.running -> "正在拍照"
            MsgDraft.running -> "正在打 Messenger"
            EarTeach.on -> "正在練習"
            GlassesLink.callShowing() || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE -> "正在講電話或響鈴"
            else -> null
        }
        if (no != null) { DiagLog.add("新對話", "「$said」這次不做：$no"); return }
        if (back && Prefs.chatWas.isEmpty()) { DiagLog.add("新對話", "沒有記到上一個對話"); chatNote("沒有上一個對話", "先說「開新對話」才有得回", 5_000L); return }
        chatAt = now
        chatWait = true
        val my = ++chatJob
        chatNote(said, "不要就說「不要」", 2_600L)
        main.postDelayed({ if (my == chatJob) { chatWait = false; chatGo(said, back) } }, 2_500L)
    }

    private fun chatStop(how: String): Boolean {
        if (!chatWait) return false
        chatWait = false; chatJob++; chatAt = 0L
        DiagLog.add("新對話", "他說不要（$how），不開")
        chatNote("好，不動", "", 3_000L)
        return true
    }

    private fun chatGo(said: String, back: Boolean) {
        val now = System.currentTimeMillis()
        if (GlassesLink.parked) { lastToggleAt = now; tapTimes.clear(); doTripleToggle(false, now) }
        releaseHold(said, false)
        if (sysMuted) sysMute(false, said)
        mutedByUs = false            // 舊的那通馬上就結束，新的那通麥克風本來就是開的
        val my = ++voiceJob
        wakeThen(said, my) { if (claudeOnScreen()) chatWalk(my, said, back) else bringClaude(pocket = false) { chatWalk(my, said, back) } }
    }

    private class Knob(val name: String, val n: AccessibilityNodeInfo, val x: Int, val y: Int, val tap: Boolean, val button: Boolean)

    /** 畫面上看得到、有名字的東西。x、y 是中心在畫面的百分之幾。 */
    private fun knobs(root: AccessibilityNodeInfo, deep: Int = 45): List<Knob> {
        val sc = resources.displayMetrics
        val w = screenSize().getOrElse(0) { sc.widthPixels }.coerceAtLeast(1); val h = screenSize().getOrElse(1) { sc.heightPixels }.coerceAtLeast(1)
        val out = ArrayList<Knob>(); val r = android.graphics.Rect()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > deep || out.size > 400) return
            val d = n.contentDescription?.toString()?.trim().orEmpty()
            val name = d.ifEmpty { n.text?.toString()?.trim().orEmpty() }
            if (n.isVisibleToUser && (name.isNotEmpty() || n.isClickable)) {
                n.getBoundsInScreen(r)
                val x = r.centerX() * 100 / w; val y = r.centerY() * 100 / h
                if (x in 0..100 && y in 0..100 && !r.isEmpty) out.add(Knob(name, n, x, y, n.isClickable || n.parent?.isClickable == true, d.isNotEmpty()))
            }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1)
        }
        walk(root, 0)
        return out
    }
    /** 寫紀錄用：只寫按鈕自己的說明，標題、對話的字不寫。 */
    private fun knobText(k: List<Knob>) = k.filter { it.tap && (it.button || it.name.isEmpty()) }.sortedBy { it.y }.take(26).joinToString("、") { (it.name.take(14).ifEmpty { "（沒名字）" }) + "@${it.x},${it.y}" }

    private fun chatWalk(my: Int, said: String, back: Boolean) {
        val from = System.currentTimeMillis()
        var stage = 0            // 0 結束語音 1 打開清單 2 點新增對話（或上一個）3 等新的畫面好
        var at = from
        var hits = 0
        var pressedAt = 0L
        var title = ""
        var last = emptyList<Knob>()
        val tab = TabBack()
        fun step(n: Int, s: String) { DiagLog.add("新對話", s + "（這步 ${System.currentTimeMillis() - at} 毫秒）"); stage = n; at = System.currentTimeMillis(); hits = 0; pressedAt = 0L }
        fun fail(s: String) {
            DiagLog.add("新對話", "停在第 ${stage + 1} 步：$s。畫面上的鈕：" + knobText(last))
            chatNote("沒有換成", s, 8_000L)
        }
        main.post(object : Runnable {
            override fun run() {
                if (my != voiceJob) return
                val now = System.currentTimeMillis()
                val root = findClaudeRoot()
                if (root != null) try {
                    if (stage == 0 && hits == 0 && backToChat(root, tab)) { at = now; main.postDelayed(this, 300L); return }
                    val k = knobs(root); last = k
                    val can = now - pressedAt > 1_800L && hits < 3
                    when (stage) {
                        0 -> if (!voiceScreen(root) && audioMode() != AudioManager.MODE_IN_COMMUNICATION) {
                            // 語音停了，畫面最上面那一行是這個對話的標題：記下來，「回上一個對話」要用
                            step(1, "1 語音結束了")
                        } else if (can) {
                            val b = hangKnob(k, voiceScreen(root))
                            if (b != null) { hits++; pressedAt = now; DiagLog.add("新對話", "1 按「${b.name}」@${b.x},${b.y}：" + (if (clickUp(b.n)) "按下去了" else "按不下去")) }
                            else if (now - at > 3_000L) { fail("找不到結束通話的鈕"); return }
                        }
                        1 -> {
                            val open = k.any { it.tap && ChatButton.fresh(it.name) && it.y > 70 }
                            // 標題跟左上角那顆同一排、在它右邊。12-29 08:34 量到再下面一點就是對話的字，不能只看「上面」
                            val row = k.firstOrNull { it.tap && ChatButton.menu(it.name) && it.x < 20 && it.y < 14 }?.y
                            if (title.isEmpty() && row != null) title = k.filter { kotlin.math.abs(it.y - row) <= 1 && it.x in 12..75 && !it.button && it.name.length in 1..80 }.minByOrNull { it.x }?.name.orEmpty()
                            if (open) step(2, "2 清單打開了")
                            else if (now - at > 500L && can) {
                                val top = k.filter { it.tap && it.x < 20 && it.y < 14 && !ChatButton.never(it.name) && !ChatButton.fresh(it.name) }
                                val b = top.firstOrNull { ChatButton.menu(it.name) } ?: top.minByOrNull { it.x + it.y }
                                if (b != null) {
                                    hits++; pressedAt = now
                                    if (hits == 1) DiagLog.add("新對話", "2 標題" + (if (title.isEmpty()) "沒讀到" else "有讀到（${title.length} 字）") + "，畫面上的鈕：" + knobText(k))
                                    DiagLog.add("新對話", "2 按左上角「${b.name}」@${b.x},${b.y}：" + (if (clickUp(b.n)) "按下去了" else "按不下去"))
                                } else if (now - at > 4_000L) { fail("找不到左上角打開清單的鈕"); return }
                            }
                        }
                        2 -> {
                            val b = if (!back) k.filter { it.tap && ChatButton.fresh(it.name) }.maxByOrNull { it.y }
                                else { val want = Prefs.chatWas; k.filter { it.tap && it.y > 8 && it.name.isNotEmpty() && (it.name == want || it.name.startsWith(want) || (it.name.length >= 8 && want.startsWith(it.name.trimEnd('…', '.')))) }.minByOrNull { it.y } }
                            val gone = pressedAt != 0L && k.none { it.tap && ChatButton.fresh(it.name) && it.y > 70 }
                            if (gone) {
                                if (title.isNotEmpty() && title != Prefs.chatWas) Prefs.chatWas = title
                                step(3, "3 換過去了")
                            } else if (b != null && can) { hits++; pressedAt = now; DiagLog.add("新對話", "3 按" + (if (back) "上一個對話" else "「${b.name}」") + "@${b.x},${b.y}：" + (if (clickUp(b.n)) "按下去了" else "按不下去")) }
                            else if (b == null && now - at > 4_000L) { if (back) DiagLog.add("新對話", "清單上看得到 ${k.count { it.tap && it.x < 80 && it.y in 10..90 }} 個，要找的標題 ${Prefs.chatWas.length} 字"); fail(if (back) "清單上找不到上一個對話" else "找不到「新增對話」"); return }
                        }
                        3 -> if (now - at > 700L && bottomButtons(root).second != null) {
                            step(4, "4 畫面好了，開語音")
                            regionShift = 0; transcriptBack = 0; lastRegionBody = ""; transcriptShown = ""
                            GlassesLink.setUserText(""); GlassesLink.setStatusAndBody("", "")
                            main.postDelayed({ chatNote(if (back) "回到上一個對話" else "新對話", if (back) "接著講" else "直接講就好", 5_000L) }, 2_500L)
                            pressVoice(my)
                            return
                        }
                    }
                } catch (t: Throwable) { DiagLog.error("新對話", "出錯", t); fail("出錯了"); return }
                if (now - at > 12_000L) { fail(if (root == null) "看不到 Claude 的畫面" else "等太久沒有反應"); return }
                main.postDelayed(this, 350L)
            }
        })
    }

    /** 語音畫面上結束語音的那顆：右下角、名字是「停止」或「結束…」。 */
    private fun hangKnob(k: List<Knob>, voice: Boolean): Knob? = (if (voice) k.filter { it.tap && ChatButton.hang(it.name) && it.y > 80 && it.x > 60 }.maxByOrNull { it.x } else null)
        ?: k.firstOrNull { it.tap && ChatButton.end(it.name) }

    // ── 0.99.55 ChatGPT（JJ 12-29 09:13、09:14「按語音的時候，畫面會出現一個大球球，藍色的，必須把畫面往下滑一下，才會顯示字幕」）──
    // 說「打開 ChatGPT」：等 2.5 秒（可以說不要）→ 掛掉 Claude 這通（兩個不能同時聽）→ 開 ChatGPT → 新聊天 → 語音 → 把球球往下滑 → 口袋模式，字幕上鏡片。
    // 說「Hey Claude」：結束 ChatGPT 的語音，回到 Claude 這邊，語音打開。
    // 第一次做，ChatGPT 的鈕叫什麼、字放在哪裡都還沒看過：每一步把鈕的名字跟字的位置寫進紀錄（不寫內容），認不到就停。
    private var gptVoiceAt = 0L         // 看到它的語音開著的時間
    private var gptGone = 0L
    private var gptReady = false
    private var gptShapes = 0
    private var gptShape = ""
    private var gptMine = ""

    private fun openGpt(p: Pal) {
        val now = System.currentTimeMillis()
        val mode = audioMode()
        if (now - chatAt < 6_000L) return
        // 0.99.83：正在跟另外那一個講話：先結束那一通再過去，不讓兩個一起聽
        if (gptOn && pal !== p) {
            chatAt = now
            callStart("聽到了", p.name)
            gptLeave(if (p === MUSE) "Hey Muse" else "Hey GPT") { chatAt = 0L; openGpt(p) }
            return
        }
        // 0.99.65：跟「Hey Claude」一樣，喊了就回到 ChatGPT、麥克風打開、進口袋模式，不管人在 Rokid 那邊還是說過靜音
        if (gptOn) {
            chatAt = now
            if (GlassesLink.parked) { lastToggleAt = now; tapTimes.clear(); doTripleToggle(false, now) }
            else if (micHold || sysMuted || MicTruth.buttonOff) voiceUnmute(if (isMuse) "Hey Muse" else "Hey GPT")
            callStart("聽到了", pal.name)
            gptOr("連點三下回來"); robotCall(); return
        }
        val no = when {
            TalkState.running || Prefs.glassesOff -> "GlassTalk 自己的對話開著，或鏡片關著"
            GlassCamera.on || PhotoAttach.running -> "正在拍照"
            MsgDraft.running -> "正在打 Messenger"
            EarTeach.on -> "正在練習"
            GlassesLink.callShowing() || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE -> "正在講電話或響鈴"
            packageManager.getLaunchIntentForPackage(p.pkg) == null -> "手機上沒有 ${p.name}"
            else -> null
        }
        if (no != null) { DiagLog.add(p.name, "這次不做：$no"); chatNote("沒有打開 ${p.name}", no, 5_000L); return }
        chatAt = now
        if (gptLinger > 0L && pal !== p) { gptKill(); gptLinger = 0L }
        pal = p
        // 0.99.65：「Hey GPT」跟「Hey Claude」一樣，喊了就去，不再等「不要」。喊錯了說「Hey Claude」就回來
        // 0.99.68：跟 Claude 一樣，鏡片一直掛著「正在呼叫 ChatGPT」到接好為止；眼鏡沒連著才用手機上的那一句
        callStart("聽到了", pal.name)
        if (callAt == 0L) chatNote("好，叫 ${pal.name}", "等小機器人出來就可以講", 5_000L)
        main.postDelayed({ gptGo() }, 150L)
    }

    private fun gptGo() {
        val now = System.currentTimeMillis()
        if (GlassesLink.parked) { lastToggleAt = now; tapTimes.clear(); doTripleToggle(false, now) }
        releaseHold("打開 ${pal.name}", false)
        if (sysMuted) sysMute(false, "打開 ${pal.name}")
        mutedByUs = false
        val my = ++voiceJob
        if (callWho == pal.name) callJob = -1
        wakeThen("打開 ${pal.name}", my) {
            if (!AwayEar.voice && audioMode() != AudioManager.MODE_IN_COMMUNICATION) palOpen(my)
            else if (claudeOnScreen()) hangClaude(my) { palOpen(my) } else bringClaude(pocket = false) { hangClaude(my) { palOpen(my) } }
        }
    }
    private fun palOpen(my: Int) { if (isMuse) museOpen(my, false) else gptOpen(my) }

    /** 結束 Claude 這通語音，聽到系統說不是通話了才往下。 */
    private fun hangClaude(my: Int, then: () -> Unit) {
        val from = System.currentTimeMillis(); var hits = 0; var pressedAt = 0L
        main.post(object : Runnable {
            override fun run() {
                if (my != voiceJob) return
                val now = System.currentTimeMillis()
                val root = findClaudeRoot()
                if (root != null) {
                    if (!voiceScreen(root) && audioMode() != AudioManager.MODE_IN_COMMUNICATION) { DiagLog.add(pal.name, "1 Claude 的語音結束了（${now - from} 毫秒）"); then(); return }
                    if (voiceScreen(root) && now - pressedAt > 1_800L && hits < 3) {
                        val k = knobs(root); val b = hangKnob(k, true)
                        if (b != null) { hits++; pressedAt = now; DiagLog.add(pal.name, "1 按 Claude 的「${b.name}」@${b.x},${b.y}：" + (if (clickUp(b.n)) "按下去了" else "按不下去")) }
                        else if (now - from > 4_000L) { DiagLog.add(pal.name, "停：找不到結束語音的鈕。畫面上的鈕：" + knobText(k)); callStop("掛不掉 Claude 這通"); chatNote("沒有打開 ${pal.name}", "找不到掛掉這通的鈕", 8_000L); return }
                    }
                }
                if (now - from > 10_000L) { DiagLog.add(pal.name, "停：Claude 的語音 10 秒沒有結束"); callStop("掛不掉 Claude 這通"); chatNote("沒有打開 ${pal.name}", "這通掛不掉", 8_000L); return }
                main.postDelayed(this, 350L)
            }
        })
    }

    private fun gptWatch(on: Boolean) {
        try { serviceInfo?.let { it.packageNames = if (on) arrayOf("com.anthropic.claude", pal.pkg) else arrayOf("com.anthropic.claude"); serviceInfo = it } } catch (_: Throwable) {}
    }

    /**
     * 按一顆已經認出名字的鈕。12-29 19:17 「開始語音對話」認到了，按三次都按不下去（能按的那一格不在它外面五層之內）。
     * 所以：往外找 → 找同一個位置上能按的那一格 → 都不行就直接點它的正中間（口袋模式的黑幕在上面的時候不點）。
     */
    private fun press(k: List<Knob>, b: Knob): String {
        if (clickUp(b.n)) return "按下去了"
        for (o in k) if (o.n.isClickable && kotlin.math.abs(o.x - b.x) <= 2 && kotlin.math.abs(o.y - b.y) <= 2 && try { o.n.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }) return "按下去了（同一個位置的那一格）"
        if (pocketView != null) return "按不下去"
        val r = android.graphics.Rect(); b.n.getBoundsInScreen(r)
        if (r.isEmpty) return "按不下去"
        Thread { try { ProcessBuilder("su", "-c", "input tap ${r.centerX()} ${r.centerY()}").start().waitFor() } catch (_: Throwable) {} }.start()
        return "直接點它的位置"
    }

    /** 寫紀錄用：鈕的名字（說明，或六個字以內的字）跟位置。長的只寫幾個字。 */
    private fun gptText(k: List<Knob>) = k.filter { it.tap || (it.button && it.name.length <= 14) }.sortedBy { it.y }.take(34).joinToString("、") {
        (if (it.name.isEmpty()) "（沒名字）" else if (isMuse && it.y in 14..92 && !ChatButton.callWord(it.name)) "鈕${it.name.length}字" else if (it.button) it.name.take(18) else if (it.name.length <= 6) "字「${it.name}」" else "字${it.name.length}") + "@${it.x},${it.y}" }

    /** 只寫紀錄：這棵樹有多少東西、多深、最下面那一塊有什麼（看不見的也寫）。12-29 10:42 最下面整排都沒讀到，要知道是沒有還是被當成看不見。不寫聊天的字。 */
    private fun gptDump(root: AccessibilityNodeInfo, what: String) {
        var all = 0; var hid = 0; var deepest = 0; val low = ArrayList<String>(); val r = android.graphics.Rect(); val z = screenSize()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 120 || all > 3000) return
            all++; if (depth > deepest) deepest = depth
            val vis = n.isVisibleToUser; if (!vis) hid++
            n.getBoundsInScreen(r)
            val x = r.centerX() * 100 / z[0].coerceAtLeast(1); val y = r.centerY() * 100 / z[1].coerceAtLeast(1)
            val d = n.contentDescription?.toString()?.trim().orEmpty(); val t = n.text?.length ?: 0
            if (y >= (if (isMuse) 93 else 82) && low.size < 24 && (n.isClickable || d.isNotEmpty() || t > 0 || n.isEditable))
                low.add(n.className?.toString().orEmpty().substringAfterLast('.') + "@$x,$y" + (if (n.isClickable) "可按" else "") + (if (!vis) "看不見" else "") + (if (d.isEmpty()) "" else if (d.length <= 14) "「$d」" else "說明${d.length}字") + (if (t > 0) "字$t" else "") + "深$depth")
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1)
        }
        walk(root, 0)
        DiagLog.add(pal.name, "$what：這棵樹 $all 個，看不見的 $hid 個，最深 $deepest 層。最下面：" + low.joinToString("、").ifEmpty { "什麼都沒有" })
    }

    /**
     * 是不是 ChatGPT 的首頁（12-29 19:03 JJ 的截圖）：最下面有「探索」那排、打字框右邊只有聽寫、右上角一顆、沒有鉛筆。
     * 語音開著的時候右上角會變成攝影機，所以語音開了以後不可以用這個去按。
     */
    private fun gptHome(k: List<Knob>): Boolean =
        k.any { it.name == "探索" && it.y > 90 } && k.any { it.name == "聽寫" && it.y > 80 } &&
        k.none { it.name.contains("專注模式") } && k.none { it.tap && it.y in 4..11 && it.x in 74..83 }

    /** 這一頁還是上一段聊天：每一句回答下面都有這幾顆。 */
    private fun gptOldPage(k: List<Knob>) = k.any { it.name == "朗讀" || it.name == "更多動作" }

    private fun gptOpen(my: Int) {
        try {
            val it = packageManager.getLaunchIntentForPackage(pal.pkg) ?: return
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            startActivity(it)
        } catch (t: Throwable) { DiagLog.error(pal.name, "叫不出來", t); return }
        exitPocket("打開 ${pal.name}")          // 黑幕要先拿掉，不然等一下往下滑的那一下會滑在黑幕上
        gptOn = true; gptReady = false; gptVoiceAt = 0L; gptGone = 0L; gptShapes = 0; gptShape = ""; gptMine = ""; gptLinger = 0L; gptLeftAt = 0L
        gptWantOn = false; gptMicName = ""; MicTruth.noVoice()      // 上一次記得的是 Claude 那顆鈕，不能拿來算 ChatGPT 的
        gptWatch(true)
        transcript.entries.clear(); transcriptBack = 0; transcriptShown = ""; transcriptLive = ""; transcriptStep = ""
        val from = System.currentTimeMillis()
        var stage = 0; var at = from; var hits = 0; var pressedAt = 0L; var last = emptyList<Knob>()
        var looking = false; var missed = 0; var readyAt = 0L; var seek = 0
        fun step(s: String) { DiagLog.add(pal.name, s + "（這步 ${System.currentTimeMillis() - at} 毫秒）"); at = System.currentTimeMillis(); hits = 0; pressedAt = 0L }
        fun fail(s: String) {
            DiagLog.add(pal.name, "停在第 ${stage + 2} 步：$s。畫面上的鈕：" + gptText(last))
            callStop("${pal.name} 沒接好"); gptEnd("沒做完"); chatNote("${pal.name} 沒有接好", s, 8_000L)
        }
        main.postDelayed(object : Runnable {
            override fun run() {
                if (my != voiceJob || !gptOn) return
                val now = System.currentTimeMillis()
                // 系統存著的畫面可能是舊的，先丟掉再讀
                if (Build.VERSION.SDK_INT >= 33) try { clearCache() } catch (_: Throwable) {}
                val root = findClaudeRoot()
                if (root != null) try {
                    val k = knobs(root, 110); last = k
                    val can = now - pressedAt > 4_000L && hits < 3
                    val comm = audioMode() == AudioManager.MODE_IN_COMMUNICATION
                    when (stage) {
                        0 -> {
                            // 0.99.61：冷的時候要四秒多才有畫面（12-29 19:01:08 樹裡只有 5 個東西），還沒開好就不要算時間、不要下判斷
                            if (readyAt == 0L && k.any { it.button && it.y > 80 }) readyAt = now
                            if (readyAt == 0L) { if (now - at > 12_000L) { fail("${pal.name} 一直沒有開好"); return } }
                            else if (now - readyAt > 300L && (now - pressedAt > 1_500L || now - pressedAt > 250L && gptHome(k))) {
                                if (hits == 0) { DiagLog.add(pal.name, "2 開起來了，畫面上的鈕：" + gptText(k)); gptDump(root, "2") }
                                // ChatGPT 的樣子一天換了三種（12-29）：
                                //  早上：一段聊天裡，右上角是沒名字的鉛筆（79,7）跟三個點，語音在右下角藍色
                                //  19:01：首頁，右上角只有語音一顆
                                //  19:17：一段聊天裡，右上角是「開始語音對話」（76,7）跟「編輯功能表」，沒有鉛筆
                                // 所以先看是不是首頁；不是就找新聊天：有名字的 → 鉛筆 → 最下面那排的「對話」→ 左上角的選單 → 都不行就用原來那一段
                                val body = k.filter { !it.button && it.name.isNotEmpty() && it.y in 12..86 }
                                val talk = body.any { it.name.length >= 20 } || k.any { it.name == "編輯功能表" || it.name == "更多動作" || it.name == "朗讀" }
                                val pen = k.firstOrNull { p -> p.tap && p.name.isEmpty() && p.y in 4..11 && p.x in 74..85 &&
                                    k.none { it.name.isNotEmpty() && kotlin.math.abs(it.x - p.x) <= 3 && kotlin.math.abs(it.y - p.y) <= 3 } }
                                val dots = k.any { it.tap && it.y in 4..11 && it.x in 87..96 }
                                val b = k.filter { ChatButton.gptNew(it.name) }.minByOrNull { it.y } ?: if (pen != null && dots && talk) pen else null
                                val tab = k.firstOrNull { it.y > 92 && it.name in setOf("對話", "首頁", "聊天", "Home", "Chats") }
                                val menu = k.firstOrNull { it.button && it.name.contains("導覽選單") && it.y < 15 }
                                if (gptHome(k)) { stage = 1; step("2 在首頁，本來就是新的") }
                                else if (b != null) { DiagLog.add(pal.name, "2 按「${b.name.ifEmpty { "右上角的鉛筆" }}」@${b.x},${b.y}：" + press(k, b)); stage = 1; step("2 新聊天") }
                                else if (!talk) { if (now - readyAt > 1_800L) { stage = 1; step("2 沒看到聊天的內容，當作已經是新的") } else hits++ }
                                else if (seek == 0 && tab != null) { seek = 1; hits++; pressedAt = now; DiagLog.add(pal.name, "2 在上一段聊天裡，按最下面的「${tab.name}」回首頁：" + press(k, tab)) }
                                else if (seek <= 1 && menu != null) { seek = 2; hits++; pressedAt = now; DiagLog.add(pal.name, "2 打開左上角的選單找新聊天：" + press(k, menu)) }
                                else {
                                    if (seek == 2) { DiagLog.add(pal.name, "2 選單裡的鈕：" + gptText(k)); performGlobalAction(GLOBAL_ACTION_BACK) }
                                    stage = 1; step("2 找不到新聊天，就用原來那一段")
                                }
                            }
                        }
                        1 -> if (comm || (hits > 0 && now - pressedAt > 1_500L && someoneRecording())) { stage = 2; step("3 它的語音開了") }
                        else if ((now - at > 350L && !gptOldPage(k) && k.any { ChatButton.gptVoice(it.name) } || now - at > 1_800L) && can && !looking) {
                            // 0.99.61（JJ 12-29 19:03 的截圖「語音鍵變成在右上角」）：ChatGPT 換了首頁，語音跑到右上角、變成黑的。
                            // 名字可能掛在裡面好幾層，所以先不管它自己能不能按，clickUp 會往外找；首頁那顆沒名字，就認「首頁、右上角只有一顆」
                            val b = k.filter { ChatButton.gptVoice(it.name) }.maxByOrNull { it.y } ?: if (gptHome(k)) k.filter { it.tap && it.name.isEmpty() && it.y in 4..11 && it.x in 84..95 }.singleOrNull() else null
                            if (b != null) { hits++; pressedAt = now; DiagLog.add(pal.name, "3 按「${b.name.ifEmpty { "首頁右上角那顆" }}」@${b.x},${b.y}：" + press(k, b)) }
                            else {
                                if (missed == 0 && hits == 0) { DiagLog.add(pal.name, "3 新的那一頁，畫面上的鈕：" + gptText(k)); gptDump(root, "3") }
                                // 清單裡沒有它，用看的：找右下角那顆藍色的圓（JJ 說那顆就是語音）。沒看到藍色的圓就不按
                                looking = true
                                Thread {
                                    val hit = try { BlueKey.look() } catch (t: Throwable) { DiagLog.error(pal.name, "看畫面的時候出錯", t); null }
                                    main.post {
                                        looking = false
                                        if (my != voiceJob || !gptOn || stage != 1 || !claudeOnScreen()) return@post
                                        if (hit == null) { missed++; DiagLog.add(pal.name, "3 沒看到藍色的圓（第 $missed 次）"); return@post }
                                        hits++; pressedAt = System.currentTimeMillis()
                                        val z = screenSize()
                                        DiagLog.add(pal.name, "3 看到藍色的圓 @${hit.x * 100 / z[0].coerceAtLeast(1)},${hit.y * 100 / z[1].coerceAtLeast(1)}（寬 ${hit.wide}%），按下去")
                                        Thread { try { ProcessBuilder("su", "-c", "input tap ${hit.x} ${hit.y}").start().waitFor() } catch (_: Throwable) {} }.start()
                                    }
                                }.start()
                            }
                            if (missed >= 5) { fail("找不到開語音的鈕"); return }
                        }
                        2 -> if (now - at > 1_800L || now - at > 500L && ballKnob(k)?.let { it.y in 35..60 } == true) {     // 球球往下滑，字幕才出來
                            DiagLog.add(pal.name, "4 語音畫面上的鈕：" + gptText(k)); gptDump(root, "4")
                            ballTry = 0; ballAt = now
                            ballSwipe()
                            stage = 3; step("4 把球球往下滑")
                        }
                        // 0.99.60（JJ 12-29 11:30「你要確認 ChatGPT 那個球球有被往下滑，字幕才會出現」）：看到球球真的下去了才算好，還在中間就再滑
                        3 -> if (now - at > 1_600L || now - at > 350L && ballKnob(k)?.let { it.y >= 65 } == true) {
                            val ball = ballKnob(k)
                            if (ball != null && ball.y < 65 && ballTry < 3) {
                                ballTry++
                                DiagLog.add(pal.name, "5 球球還在中間（直 ${ball.y}），再來一次（第 $ballTry 次，" + (if (ballTry == 2) "用按的" else "用滑的") + "）")
                                if (ballTry == 2) clickUp(ball.n) else ballSwipe()
                                at = now
                                main.postDelayed(this, 350L); return
                            }
                            DiagLog.add(pal.name, "5 " + (if (ball == null) "沒看到球球" else if (ball.y >= 65) "球球下去了（直 ${ball.y}）" else "球球滑了三次還在中間（直 ${ball.y}）"))
                            DiagLog.add(pal.name, "5 滑完以後的鈕：" + gptText(k)); gptDump(root, "5")
                            stage = 4; gptReady = true; gptVoiceAt = now; ballTry = 0; ballFree = true
                            // 0.99.58：眼鏡沒連著（JJ 12-29 10:28 眼鏡沒電，只用手機）就不進口袋模式，字直接看 ChatGPT 自己的畫面
                            val lens = GlassesLink.linkReady
                            if (pocketView == null && lens) enterPocket()
                            step(if (lens) "5 好了，進口袋模式" else "5 好了。眼鏡沒連著，不進口袋模式，看手機的畫面")
                            if (!(lens && robotCall())) chatNote(pal.name, "直接講就好", 5_000L)
                            return
                        }
                    }
                } catch (t: Throwable) { DiagLog.error(pal.name, "出錯", t); fail("出錯了"); return }
                if (now - at > 16_000L) { fail(if (root == null) "看不到它的畫面" else "等太久沒有反應"); return }
                main.postDelayed(this, 220L)
            }
        }, 300L)
    }

    // ── 0.99.83 Muse（JJ 01-02 15:34、15:36「先 Hey Muse，然後你會開啟 Muse，它就會回到上一個對話的頁面，然後我講開新對話，你就幫我開新對話」）──
    // 「Hey Muse」：打開 Muse（停在上次的對話）→ 按右上角的電話 → 口袋模式。
    // 在 Muse 裡說「開新對話」：掛掉這通 → 左上角兩條線 → 最下面右邊的筆 → 新的那一頁按電話。
    // 它的鈕叫什麼、通話的畫面長什麼樣都還沒看過：先認名字，沒有名字才照截圖上的位置，位置上有名字卻認不得就不按。每一步把鈕的名字跟位置寫進紀錄，不寫聊天的字。
    private var museSeenAt = 0L
    private var musePrime = false
    private var museQuiet = false
    private val MUSE_TAB = setOf("主要聊天室", "聊天室", "聊天", "Main chat", "Chat", "Chats")

    /** 同一個地方常常有兩層（外面可以按、裡面是圖），併成一顆：有名字的優先。 */
    private fun spots(k: List<Knob>): List<Knob> {
        val out = ArrayList<Knob>()
        for (b in k.filter { it.tap }.sortedBy { it.x }) {
            val i = out.indexOfFirst { kotlin.math.abs(it.x - b.x) <= 3 && kotlin.math.abs(it.y - b.y) <= 3 }
            if (i < 0) out.add(b) else if (out[i].name.isEmpty() && b.name.isNotEmpty()) out[i] = b
        }
        return out
    }
    /** 右上角的電話：名字對，或右上角剛好兩顆（電話、禮物）而且都沒有名字，就是左邊那顆。 */
    private fun museCallKnob(k: List<Knob>): Knob? {
        k.filter { it.y < 16 && ChatButton.call(it.name) }.maxByOrNull { it.x }?.let { return it }
        val top = spots(k.filter { it.x in 68..97 && it.y in 4..12 })
        return if (top.size == 2 && top.all { it.name.isEmpty() } && top[0].x in 70..84) top[0] else null
    }
    private fun museMenuKnob(k: List<Knob>): Knob? {
        val top = spots(k.filter { it.x in 3..18 && it.y in 4..12 })
        return top.firstOrNull { ChatButton.menu(it.name) } ?: top.singleOrNull()?.takeIf { it.name.isEmpty() }
    }
    /** 左邊那一頁開著沒：最下面有「搜尋」。 */
    private fun museDrawer(k: List<Knob>) = k.any { it.y > 90 && it.x < 65 && (it.name.startsWith("搜尋") || it.name.startsWith("Search", true)) }
    private fun musePenKnob(k: List<Knob>): Knob? {
        k.filter { it.y > 88 && ChatButton.museNew(it.name) }.maxByOrNull { it.x }?.let { return it }
        return spots(k.filter { it.y > 92 && it.x in 64..78 }).singleOrNull()?.takeIf { it.name.isEmpty() }
    }

    /**
     * 通話中右上角那一排（JJ 01-02 16:33 的截圖）：由上往下是掛斷（90,8）、麥克風（90,13）、放大（90,18）。
     * 沒有通話的時候，右上角是橫的兩顆（電話 78、禮物 89），下面沒有東西，所以要上下真的有兩顆以上才算。
     */
    private fun musePill(k: List<Knob>): List<Knob> {
        val col = spots(k.filter { it.x in 84..97 && it.y in 5..22 }).sortedBy { it.y }
        return if (col.size in 2..3 && col[0].y <= 11 && col[1].y in 11..16) col else emptyList()
    }
    private fun museHangKnob(k: List<Knob>): Knob? = k.filter { ChatButton.hangUp(it.name) }.maxByOrNull { (if (it.button) 2 else 0) + (if (it.tap) 1 else 0) }
        ?: musePill(k).firstOrNull()?.takeIf { it.name.isEmpty() && audioMode() == AudioManager.MODE_IN_COMMUNICATION }

    private var museMic = ""
    private var museDownAt = 0L
    private var museSaw = ""            // 這一通看到的鈕，結束的時候再寫一次（紀錄太長，前面的會被切掉）
    /**
     * 0.99.84（JJ 01-02 16:37「改的話，才跟這裡是一樣的吧？如果是，那就改」）：通話中每秒看一次。
     * 麥克風：在右上角。名字或狀態看得出來是關著，鏡片就照畫，說「收音」會幫他按開；看不出來就當作開著，不亂按。
     * 往下的箭頭：沒有停在最底的時候才有，口袋模式才幫他按（手機在他手上就不跟他搶）。
     */
    private fun museLook(k: List<Knob>, now: Long) {
        val pill = musePill(k)
        val m = k.firstOrNull { it.button && it.name.length <= 12 && (it.x > 80 && it.y < 30 || it.y > 50 && it.y < 84) && Regex("麥克風|靜音|microphone|mute|\\bmic\\b", RegexOption.IGNORE_CASE).containsMatchIn(it.name) } ?: pill.getOrNull(1)
        if (m != null) {
            val st = if (Build.VERSION.SDK_INT >= 30) m.n.stateDescription?.toString()?.trim().orEmpty().take(10) else ""
            val saw = "「${m.name.take(12).ifEmpty { "沒名字" }}」狀態=${st.ifEmpty { "沒有" }} 勾選=${if (m.n.isCheckable) m.n.isChecked.toString() else "不是"} 選取=${m.n.isSelected}"
            val known = m.name.isNotEmpty() || st.isNotEmpty()
            val off = ChatButton.mutedName(m.name) || ChatButton.mutedName(st) || Regex("^(靜音|禁音|關閉|已關閉|off|muted)$", RegexOption.IGNORE_CASE).matches(st) ||
                m.n.isCheckable && m.n.isChecked && Regex("^(靜音|mute)$", RegexOption.IGNORE_CASE).matches(m.name)
            if (saw != museMic) { museMic = saw; museSaw = (museSaw + " 麥克風" + saw + "@${m.x},${m.y}").takeLast(900); DiagLog.add(pal.name, "它的麥克風鈕 $saw @${m.x},${m.y}，當作" + (if (off) "關著" else if (known) "開著" else "開著（看不出來）")) }
            MicTruth.seen(now, !off, sysMuted)
            if (!off) gptWantOn = false
            else if (gptWantOn && !sysMuted && !micHold && !GlassesLink.parked && now - gptBtnAt > 1_800L) { gptBtnAt = now; DiagLog.add("麥克風", "Muse 自己那顆關著，按開：" + press(k, m)) }
        }
        gptMic()
        if (pocketView == null || now - museDownAt < 4_000L) return
        val w = screenSize()[0].coerceAtLeast(1); val r = android.graphics.Rect()
        val down = k.firstOrNull { it.tap && it.x in 46..54 && it.y in 74..86 && it.name.length <= 12 && run { it.n.getBoundsInScreen(r); r.width() * 100 / w <= 16 } } ?: return
        museDownAt = now
        DiagLog.add(pal.name, "沒有停在最底，按往下的箭頭「${if (down.button) down.name.take(12) else ""}」@${down.x},${down.y}：" + (if (clickUp(down.n)) "按下去了" else "按不下去"))
    }

    /** 在 Muse 裡說「開新對話」。 */
    private fun museChat(back: Boolean) {
        val now = System.currentTimeMillis()
        if (now - chatAt < 6_000L) return
        if (back) { DiagLog.add(pal.name, "「回上一個對話」：Muse 這邊還不會，不動"); chatNote("Muse 這邊還不會回上一個", "要找我，說「Hey Claude」", 5_000L); return }
        chatAt = now
        if (GlassesLink.parked) { lastToggleAt = now; tapTimes.clear(); doTripleToggle(false, now) }
        else if (micHold || sysMuted || MicTruth.buttonOff) voiceUnmute("開新對話")
        callStart("開新對話", pal.name)
        val my = ++voiceJob
        callJob = -1
        wakeThen("Muse 開新對話", my) { museOpen(my, true) }
    }

    private fun museOpen(my: Int, fresh: Boolean) {
        fun launch(): Boolean = try {
            val it = packageManager.getLaunchIntentForPackage(pal.pkg)
            if (it == null) false else { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT); startActivity(it); true }
        } catch (t: Throwable) { DiagLog.error("Muse", "叫不出來", t); false }
        if (!launch()) { callStop("Muse 叫不出來"); chatNote("沒有打開 Muse", "叫不出來", 6_000L); return }
        exitPocket("打開 Muse")
        gptOn = true; gptReady = false; gptVoiceAt = 0L; gptGone = 0L; gptShapes = 0; gptShape = ""; gptMine = ""; gptLinger = 0L; gptLeftAt = 0L
        gptWantOn = false; gptMicName = ""; MicTruth.noVoice()
        gptWatch(true)
        transcript.entries.clear(); transcriptBack = 0; transcriptShown = ""; transcriptLive = ""; transcriptStep = ""
        val from = System.currentTimeMillis()
        // 0 等它開好　1 按電話　2 接通了　3 掛掉舊的　4 打開左邊　5 按筆　6 等新的那一頁
        var stage = 0; var at = from; var hits = 0; var pressedAt = 0L; var readyAt = 0L; var last = emptyList<Knob>()
        var asked = false; var killed = false; var tabbed = false; var made = false; var noted = false
        fun step(n: Int, s: String) { DiagLog.add("Muse", s + "（這步 ${System.currentTimeMillis() - at} 毫秒）"); stage = n; at = System.currentTimeMillis(); hits = 0; pressedAt = 0L; noted = false }
        fun fail(s: String) {
            DiagLog.add("Muse", "停在第 $stage 步：$s。畫面上的鈕：" + gptText(last))
            callStop("Muse 沒接好"); gptEnd("沒做完"); chatNote("Muse 沒有接好", s, 8_000L)
        }
        fun tap(k: List<Knob>, b: Knob, what: String) { hits++; pressedAt = System.currentTimeMillis(); DiagLog.add("Muse", "按$what「${b.name.take(14).ifEmpty { "沒名字" }}」@${b.x},${b.y}：" + press(k, b)) }
        main.postDelayed(object : Runnable {
            override fun run() {
                if (my != voiceJob || !gptOn || !isMuse) return
                val now = System.currentTimeMillis()
                if (Build.VERSION.SDK_INT >= 33) try { clearCache() } catch (_: Throwable) {}
                val root = findClaudeRoot()
                // 第一次打電話，手機會問要不要給 Muse 麥克風：那個要他自己按，我們不按
                if (!asked && stage == 1 && hits > 0 && (lastForeground.contains("permissioncontroller") || lastForeground == "com.lbe.security.miui")) {
                    asked = true; at = now
                    DiagLog.add("Muse", "手機在問要不要給 Muse 權限，等他自己按")
                    chatNote("Muse 要用麥克風", "手機上在問，請你自己按", 20_000L)
                }
                if (root != null) try {
                    val k = knobs(root, 110); last = k
                    val can = now - pressedAt > 3_500L && hits < 3
                    val comm = audioMode() == AudioManager.MODE_IN_COMMUNICATION
                    when (stage) {
                        0 -> {
                            if (readyAt == 0L && k.any { it.y > 80 && (it.tap || it.button) }) readyAt = now
                            if (readyAt != 0L && now - readyAt > 450L) {
                                DiagLog.add("Muse", "0 開起來了，畫面上的鈕：" + gptText(k)); gptDump(root, "0")
                                if (fresh && !made && (comm || someoneRecording())) step(3, "0 先掛掉這一通")
                                else if (comm) step(2, "0 它本來就在通話")
                                else if (fresh && !made) step(4, "0 去開新的") else step(1, "0 好了")
                            }
                        }
                        1 -> if (comm || hits > 0 && now - pressedAt > 1_500L && someoneRecording()) step(2, "1 接通了")
                        else if (can && now - at > 250L) {
                            val b = museCallKnob(k)
                            val tab = k.firstOrNull { it.y > 92 && it.name in MUSE_TAB }
                            if (b != null) tap(k, b, "電話")
                            else if (now - at > 1_500L && museDrawer(k)) { at = now; performGlobalAction(GLOBAL_ACTION_BACK) }
                            else if (now - at > 2_500L && !tabbed && !fresh && tab != null) { tabbed = true; DiagLog.add("Muse", "1 這一頁沒有電話，按最下面的「${tab.name}」：" + press(k, tab)) }
                            else if (now - at > 6_000L) { fail("找不到電話的鈕"); return }
                        }
                        2 -> if (now - at > 1_800L) {
                            val seen = gptText(k); museSaw = "通話中的鈕：$seen"; museMic = ""
                            DiagLog.add("Muse", "2 通話中，畫面上的鈕：$seen"); gptDump(root, "2")
                            gptReady = true; gptVoiceAt = now; musePrime = true; museQuiet = true
                            val lens = GlassesLink.linkReady
                            if (pocketView == null && lens) enterPocket()
                            step(9, if (lens) "2 好了，進口袋模式" else "2 好了。眼鏡沒連著，不進口袋模式，看手機的畫面")
                            if (!(lens && robotCall())) chatNote("Muse", "直接講就好", 5_000L)
                            return
                        }
                        3 -> if (!comm && !someoneRecording()) { if (now - at > 500L) step(4, "3 這一通結束了") }
                        else if (can) {
                            val b = museHangKnob(k)
                            if (b != null) tap(k, b, "掛斷")
                            else if (!noted) { noted = true; DiagLog.add("Muse", "3 找不到掛斷的鈕。畫面上的鈕：" + gptText(k)) }
                        }
                        4 -> if (museDrawer(k)) step(5, "4 左邊打開了")
                        else if (can && now - at > 250L) { val b = museMenuKnob(k); if (b != null) tap(k, b, "左上角") else if (now - at > 5_000L) { fail("找不到左上角的鈕"); return } }
                        5 -> if (pressedAt != 0L && !museDrawer(k)) { made = true; step(6, "5 新的那一頁") }
                        else if (can && now - at > 450L) {
                            if (!noted) { noted = true; DiagLog.add("Muse", "5 左邊那一頁最下面的鈕：" + gptText(k.filter { it.y > 92 })) }
                            val b = musePenKnob(k); if (b != null) tap(k, b, "新的") else if (now - at > 4_000L) { performGlobalAction(GLOBAL_ACTION_BACK); fail("找不到開新對話的鈕"); return }
                        }
                        6 -> if (now - at > 700L) { DiagLog.add("Muse", "6 新的那一頁，畫面上的鈕：" + gptText(k)); step(1, "6 去按電話") }
                    }
                } catch (t: Throwable) { DiagLog.error("Muse", "出錯", t); fail("出錯了"); return }
                // 掛不掉：把 Muse 這次在跑的結束掉再打開。對話在它那邊有存
                if (stage == 3 && !killed && now - at > 6_000L) {
                    killed = true; DiagLog.add("Muse", "3 掛不掉，把 Muse 關掉重開"); gptKill()
                    readyAt = 0L; step(0, "3 重開")
                    main.postDelayed({ if (my == voiceJob && gptOn) launch() }, 1_200L)
                    main.postDelayed(this, 2_500L); return
                }
                if (now - at > (if (asked) 45_000L else 16_000L)) { fail(if (root == null) "看不到它的畫面" else "等太久沒有反應"); return }
                main.postDelayed(this, 250L)
            }
        }, 350L)
    }

    // ChatGPT 的球球叫「切換專注模式」。12-29 11:28 量到：剛開語音在畫面正中間（直 50），往下滑以後在直 81，字才出來
    private var ballTry = 0
    private var ballFree = false
    private var ballAt = 0L
    private fun ballKnob(k: List<Knob>) = k.firstOrNull { it.name.contains("專注模式") || it.name.contains("focus mode", true) }
    private fun ballSwipe() {
        exitPocket("要滑 ${pal.name} 的球球")
        val z = screenSize()
        Thread { try { ProcessBuilder("su", "-c", "input swipe ${z[0] / 2} ${z[1] * 30 / 100} ${z[0] / 2} ${z[1] * 78 / 100} 260").start().waitFor() } catch (_: Throwable) {} }.start()
    }
    /** 通話中一直看著：球球又跑回中間（像他自己重開了語音），就再把它弄下去。口袋模式的黑幕會擋住滑的那一下，所以先用按的，不行才拿掉黑幕滑，滑完放回去。 */
    private fun gptLook() {
        val now = System.currentTimeMillis()
        if (now - gptLookAt < 1_100L) return
        gptLookAt = now
        val root = findClaudeRoot() ?: return
        val k = knobs(root, 110)
        // ChatGPT 自己那顆麥克風鈕。開著的時候叫「關閉麥克風」（12-29 量到），關著的時候叫什麼還沒看過，所以「有麥克風、不是關閉開頭」就當作關著
        if (isMuse) { museLook(k, now); return }
        k.firstOrNull { it.button && (if (isMuse) false else it.y > 85 && it.x in 55..86) && (it.name.contains("麥克風") || it.name.contains("靜音") || it.name.contains("microphone", true) || it.name.contains("mute", true)) }?.let { m ->
            val n = m.name.lowercase()
            val on = n.startsWith("關閉") || n == "靜音" || n.startsWith("mute") || n.startsWith("turn off")
            if (m.name != gptMicName) { gptMicName = m.name; DiagLog.add(pal.name, "它的麥克風鈕現在叫「${m.name.take(14)}」，當作" + (if (on) "開著" else "關著")) }
            MicTruth.seen(now, on, sysMuted)
            if (on) gptWantOn = false
            else if (gptWantOn && !sysMuted && !micHold && !GlassesLink.parked && now - gptBtnAt > 1_800L) { gptBtnAt = now; DiagLog.add("麥克風", "${pal.name} 自己那顆關著，按開：" + press(k, m)) }
            gptMic()
        }
        val ball = ballKnob(k) ?: return
        if (ball.y >= 65) { if (ballTry > 0) DiagLog.add(pal.name, "球球下去了（直 ${ball.y}）"); ballTry = 0; ballFree = true; return }
        if (pocketView == null && (ballFree || ballTry >= 2)) return          // 手機在他手上：弄好一次就不跟他搶
        if (ballTry >= 4 || now - ballAt < 2_500L) return
        ballAt = now
        ballTry++
        val pocket = pocketView != null
        val press = pocket == (ballTry % 2 == 1)
        DiagLog.add(pal.name, "球球在中間（直 ${ball.y}），字幕出不來，" + (if (press) "用按的" else "用滑的") + "弄下去（第 $ballTry 次）")
        if (press) clickUp(ball.n)
        else { ballSwipe(); if (pocket) main.postDelayed({ if (gptOn && pocketView == null && GlassesLink.linkReady) enterPocket() }, 1_000L) }
    }
    private var gptLowAt = 0L
    private var gptLookAt = 0L
    private var gptMicName = ""
    private var gptWantOn = false       // 他要 ChatGPT 聽，可是它自己那顆鈕關著：看得到就按開
    private var gptBtnAt = 0L

    /**
     * 0.99.66：他自己用手打開 ChatGPT 的語音（或 GlassTalk 中途重開過、或從 Claude 再切回去），一樣接著看：
     * 口袋按鈕、字幕、靜音、收音、點三下、「Hey Claude」都跟用喊的打開一樣。以前只有喊「Hey GPT」才有。
     * 手機在通話的聲音模式、畫面上真的有它的麥克風鈕或球球，才算。
     */
    private fun gptAdopt(p: Pal) {
        if (TalkState.running || Prefs.glassesOff || !Prefs.mirrorTranscript || GlassesLink.parked || GlassesLink.callShowing()) return
        if (audioMode() != AudioManager.MODE_IN_COMMUNICATION || System.currentTimeMillis() - gptLeftAt < 8_000L) return
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return
        if (root.packageName?.toString() != p.pkg) return
        val k = knobs(root, 110)
        if (p === MUSE) {
            // 要真的看到它掛斷的鈕才算。認不出來就記一次鈕的名字（還沒看過它通話的畫面），不動
            if (museHangKnob(k) == null) {
                if (System.currentTimeMillis() - museSeenAt > 120_000L) { museSeenAt = System.currentTimeMillis(); val old = pal; pal = p; DiagLog.add(p.name, "手機在通話、Muse 在最前面，可是沒看到掛斷的鈕。畫面上的鈕：" + gptText(k)); pal = old }
                return
            }
        } else if (ballKnob(k) == null && k.none { it.button && it.y > 85 && it.name.contains("麥克風") }) return
        pal = p
        if (isMuse) { musePrime = true; museQuiet = true; museSaw = "你自己開的，通話中的鈕：" + gptText(k); museMic = ""; DiagLog.add("Muse", museSaw) }
        gptOn = true; gptReady = true; gptVoiceAt = System.currentTimeMillis(); gptGone = 0L; gptShapes = 0; gptShape = ""; gptMine = ""; gptLinger = 0L
        gptWantOn = false; gptMicName = ""; MicTruth.noVoice()
        ballTry = 0; ballAt = 0L; ballFree = true        // 他自己在看畫面，球球先不動；進口袋模式才弄下去
        gptWatch(true)
        transcript.entries.clear(); transcriptBack = 0; transcriptShown = ""; transcriptLive = ""; transcriptStep = ""
        hideBubble()
        DiagLog.add(pal.name, "你自己開的 ${pal.name} 語音，接著看：口袋按鈕、字幕、口令都有了")
        gptMic(); gptScan()
    }

    /** 每秒看一次：它的語音停了六秒，就當作講完了，換回 Claude。 */
    private fun gptTick() {
        if (!gptReady) return
        // 0.99.58：他自己點回 Claude，就換回看 Claude。以前會一直等 ChatGPT，Claude 這邊的字幕跟口令都沒人看
        if (lastForeground.startsWith(CLAUDE_PKG_PREFIX) && try { rootInActiveWindow?.packageName?.toString()?.startsWith(CLAUDE_PKG_PREFIX) == true } catch (_: Throwable) { false }) {
            gptLinger = System.currentTimeMillis(); gptEnd("你自己回到 Claude"); return
        }
        if (gptTalking()) {
            if (gptGone != 0L) ballFree = false         // 語音停了又開：球球又在中間，弄下去一次
            gptGone = 0L
            if (claudeOnScreen()) { if (bubble == null && pocketView == null) showBubble(); gptLook() }
            return
        }
        if (gptGone == 0L) gptGone = System.currentTimeMillis()
        else if (System.currentTimeMillis() - gptGone > 6_000L) { gptEnd("它的語音停了"); chatNote("${pal.name} 掛斷了", "要找我，說「Hey Claude」", 6_000L) }
    }

    /** 它的語音開著沒。眼鏡沒連著的時候，聲音模式可能是「一般」，要再看有沒有人在收音（Claude 也是這樣）。 */
    private fun gptTalking() = audioMode() == AudioManager.MODE_IN_COMMUNICATION || someoneRecording()

    // 他自己回到 Claude 的時候，ChatGPT 的語音可能還開著。等 Claude 的語音一開，就把 ChatGPT 關掉，不讓兩個一起聽
    private var gptLinger = 0L
    private fun gptLingerTick() {
        if (System.currentTimeMillis() - gptLinger > 600_000L) { gptLinger = 0L; return }
        if (gptOn || !claudeOnScreen()) return
        val root = findClaudeRoot() ?: return
        if (!voiceScreen(root)) return
        gptLinger = 0L
        DiagLog.add(pal.name, "Claude 的語音開了，把 ${pal.name} 關掉，免得兩個一起聽")
        gptKill()
    }
    /** Muse 不用「強制停止」：那樣它的通知會全部停掉，要等下次打開才恢復。只把它現在在跑的結束掉。 */
    private fun gptKill() {
        val cmd = if (isMuse) "pkill -9 -f '^com.facebook.aura'" else "am force-stop com.openai.chatgpt"
        Thread { try { ProcessBuilder("su", "-c", cmd).start().waitFor() } catch (_: Throwable) {} }.start()
    }

    private fun gptMic() {
        val comm = gptTalking()
        if (comm && gptReady) AwayEar.sawClaudeMic()        // 語音開著：靜音、收音、去 Rokid 那邊這些口令照樣有用
        // 只照真的畫：系統的關著，或 ChatGPT 那顆關著，才畫靜音
        showMic(if (!comm || !gptReady) MicTruth.Show.NONE else if (sysMuted || MicTruth.buttonOff) MicTruth.Show.OFF else MicTruth.Show.ON)
    }

    private fun gptEnd(why: String) {
        if (!gptOn) return
        if (isMuse && museSaw.isNotEmpty()) { DiagLog.add("Muse", "這一通看到的：$museSaw"); museSaw = "" }
        gptOn = false; gptReady = false; gptGone = 0L
        gptWatch(false)
        // 0.99.64：離開了就把我們關的還回去，不可以把整支手機的麥克風留在關著
        gptWantOn = false; gptMicName = ""
        hideBubble()
        if (!GlassesLink.parked) { releaseHold("離開 ${pal.name}", false); if (sysMuted) sysMute(false, "離開 ${pal.name}") }
        MicTruth.noVoice()
        transcript.entries.clear(); transcriptBack = 0; transcriptShown = ""; transcriptLive = ""; transcriptStep = ""
        GlassesLink.setUserText(""); GlassesLink.setStatusAndBody("", "")
        exitPocket("${pal.name}：$why")
        DiagLog.add(pal.name, "換回看 Claude：$why")
    }

    /** ChatGPT 開著的時候說了別的：只是要回到畫面的就留在 ChatGPT，其他的都是要找 Claude。 */
    private fun gptOr(how: String) {
        if (how != "連點三下回來" && how != "進口袋" && how != "收音" && how != "顯示鏡片" && how != "錄鏡片") { gptLeave(how); return }
        DiagLog.add(pal.name, "「$how」：回到 ${pal.name} 這邊")
        val my = ++voiceJob
        wakeThen(how, my) { val lens = GlassesLink.linkReady; if (claudeOnScreen()) { if (pocketView == null && lens) enterPocket() } else bringClaude(pocket = lens) }
    }

    private var gptLeftAt = 0L
    /** 結束 ChatGPT 的語音，回 Claude 做他要的那件事。 */
    private fun gptLeave(how: String, then: (() -> Unit)? = null) {
        if (System.currentTimeMillis() - gptLeftAt < 8_000L) return
        gptLeftAt = System.currentTimeMillis()
        DiagLog.add(pal.name, "「$how」：結束 ${pal.name} 的語音，回 Claude")
        val my = ++voiceJob
        val from = System.currentTimeMillis(); var hits = 0; var pressedAt = 0L; var shut = false
        if (GlassesLink.parked) { lastToggleAt = from; tapTimes.clear(); doTripleToggle(false, from) }
        releaseHold(how, false); if (sysMuted) sysMute(false, how); mutedByUs = false
        fun back() {
            gptEnd(how)
            main.postDelayed({ if (then != null) then() else if (how == "開新對話") newChat(false) else if (how == "回上一個對話") newChat(true) else openVoice(how) }, 600L)
        }
        main.post(object : Runnable {
            override fun run() {
                if (my != voiceJob) return
                val now = System.currentTimeMillis()
                if (!gptTalking()) { DiagLog.add(pal.name, "它的語音結束了（${now - from} 毫秒）"); back(); return }
                val root = findClaudeRoot()
                if (root != null && now - pressedAt > 1_500L && hits < 2) {
                    if (Build.VERSION.SDK_INT >= 33) try { clearCache() } catch (_: Throwable) {}
                    val k = knobs(root, 110)
                    // 11:28 量到：「結束」在橫 85、直 93，可以按的是它外面三層的那一格，所以這裡不看它自己能不能按，clickUp 會往外找
                    val b = if (isMuse) museHangKnob(k) else k.filter { ChatButton.hang(it.name) && it.y > 80 }.maxByOrNull { it.x }
                    if (b != null) { hits++; pressedAt = now; DiagLog.add(pal.name, "按它的「${b.name}」@${b.x},${b.y}：" + press(k, b)) }
                    else if (hits == 0) { hits = 2; DiagLog.add(pal.name, "找不到它結束語音的鈕。畫面上的鈕：" + gptText(k)) }
                }
                // 按不到就把 ChatGPT 整個關掉（對話在它那邊有存），不可以讓兩個一起聽
                if (!shut && now - from > 4_000L) { shut = true; DiagLog.add(pal.name, "按不掉，把 ${pal.name} 關掉"); gptKill() }
                if (now - from > 9_000L) { DiagLog.add(pal.name, "九秒了，照樣回 Claude"); back(); return }
                main.postDelayed(this, 350L)
            }
        })
    }

    /** 讀 ChatGPT 的字幕：靠右的是他講的，靠左的是 ChatGPT。排字、放字的速度跟 Claude 用同一套。 */
    private fun gptScan() {
        val root = findClaudeRoot() ?: return
        val w = resources.displayMetrics.widthPixels.coerceAtLeast(1); val h = screenHeight().coerceAtLeast(1)
        class T(val t: String, val top: Int, val l: Int, val r: Int, val low: Int)
        val out = ArrayList<T>(); val shape = StringBuilder(); val b = android.graphics.Rect()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 110 || out.size > 200 || !n.isVisibleToUser) return
            val cls = n.className?.toString().orEmpty()
            val t = n.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && !n.isEditable && !cls.endsWith("Button") && !cls.endsWith("EditText") && t.any { Character.isLetter(it) }) {
                n.getBoundsInScreen(b)
                out.add(T(t, b.top, b.left, b.right, b.bottom))
                if (shape.length < 1200) shape.append(' ').append(cls.substringAfterLast('.')).append('@').append(b.top * 100 / h).append(',').append(b.left * 100 / w).append('-').append(b.right * 100 / w).append(':').append(t.length)
                    .append(if (t.length <= 4 && !isMuse) "「$t」" else "")
            }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1)
        }
        walk(root, 0)
        val sig = out.joinToString("|") { "${it.top * 20 / h},${it.l * 20 / w}" }
        if (gptReady && sig != gptShape && gptShapes < 40) { gptShape = sig; gptShapes++; DiagLog.add(pal.name, "字在哪裡（上緣,左-右 都是百分之幾:幾個字）：$shape") }
        if (!gptReady) return
        val blocks = ArrayList<Transcript.Block>()
        var lastLeft = -1
        for (x in out) {
            // 0.99.60：整段都被標題列蓋住的才不看。以前看上緣，回答一長、上緣捲出畫面，整段就不見了（12-29 11:28 量到新的字是從最上面往下排）
            if (x.low < h * 13 / 100 || x.top > h * 86 / 100) continue             // 標題列跟最下面那排
            val t = TextChunker.clean(x.t).trim()
            if (t.isEmpty() || GPT_SKIP.matches(t) || isMuse && MUSE_SKIP.matches(t)) continue
            if (x.l <= w * 2 / 100 && x.r >= w * 98 / 100) continue             // 整排寬的是它系統的一行字（12-29 19:28 量到 0-100），真的回答左邊從 3、4 開始
            // 0.99.84：Muse 的泡泡比較寬。01-02 16:30:23 他講到第 16 個字、換行以後，就從「你」變成 Muse 講的。
            // 截圖量到：他的字左邊最少 15、右邊到 92；Muse 的字左邊 8、右邊最多 85
            val user = if (isMuse) x.l >= w * 10 / 100 && x.r >= w * 88 / 100 else x.l >= w * 17 / 100 && x.r >= w * 84 / 100
            // 檔案卡片最下面那兩行（檔名、MD）不是它講的話，不放到鏡片上
            if (isMuse && !user && MUSE_FILE.matches(t)) { if (lastLeft == x.l && blocks.isNotEmpty() && !blocks.last().user) blocks.removeAt(blocks.size - 1); continue }
            lastLeft = x.l
            if (t.length < 2 && !user) continue
            if (!user && x.l > w * 45 / 100) continue
            if (blocks.lastOrNull()?.text == t) continue
            blocks.add(Transcript.Block(user, t, false))
        }
        if (blocks.isNotEmpty()) lastReadAt = System.currentTimeMillis()
        // 0.99.58：眼鏡沒連著就沒有小幫手，從 ChatGPT 畫面上他自己講的那一句認「Hey Claude」。只認這一句，整句就是它才算
        val mine = blocks.lastOrNull { it.user }?.text.orEmpty()
        if (isMuse && musePrime) gptMine = mine            // 上一次對話留下來的，不算他現在講的
        else if (mine.isNotEmpty() && mine != gptMine) {
            gptMine = mine
            if (LensVoice.parse(mine) == LensVoice.Cmd.HEY) { gptLeave("Hey Claude"); return }
        }
        ensureGlasses()
        transcriptLive = ""; transcriptStep = ""
        // 0.99.83：Muse 打開就是上一次的對話。那些舊的當作看過了，不放到鏡片上，等有新的字才開始
        if (isMuse && musePrime) {
            if (blocks.isEmpty() && System.currentTimeMillis() - gptVoiceAt < 4_000L) return
            musePrime = false
            transcript.sync(blocks, false); transcript.revealAll(); transcriptBack = 0
            DiagLog.add(pal.name, "畫面上本來的 ${blocks.size} 段當作看過了")
            showBubble(); return
        }
        val changed = transcript.sync(blocks, captionsOn())
        if (isMuse && museQuiet) { if (!changed) { showBubble(); return }; museQuiet = false }
        if (transcript.lastSyncNewUser) { transcript.revealAll(); transcriptBack = 0 }
        if (changed) { newSinceHeartbeat++; lastFreshAt = System.currentTimeMillis(); holdScreen() }
        if (transcript.pending() && !revealWaiting) revealStep() else showTranscript()
        // 0.99.66：不幫 ChatGPT 往下捲了。12-29 對過紀錄：每捲一次，一兩秒後球球就跑回中間、字幕不見（20:21、20:23、20:59 每次都是），
        // 因為往上推就是它「回到球球」的手勢。它自己會跟著新的字捲。這裡只記最後一段有沒有超出畫面
        val end = out.lastOrNull { it.top <= h * 86 / 100 }?.low ?: 0
        if (end > h * 78 / 100 && System.currentTimeMillis() - gptLowAt > 20_000L) { gptLowAt = System.currentTimeMillis(); DiagLog.add(pal.name, "最後一段的下緣在直 ${end * 100 / h}，可能有字在畫面外面") }
        showBubble()            // JJ 12-29 21:02「在 ChatGPT 畫面沒有口袋的按鈕可以按」
    }
    private val MUSE_FILE = Regex("^(MD|PDF|DOCX?|XLSX?|PPTX?|CSV|TXT|HTML?|JSON|PNG|JPE?G|ZIP)$")
    private val MUSE_SKIP = Regex("^(Muse|訊息|Message|(上午|下午|昨天|今天|星期.|週.).{0,12}|\\d{1,2}:\\d{2}.{0,4}|(正在)?(聆聽|連線|連接|撥號|通話)中?.{0,4}|點一下.*|輕觸.*|(語音)?通話已?(結束|開始).*)$", RegexOption.IGNORE_CASE)
    private val GPT_SKIP = Regex("^(詢問任何問題|詢問 ChatGPT|傳訊息給 ChatGPT|ChatGPT.*(可能會|可能会)出錯.*|ChatGPT can make mistakes.*|Ask anything|Message ChatGPT|ChatGPT|處理中.{0,3}|思考中.{0,3}|搜尋中.{0,3}|正在(搜尋|思考|處理).{0,6}|正在聆聽.*|正在連線.*|開始說話.*|點一下.*|Listening.*|Connecting.*|Start (talking|speaking).*|Tap to.*)$", RegexOption.IGNORE_CASE)

    /** 語音畫面的麥克風鈕在不在（在＝語音開著）。 */
    private fun voiceScreen(root: AccessibilityNodeInfo): Boolean {
        var hit = false
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || hit) return
            val label = (n.contentDescription ?: n.text)?.toString()?.trim().orEmpty()
            if (label.length in 1..24 && n.isCheckable && muteKind(label) == 3) { hit = true; return }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1)
        }
        walk(root, 0)
        return hit
    }

    /** 畫面最下面那一排按鈕的名字（只看按鈕自己的說明，不看對話的字）。回傳名字，跟認到的「開語音」那顆。 */
    private fun bottomButtons(root: AccessibilityNodeInfo): Pair<List<String>, AccessibilityNodeInfo?> {
        val screen = android.graphics.Rect(); root.getBoundsInScreen(screen)
        val r = android.graphics.Rect()
        val names = ArrayList<String>()
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            val d = n.contentDescription?.toString()?.trim().orEmpty()
            if (d.isNotEmpty() && d.length <= 24) {
                n.getBoundsInScreen(r)
                val low = screen.height() > 0 && r.centerY() - screen.top > screen.height() * 7 / 10
                val tap = n.isClickable || n.parent?.isClickable == true
                if (low && tap && names.size < 14) names.add(d.take(16) + (if (n.isEnabled) "" else "(灰)"))
                // 0.99.54：新對話那一頁，打字框在畫面中間（12-29 08:34 量到「語音模式」在 69%，鍵盤出來還會更高），只看最下面三成就找不到。
                // 名字要整個一樣才算，位置放寬到下面三分之二
                if (tap && hit == null && n.isEnabled && r.centerY() - screen.top > screen.height() * 3 / 10 && VoiceButton.matches(d)) hit = n
            }
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, depth + 1)
        }
        walk(root, 0)
        return names to hit
    }

    // ── 0.99.80：Claude 停在別的分頁（JJ 01-01 19:30「下方有 CODE 這個選項⋯我說嘿克勞德的時候，那你記得把它移回對話左邊這邊」）──
    // 01-01 19:28:22 那次：等的時候換到 Code 那一頁，那一頁也有「語音模式」，就按在那裡，14 秒沒開起來，喊了一百秒都沒接上。
    // 最下面那排：現在停在哪一頁，那一顆就不能按；別的三顆可以按。所以「對話」可以按＝現在不在對話那一頁。
    // 分頁切過去以後，舊的樣子會在系統裡留幾秒（19:28:43 那一筆），所以要先丟掉舊的重讀，連看兩次都一樣才按。最多按兩次，不行就照以前的做法。
    private class TabBack { var first = true; var seenAt = 0L; var hits = 0; var at = 0L; var said = false }
    private val CHAT_TAB = setOf("對話", "聊天", "Chat", "Chats")
    private val OTHER_TABS = setOf("專案", "Code", "成品", "Projects", "Artifacts")

    private fun canPress(n: AccessibilityNodeInfo): Boolean {
        for (x in listOf(n, try { n.parent } catch (_: Throwable) { null })) {
            if (x == null) continue
            if (!(try { x.refresh() } catch (_: Throwable) { false })) continue
            if (x.isSelected) return false
            if (x.isClickable) return true
        }
        return false
    }

    /** 不在對話那一頁的時候，回傳最下面的「對話」那顆；已經在對話、或看不到那一排，就是 null。 */
    private fun chatTab(k: List<Knob>): Knob? {
        val b = k.firstOrNull { it.y >= 88 && it.x < 35 && it.tap && it.name in CHAT_TAB } ?: return null
        val side = k.filter { it.name in OTHER_TABS && it.x > b.x && kotlin.math.abs(it.y - b.y) <= 3 }.map { it.name }.toSet()
        return if (side.size >= 2 && canPress(b.n)) b else null
    }

    /** 回 true＝正在換回對話那一頁，這一輪先不要做別的。 */
    private fun backToChat(root: AccessibilityNodeInfo, t: TabBack): Boolean {
        if (gptOn || t.hits >= 2 && System.currentTimeMillis() - t.at > 900L) return false
        val now = System.currentTimeMillis()
        if (t.hits > 0 && now - t.at < 900L) return true
        return try {
            val fresh = t.first || t.seenAt != 0L || t.hits > 0
            t.first = false
            if (fresh && Build.VERSION.SDK_INT >= 33) try { clearCache() } catch (_: Throwable) {}
            val k = knobs((if (fresh) findClaudeRoot() else null) ?: root)
            val b = chatTab(k)
            if (b == null) {
                t.seenAt = 0L
                if (t.hits > 0 && !t.said) { t.said = true; DiagLog.add("分頁", "回到「對話」那一頁了（${now - t.at} 毫秒）") }
                false
            } else if (t.seenAt == 0L) { t.seenAt = now; true }
            else if (now - t.seenAt < 250L) true
            else {
                t.hits++; t.at = now; t.seenAt = 0L
                val on = k.firstOrNull { it.name in OTHER_TABS && !it.tap && kotlin.math.abs(it.y - b.y) <= 3 }?.name ?: "不知道哪一頁"
                DiagLog.add("分頁", "Claude 停在「$on」那一頁，按最下面的「${b.name}」@${b.x},${b.y}（第 ${t.hits} 次）：" + (if (clickUp(b.n)) "按下去了" else "按不下去"))
                true
            }
        } catch (e: Throwable) { DiagLog.error("分頁", "看分頁的時候出錯", e); t.hits = 2; false }
    }

    private fun pressVoice(my: Int) {
        val tab = TabBack()
        val from = System.currentTimeMillis()
        var until = from + 14_000L
        var busy = false
        var pressed = false
        var names = emptyList<String>()
        var hungAt = 0L
        var hung = 0
        var backs = 0
        var backAt = 0L
        var deaf = 0L
        main.post(object : Runnable {
            override fun run() {
                if (my != voiceJob) return
                val root = findClaudeRoot()
                if (root != null) {
                    if (!pressed && backToChat(root, tab)) { until = maxOf(until, System.currentTimeMillis() + 14_000L); main.postDelayed(this, 300L); return }
                    // 0.99.74：斷線的那一通先結束掉，下面才會按「語音模式」開新的
                    val now = System.currentTimeMillis()
                    val k = if (!pressed && hung < 3) knobs(root) else emptyList()
                    if (!pressed && backs < 3 && now - backAt > 900L && sheetOn(if (k.isEmpty()) knobs(root) else k)) {
                        backs++; backAt = now
                        until = maxOf(until, now + 14_000L)
                        DiagLog.add("口袋", "Claude 上面跳出一張選單，按返回收掉（第 $backs 次）：" + (if (performGlobalAction(GLOBAL_ACTION_BACK)) "按了" else "按不下去"))
                        main.postDelayed(this, 600L)
                        return
                    }
                    // 語音畫面在，可是沒有在通話、也沒有人在收音：橫條被他按掉了也看得出來是斷的。只有「叫 Claude 來聽」才這樣判斷，等四秒
                    val voiceUp = !pressed && voiceScreen(root)
                    if (voiceUp && callAt != 0L && !callPlain && !callActive() && !someoneRecording()) { if (deaf == 0L) deaf = now } else deaf = 0L
                    val dead = lineCut(k) || deaf != 0L && now - deaf > 4_000L
                    if (!pressed && hung < 3 && dead && bottomButtons(root).second == null) {
                        val b = cutKnob(k)
                        if (b != null && now - hungAt > 1_800L) {
                            hung++; hungAt = now
                            until = now + 14_000L
                            if (callAt != 0L) callTop = "剛剛斷線了"
                            DiagLog.add("斷線", "先結束斷掉的那一通，按「${b.name}」@${b.x},${b.y}：" + (if (clickUp(b.n)) "按下去了" else "按不下去"))
                        } else if (b == null && hung == 0) { hung = 3; DiagLog.add("斷線", "找不到結束語音的鈕。畫面上的鈕：" + knobText(k)) }
                        main.postDelayed(this, 400L)
                        return
                    }
                    if (deaf != 0L && hung < 3) { main.postDelayed(this, 400L); return }
                    // 0.99.78：剛按了結束，語音畫面要一兩秒才收掉。12-30 17:56:55 橫條先不見、畫面還在，就以為「語音本來就開著」，沒有開新的，他只好再喊一次
                    if (voiceUp && hung in 1..2 && now - hungAt < 6_000L) { main.postDelayed(this, 300L); return }
                    if (voiceScreen(root)) {
                        DiagLog.add("口袋", if (pressed) "語音開好了，進口袋模式" else "語音本來就開著，進口袋模式")
                        if (callAt != 0L) callVoiceAt = System.currentTimeMillis()
                        // 本來就在口袋模式（從 Rokid 那邊說「傳訊息」回來）：不會再進一次，要問的話在這裡問
                        if (pocketView == null) main.postDelayed({ if (my == voiceJob && claudeOnScreen()) enterPocket() }, 500L) else askNow()
                        return
                    }
                    if (!pressed) {
                        // 別的 App 正在用通話的聲音（例如 LINE 電話）：不要去搶
                        if (audioMode() == AudioManager.MODE_IN_COMMUNICATION && !AwayEar.voice) { DiagLog.add("口袋", "別的 App 正在通話，不開 Claude 的語音"); callFail("別的 App 正在通話"); return }
                        val (n, b) = bottomButtons(root)
                        names = n
                        // 12-26 20:04 量到：Claude 正在回答的時候，「語音模式」那顆會換成「停止回應」，按不了。等它做完，最多等三分鐘
                        if (b == null && !busy && n.any { it.contains("停止回應") }) {
                            busy = true
                            until = from + 180_000L
                            DiagLog.add("口袋", "Claude 正在回答，還沒有「語音模式」那顆鈕：等它做完再按（最多三分鐘）")
                            // 0.99.63：JJ 12-29 19:18「剛剛都沒反應呢？」：19:14 喊了四次都有聽到，都在等，卻沒有告訴他
                            if (callAt != 0L) { callBusy = true; callTop = "Claude 還在忙，等它做完" }
                            chatNote("聽到了，Claude 還在忙", "等它做完，語音就會開", 6_000L)
                        }
                        if (b != null) {
                            until = System.currentTimeMillis() + 14_000L
                            pressed = clickUp(b)
                            DiagLog.add("口袋", "按「" + b.contentDescription + "」：" + (if (pressed) "按下去了" else "按不下去"))
                        }
                    }
                }
                // 等的時候他自己離開 Claude 去用別的，就不要再等，免得等一下忽然跳出來
                if (busy && !pressed && root == null) { DiagLog.add("口袋", "等的時候離開 Claude 了，這次不做"); callStop("離開 Claude 了"); return }
                if (System.currentTimeMillis() < until) main.postDelayed(this, 500L)
                else {
                    DiagLog.add("口袋", (if (pressed) "按了，可是 14 秒內語音沒開起來" else if (busy) "等了三分鐘，Claude 還在回答" else "找不到開語音的鈕") + "。最下面那排：" + names.joinToString("、").ifEmpty { "（沒有）" })
                    callFail(if (pressed) "語音沒有開起來" else if (busy) "它還在忙" else "找不到語音的鈕")
                }
            }
        })
    }

    private var voiceNoted = false
    /** 0.99.54：語音開著的畫面也記一次有哪些鈕（只寫鈕的名字）。「開新對話」要按結束語音那一顆，先知道它叫什麼。 */
    private fun noteVoice(root: AccessibilityNodeInfo) {
        if (voiceNoted || audioMode() != AudioManager.MODE_IN_COMMUNICATION) return
        voiceNoted = true
        val k = knobs(root).filter { it.tap }
        DiagLog.add("新對話", "語音畫面上的鈕：" + knobText(k.filter { it.button && (it.y > 75 || it.y < 14) }) + "；當成結束語音的＝" + (k.firstOrNull { ChatButton.end(it.name) }?.name ?: "還認不出來"))
    }

    /** 只看不按：語音沒開的時候，Claude 最下面那排按鈕叫什麼名字，有新的才記一行。用來對「開語音」那顆的真名。 */
    private fun noteBottom(root: AccessibilityNodeInfo) {
        if (bottomSeen.size > 30 || audioMode() != AudioManager.MODE_NORMAL) return
        val (names, b) = bottomButtons(root)
        if (names.isEmpty() || !bottomSeen.add(names.joinToString("、"))) return
        DiagLog.add("口袋", "Claude 語音沒開，最下面那排：" + names.joinToString("、") + "；開語音那顆＝" + (b?.contentDescription ?: "還認不出來"))
    }

    // 量你實際怎麼點鏡腿：每碰一下都記「距上一下隔多久」。先量再訂規則，不用猜。
    // （時間是手機收到訊號的時間，經過無線傳過來會有幾十毫秒的誤差。）
    private var lastTouchAt = 0L
    private var lastTripleGaps = ""

    private fun onTempleKey(key: String) {
        val now = System.currentTimeMillis()
        if (key == "KEY_DASHBOARD") {
            val gap = now - lastTouchAt
            DiagLog.add("鏡腿", if (lastTouchAt == 0L || gap > 5000L) "碰一下" else "碰一下（距上一下 $gap 毫秒）")
            lastTouchAt = now
        }
        else if (GlassesLink.parked && lastTouchAt != 0L && now - lastTouchAt < 1_500L) DiagLog.add("鏡腿", "（Rokid 那邊）收到 $key")
        // 0.66.0：一般電話響著／講著的時候，鏡腿是給電話用的（跟 Rokid 來電畫面寫的一樣：單擊接聽、連擊拒絕）。
        // 12-25 實測：鍵有放給 Rokid，Rokid 的畫面也出來了，可是它接不起來（原因沒查到）。所以由手機這邊自己接：
        // 用 root 送「接聽鍵／掛斷鍵」給手機，等於按了藍牙耳機上的接聽鈕。這段時間不叫字幕、不算連點三下。
        if (GlassesLink.callShowing()) {
            val mode = audioMode()
            val ringing = mode == AudioManager.MODE_RINGTONE
            val talking = mode == AudioManager.MODE_IN_CALL
            if (key == "KEY_ENTER" && ringing) phoneKey(5, "接聽")
            else if (key == "KEY_BACK" && ringing) phoneKey(6, "拒接")
            else if (key == "KEY_BACK" && talking) phoneKey(6, "掛斷")
            return
        }
        // 0.69.0：Rokid 的拍照頁開著，鏡腿是給它用的（點一下拍、點兩下離開），我們不跟著反應
        if (GlassCamera.on) return
        if (!TalkState.running && tripleTap(key, now)) {
            val park = !GlassesLink.parked
            DiagLog.add("鏡腿", (if (park) "連點三下：退出鏡片，交還給 Rokid" else "連點三下：回到鏡片") + "（三下的間隔：$lastTripleGaps）")
            doTripleToggle(park, now)
            // 0.99.13（JJ 12-27 20:42「回來點三下是不是就是需要像 Hey Claude 的那種效果？」）：
            // 以前點三下回來只把鏡片跟麥克風叫回來，手機停在哪就是哪，字幕沒得放、口袋模式也沒有。改成跟說「Hey Claude」走同一段。
            if (!park) tripleBack()
            return
        }
        // 退下的時候，鏡腿的其他動作是給 Rokid 用的，不要跟著翻頁
        if (GlassesLink.parked) return
        if (!Prefs.mirrorTranscript || TalkState.running) return
        // 每一次碰鏡腿都會先送一個 KEY_DASHBOARD（手指碰到的那一下），之後才是點（ENTER）或滑（方向鍵）。
        // 實測滑有反應、點卻沒把字幕叫回來，表示點的那個 ENTER 不一定每次都送。
        // 所以改成：字幕清掉的時候，手指一碰到鏡腿就叫回來，不等 ENTER。
        if (key == "KEY_DASHBOARD") {
            if (transcriptHidden) {
                DiagLog.add("鏡腿", "碰到鏡腿：把字幕叫回來")
                transcriptHidden = false
                transcriptShown = ""
                showTranscript()
            }
            return
        }
        if (now - lastTempleLogAt > 2000L) {
            lastTempleLogAt = now
            DiagLog.add("鏡腿", "收到 $key")
        }
        when (key) {
            "KEY_ENTER" -> {
                DiagLog.add("鏡腿", "點一下：把字幕叫回來" + (if (transcriptBack > 0) "，並回到最新" else ""))
                transcriptBack = 0
                transcriptHidden = false
                transcriptShown = ""
                showTranscript()
            }
            "KEY_LEFT", "KEY_UP", "KEY_RIGHT", "KEY_DOWN" -> {
                if (now - lastSwipeAt < 300L) return
                lastSwipeAt = now
                // 跟眼鏡自己的音量頁同一個方向：右（往後滑的那個鍵）大聲，左小聲。翻字幕改由手機音量鍵負責。
                val louder = key == "KEY_RIGHT" || key == "KEY_DOWN"
                DiagLog.add("鏡腿", "滑一下（$key）：" + templeVolume(louder))
            }
        }
    }

    /**
     * 鏡腿滑動調音量：調的是「現在正在用的那一條」。
     * 通話模式（Claude 選「藍牙」出口時）調通話音量；一般模式（選 Glasses 出口時）調媒體音量。
     * 媒體音量在這支手機有 150 格，一格一格調幾乎沒感覺，所以一次走十五分之一。
     */
    private fun templeVolume(louder: Boolean): String {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val inCall = am.mode == AudioManager.MODE_IN_COMMUNICATION || am.mode == AudioManager.MODE_IN_CALL
            val stream = if (!inCall) AudioManager.STREAM_MUSIC else if (am.isBluetoothScoOn) 6 else AudioManager.STREAM_VOICE_CALL
            val name = when (stream) { AudioManager.STREAM_MUSIC -> "媒體"; 6 -> "藍牙通話"; else -> "通話" }
            val max = am.getStreamMaxVolume(stream)
            val before = am.getStreamVolume(stream)
            val step = (max / 15).coerceAtLeast(1)
            val want = (before + (if (louder) step else -step)).coerceIn(if (inCall) 1 else 0, max)
            try {
                am.setStreamVolume(stream, want, 0)
            } catch (_: Throwable) {
            }
            var after = am.getStreamVolume(stream)
            if (after == before && want != before) {
                // 有些手機不讓直接設通話那條，改用「調最相關的那一條」
                am.adjustVolume(if (louder) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)
                after = am.getStreamVolume(stream)
            }
            (if (louder) "大聲一點" else "小聲一點") + "，$name $before → $after（最大 $max）" +
                (if (after == before) (if (want == before) "，已經到底了" else "，系統沒讓它動") else "")
        } catch (t: Throwable) {
            "調音量失敗：" + t.javaClass.simpleName
        }
    }

    /** 口袋模式下用音量鍵往回看、往後看（一次三句）。 */
    private fun pageTranscript(earlier: Boolean) {
        val max = (transcript.shownSentences() - 1).coerceAtLeast(0)
        transcriptBack = if (earlier) (transcriptBack + 3).coerceAtMost(max) else (transcriptBack - 3).coerceAtLeast(0)
        DiagLog.add("口袋", "音量鍵翻看字幕：往回 $transcriptBack 句（最多 $max）")
        transcriptShown = ""
        showTranscript()
    }

    // ───────────── 區域記號：手機畫面上一個綠色的框，標出鏡片讀的是哪一段 ─────────────

    private var regionMark: View? = null
    private var regionMarkTop = -1
    private var regionMarkBottom = -1

    private fun showRegionMark(top: Int, bottom: Int) {
        if (pocketView != null) {
            hideRegionMark()
            return
        }
        if (regionMark != null && top == regionMarkTop && bottom == regionMarkBottom) return
        hideRegionMark()
        try {
            val view = View(this)
            val shape = GradientDrawable()
            // 只畫外框，中間透明，不擋字也不擋手指
            shape.setColor(0x00000000)
            shape.setStroke(dp(2), 0xCC00E676.toInt())
            shape.cornerRadius = dp(6).toFloat()
            view.background = shape
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                (bottom - top).coerceAtLeast(dp(8)),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.START or Gravity.TOP
            params.x = 0
            params.y = top
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            windowManager().addView(view, params)
            regionMark = view
            regionMarkTop = top
            regionMarkBottom = bottom
            startWatching()
        } catch (t: Throwable) {
            DiagLog.error("鏡像", "放不上區域記號", t)
        }
    }

    private fun hideRegionMark() {
        val view = regionMark ?: return
        regionMark = null
        try {
            windowManager().removeView(view)
        } catch (_: Throwable) {
        }
    }

    private fun snapToSentence(text: String, index: Int): Int {
        val from = (index - 12).coerceAtLeast(0)
        for (i in index downTo from + 1) {
            if (SENTENCE_BREAKS.indexOf(text[i - 1]) >= 0) return i
        }
        return index
    }

    // ───────────── 分辨是誰講的：Claude 的字靠左、使用者的字靠右 ─────────────

    private var needPrime = false
    private var pendingTurnReset = false
    private var userSkippedSinceHeartbeat = 0
    private val leftCounts = HashMap<Int, Int>()
    private var claudeLeft = -1

    /**
     * 每次都從目前畫面重新判斷 Claude 那一欄在哪：對話清單裡，重複出現的左緣當中最靠左的那一個。
     * （上一版是累計次數，結果使用者講話時一直變長的那行字被重複計算，學成了使用者那一欄。）
     */
    private fun learnClaudeLeft(texts: List<String>, tops: List<Int>, lefts: List<Int>) {
        if (!Prefs.mirrorOnlyClaude) return
        // 對話清單是由上往下排的；第一次往回跳之後的是標題列之類的東西，不算
        var end = texts.size
        for (i in 1 until texts.size) {
            if (tops[i] < tops[i - 1]) {
                end = i
                break
            }
        }
        leftCounts.clear()
        for (i in 0 until end) {
            val length = texts[i].length
            if (length < 3 || length > BLOCK_MAX_CHARS) continue
            leftCounts[lefts[i]] = (leftCounts[lefts[i]] ?: 0) + 1
        }
        var best = -1
        for ((left, count) in leftCounts) {
            if (count >= 2 && (best < 0 || left < best)) best = left
        }
        if (best >= 0 && best != claudeLeft) {
            claudeLeft = best
            DiagLog.add("鏡像", "認定 Claude 的字左緣=$claudeLeft")
        }
    }

    private fun columnOf(left: Int): Int {
        // 還沒學到位置之前，先全部當成 Claude 的話
        if (claudeLeft < 0) return COLUMN_CLAUDE
        return when {
            left > claudeLeft + COLUMN_TOLERANCE -> COLUMN_USER
            left < claudeLeft - COLUMN_TOLERANCE -> COLUMN_OTHER
            else -> COLUMN_CLAUDE
        }
    }

    // ───────────── 看過的字 ─────────────

    private val history = LinkedHashSet<String>()
    private var labelText = ""

    private fun remember(text: String) {
        history.add(text)
        if (history.size > HISTORY_MAX) {
            val it = history.iterator()
            var drop = history.size - HISTORY_MAX + 50
            while (drop > 0 && it.hasNext()) {
                it.next()
                it.remove()
                drop--
            }
        }
    }

    // ───────────── 螢幕：螢幕一關，Claude App 就不再更新畫面，也就沒字可讀 ─────────────

    private var lastFreshAt = 0L
    private var holdView: View? = null

    private val callEnd = Runnable { endCall("響了 60 秒沒有後續") }

    private fun endCall(why: String) {
        main.removeCallbacks(callEnd)
        if (!GlassesLink.callShowing()) return
        DiagLog.add("來電", "來電畫面收掉（$why）")
        GlassesLink.setCall(null)
        transcriptShown = ""
        callEndedAt = System.currentTimeMillis()
        main.postDelayed({ showTranscript() }, 1500L)
        // Claude 的通話要等 Claude App 回到最前面才會接回來（12-25 實測：一直到手動打開才恢復）。
        for (d in longArrayOf(2500L, 4500L, 7000L, 10_000L, 14_000L)) main.postDelayed({ resumeClaudeAfterCall() }, d)
        // 0.66.1（只多記，不改行為）：掛斷後 Claude 在最前面，語音卻 22 秒沒接回來，要等手機重新亮起來才恢復。
        // 現有紀錄看不出卡在哪，所以掛斷後 40 秒內每 2 秒記一次手機的狀態。
        for (i in 0..20) main.postDelayed({ afterCallSnapshot(i * 2) }, 300L + i * 2000L)
    }

    private fun afterCallSnapshot(sec: Int) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val dstate = try { dm.getDisplay(0)?.state ?: -1 } catch (_: Throwable) { -1 }
            val front = try { rootInActiveWindow?.packageName?.toString().orEmpty() } catch (_: Throwable) { "?" }
            val wins = try {
                windows.joinToString(" ") { w -> "[" + w.type + (if (w.isActive) "*" else "") + (if (w.isFocused) "f" else "") + " " + (w.root?.packageName ?: "無") + "]" }
            } catch (_: Throwable) { "?" }
            val labels = ArrayList<String>()
            fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || depth > 25 || labels.size >= 14) return
                if (n.isClickable) {
                    val l = (n.contentDescription ?: n.text)?.toString()?.trim().orEmpty()
                    if (l.isNotEmpty() && l.length <= 14) labels.add(l + (if (n.isCheckable) (if (n.isChecked) "✓" else "✗") else "") + (if (n.isEnabled) "" else "(灰)"))
                }
                for (j in 0 until n.childCount) walk(try { n.getChild(j) } catch (_: Throwable) { null }, depth + 1)
            }
            walk(findClaudeRoot(), 0)
            DiagLog.add("來電", "掛斷後 $sec 秒：螢幕亮=" + pm.isInteractive + " 顯示器狀態=" + dstate +
                " 鎖定畫面=" + km.isKeyguardLocked + " 裝置上鎖=" + km.isDeviceLocked +
                " 聲音模式=" + AudioSnap.modeName(audioMode()) + " 口袋=" + (pocketView != null) +
                " 最前面=" + front + " 視窗=" + wins + " Claude上的按鈕=" + labels.joinToString("、"))
        } catch (t: Throwable) {
            DiagLog.add("來電", "掛斷後 $sec 秒：記狀態出錯 ${t.javaClass.simpleName}")
        }
    }

    /** 電話結束後：Claude 不在最前面就叫回來；通話接回來了、麥克風還關著（而且響鈴前是開的）就幫忙按開。 */
    private fun resumeClaudeAfterCall() {
        if (GlassesLink.callShowing() || callEndedAt == 0L) return
        if (System.currentTimeMillis() - callEndedAt > CALL_END_HOLD_MS) return
        try {
            if (!claudeOnScreen()) {
                val it = packageManager.getLaunchIntentForPackage("com.anthropic.claude")
                if (it == null) { DiagLog.add("來電", "電話結束：找不到 Claude App 的啟動方式"); return }
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                startActivity(it)
                DiagLog.add("來電", "電話結束：Claude 不在最前面，叫它回來（手機鎖著的話叫不回來，要先解鎖）")
                return
            }
            if (!micOnAtRing || GlassesLink.parked) return
            // 0.66.3：原本還要求「聲音模式已經回到網路語音通話」才按，結果永遠等不到——
            // 12-25 22:33 的紀錄：掛斷後 Claude 在最前面、沒鎖、通話畫面還在，只是麥克風鈕沒勾（電話一響 Claude 自己關的），
            // 麥克風關著聲音模式就一直是「一般」，20 秒後手機螢幕逾時、上鎖，口袋模式跟著掉。所以不等聲音模式，直接按麥克風鈕。
            if (GlassesLink.micOn && audioMode() == AudioManager.MODE_IN_COMMUNICATION) { micOnAtRing = false; return }
            // setCallMute(false) 平常只肯開「我們自己關的」麥克風。這一顆是電話響的時候 Claude 自己關的，
            // 而且響鈴前確定是開著的（micOnAtRing），所以這裡當成我們的責任去開回來。
            mutedByUs = true
            val r = setCallMute(false)
            if (mutedByUs && !r.startsWith("已取消靜音")) mutedByUs = false
            DiagLog.add("來電", "電話結束：Claude 的麥克風還關著，響鈴前是開的 → $r")
            if (r.startsWith("已取消靜音")) micOnAtRing = false
        } catch (t: Throwable) {
            DiagLog.add("來電", "電話結束後接回 Claude 出錯：${t.javaClass.simpleName}")
        }
    }

    private fun phoneKey(code: Int, what: String) {
        val now = System.currentTimeMillis()
        if (now - lastPhoneKeyAt < 1500L) return
        lastPhoneKeyAt = now
        DiagLog.add("來電", "鏡腿：$what（送按鍵 $code 給手機）")
        Thread {
            val r = try {
                val p = ProcessBuilder("su", "-c", "input keyevent $code").redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText().trim().take(80)
                val ok = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
                if (!ok) { p.destroy(); "5 秒沒回應" } else "結束碼 ${p.exitValue()}" + (if (out.isEmpty()) "" else "｜$out")
            } catch (t: Throwable) { "出錯：${t.javaClass.simpleName}" }
            DiagLog.add("來電", "鏡腿：$what 送出的結果：$r")
        }.start()
    }

    /** 通訊錄裡找得到就回名字，找不到回 null。沒有聯絡人權限也回 null。名字只拿來顯示，不寫進紀錄。 */
    private fun contactName(number: String): String? {
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        return try {
            val uri = android.net.Uri.withAppendedPath(
                android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, android.net.Uri.encode(number)
            )
            contentResolver.query(uri, arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 一般電話響了／接了／掛了。只認手機本身的電話，LINE 那類的網路電話不走這裡。 */
    private val callReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != "android.intent.action.PHONE_STATE") return
            val state = intent.getStringExtra(android.telephony.TelephonyManager.EXTRA_STATE) ?: return
            if (state == android.telephony.TelephonyManager.EXTRA_STATE_RINGING) {
                if (!Prefs.mirrorTranscript || TalkState.running) return
                @Suppress("DEPRECATION")
                val number = intent.getStringExtra(android.telephony.TelephonyManager.EXTRA_INCOMING_NUMBER)?.trim().orEmpty()
                // 系統會送兩次：一次沒號碼、一次有號碼。已經有號碼的畫面不要被沒號碼的那次蓋掉。
                if (number.isEmpty() && GlassesLink.callShowing()) return
                val name = if (number.isNotEmpty()) contactName(number) else null
                val who = name ?: number.ifEmpty { "（沒有顯示號碼）" }
                DiagLog.add("來電", "電話響了，鏡片顯示來電（" + (if (name != null) "有名字" else if (number.isNotEmpty()) "只有號碼" else "沒拿到號碼") + "）")
                GlassesLink.setCall(who.take(16))
                main.removeCallbacks(callEnd)
                main.postDelayed(callEnd, 60_000L)
            } else if (state == android.telephony.TelephonyManager.EXTRA_STATE_OFFHOOK) {
                // 0.65.0：接起來不再馬上把字幕放回來（那樣講電話時我們又蓋回去）。繼續讓開，等掛斷。
                if (GlassesLink.callShowing()) { main.removeCallbacks(callEnd); DiagLog.add("來電", "電話接起來了：繼續讓開，等講完") }
            } else {
                ringSeen = false
                endCall("掛斷或沒接")
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    DiagLog.add("手機", "螢幕關閉（關閉期間讀不到 Claude 的字）")
                    exitPocket("螢幕被關掉")
                    hideBubble()
                }
                Intent.ACTION_SCREEN_ON -> {
                    // 0.92.0：試延長解鎖用。鎖著＝看得到鎖定畫面；要密碼＝真的要指紋或密碼才進得去
                    val km = try { getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager } catch (_: Throwable) { null }
                    DiagLog.add("手機", "螢幕開啟" + (if (PhoneLook.watching() && km != null) "（鎖著=${km.isKeyguardLocked} 要密碼=${km.isDeviceLocked}）" else ""))
                    PhoneLook.stateLater("螢幕亮起來")
                    onScreenBack()
                }
                Intent.ACTION_USER_PRESENT -> {
                    DiagLog.add("手機", "已解鎖")
                    onScreenBack()
                }
            }
        }
    }

    private val releaseRunnable = object : Runnable {
        override fun run() {
            if (holdView == null) return
            if (System.currentTimeMillis() - lastFreshAt >= SCREEN_HOLD_IDLE_MS) {
                releaseScreen("三分鐘沒有新的字")
            } else {
                main.postDelayed(this, 30_000L)
            }
        }
    }

    /** 放一個看不見、不擋觸控的 1 像素視窗，請系統先不要關螢幕。 */
    private fun holdScreen() {
        if (holdView != null || !Prefs.mirrorKeepScreenOn) return
        try {
            val view = View(this)
            val params = WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.TOP or Gravity.START
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(view, params)
            holdView = view
            DiagLog.add("手機", "開始讓螢幕保持開啟")
            main.removeCallbacks(releaseRunnable)
            main.postDelayed(releaseRunnable, 30_000L)
        } catch (t: Throwable) {
            DiagLog.error("手機", "無法讓螢幕保持開啟", t)
        }
    }

    private fun releaseScreen(reason: String) {
        val view = holdView ?: return
        holdView = null
        main.removeCallbacks(releaseRunnable)
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view)
        } catch (_: Throwable) {
        }
        DiagLog.add("手機", "不再讓螢幕保持開啟：$reason")
    }

    // ───────────── 口袋模式：螢幕其實開著，但全黑、最暗、擋掉觸控 ─────────────

    private var bubble: TextView? = null
    private var pocketView: TextView? = null
    private var lastHeartbeatAt = 0L
    private var newSinceHeartbeat = 0

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun windowManager(): WindowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

    /** Claude App 現在是不是真的在畫面上（不用備用讀法，避免把背景中的它算進來）。 */
    private fun claudeOnScreen(): Boolean {
        try {
            if (talkPkg(rootInActiveWindow?.packageName)) return true
        } catch (_: Throwable) {
        }
        try {
            for (window in windows) {
                if (talkPkg(window.root?.packageName)) return true
            }
        } catch (_: Throwable) {
        }
        return false
    }

    /** 每隔幾秒看一下：離開 Claude App 或太久沒有新的字，就把按鈕和黑幕收掉。 */
    private val watchRunnable = object : Runnable {
        override fun run() {
            if (bubble == null && pocketView == null && regionMark == null) return
            if (!claudeOnScreen()) {
                if (systemCoverHold()) {
                    main.postDelayed(this, WATCH_INTERVAL_MS)
                    return
                }
                hideBubble()
                exitPocket("Claude App 不在畫面上")
                return
            }
            if (pocketView != null && System.currentTimeMillis() - lastFreshAt >= POCKET_IDLE_MS) {
                exitPocket("十分鐘沒有新的字")
            }
            if (pocketView != null) Prefs.pocketAliveAt = System.currentTimeMillis()
            main.postDelayed(this, WATCH_INTERVAL_MS)
        }
    }

    private fun startWatching() {
        main.removeCallbacks(watchRunnable)
        main.postDelayed(watchRunnable, WATCH_INTERVAL_MS)
    }

    /** Claude App 在畫面上時，右側邊緣放一顆小按鈕，按下去進口袋模式。 */
    private fun showBubble() {
        if (bubble != null || pocketView != null || !Prefs.pocketButton) return
        try {
            val view = TextView(this)
            view.text = "口袋"
            view.textSize = 12f
            view.setTextColor(Color.WHITE)
            view.gravity = Gravity.CENTER
            val shape = GradientDrawable()
            shape.shape = GradientDrawable.OVAL
            shape.setColor(0x99000000.toInt())
            shape.setStroke(dp(1), 0x66FFFFFF)
            view.background = shape
            val params = WindowManager.LayoutParams(
                dp(48),
                dp(48),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            params.x = dp(6)
            val limit = screenHeight() / 2 - dp(80)
            // 預設放在螢幕偏下的地方；使用者拖過就用他拖的位置
            val saved = Prefs.bubbleOffsetY
            params.y = (if (saved == Int.MIN_VALUE) screenHeight() / 4 else saved).coerceIn(-limit, limit)
            // 按一下進口袋模式；按住上下拖可以移動位置
            var downY = 0f
            var startY = 0
            var moved = false
            view.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downY = e.rawY
                        startY = params.y
                        moved = false
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dy = (e.rawY - downY).toInt()
                        if (moved || kotlin.math.abs(dy) > dp(8)) {
                            moved = true
                            params.y = (startY + dy).coerceIn(-limit, limit)
                            try {
                                windowManager().updateViewLayout(view, params)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (moved) {
                            Prefs.bubbleOffsetY = params.y
                            DiagLog.add("口袋", "口袋按鈕移到離中間 ${params.y} 像素")
                        } else {
                            enterPocket()
                        }
                    }
                }
                true
            }
            windowManager().addView(view, params)
            bubble = view
            startWatching()
        } catch (t: Throwable) {
            DiagLog.error("口袋", "放不上口袋按鈕", t)
        }
    }

    private fun hideBubble() {
        hideRegionMark()
        val view = bubble ?: return
        bubble = null
        try {
            windowManager().removeView(view)
        } catch (_: Throwable) {
        }
    }

    private val pocketExitRunnable = Runnable { exitPocket("長按解除") }
    private var pocketHold = false       // 這一下算不算長按解除（按著不動、前一秒沒被碰過）
    private var pocketUpAt = 0L
    private var pocketDownX = 0f
    private var pocketDownY = 0f
    private var pocketTouchAt = 0L
    private fun touchInfo(e: MotionEvent, v: View): String = try {
        val w = v.width.coerceAtLeast(1); val h = v.height.coerceAtLeast(1)
        val tool = when (e.getToolType(0)) {
            MotionEvent.TOOL_TYPE_FINGER -> "手指"; MotionEvent.TOOL_TYPE_STYLUS -> "筆"
            MotionEvent.TOOL_TYPE_MOUSE -> "滑鼠"; else -> "不明(" + e.getToolType(0) + ")"
        }
        "位置 橫" + (e.x * 100 / w).toInt() + "% 直" + (e.y * 100 / h).toInt() + "%，面積 " + "%.3f".format(e.size) +
            "，力道 " + "%.2f".format(e.pressure) + "，接觸長短軸 " + e.touchMajor.toInt() + "/" + e.touchMinor.toInt() +
            "，" + tool + "，同時 " + e.pointerCount + " 點，來源裝置 " + e.deviceId + "，充電中=" + GlassesLink.phoneCharging()
    } catch (t: Throwable) { "讀不到（" + t.javaClass.simpleName + "）" }

    /**
     * 0.57.0：GlassTalk 被重啟之前如果在口袋模式（兩分鐘內還有心跳），起來後自己回口袋模式。
     * 12-24 15:43 量到：覆蓋安裝會把 App 整個重啟，口袋模式的黑幕跟著消失，手機在口袋裡螢幕就亮著露出 Claude 畫面，
     * 字幕（只在口袋模式顯示）也回不來，使用者得把手機拿出來再按一次。
     * 只在 Claude App 真的在畫面上時才回去；30 秒內等不到就放棄，記號清掉。
     */
    private var pocketResumeTries = 0
    private val pocketResumeRunnable = object : Runnable {
        override fun run() {
            if (pocketView != null) return
            if (claudeOnScreen()) {
                DiagLog.add("口袋", "被重啟前在口袋模式，自己回到口袋模式")
                enterPocket()
                return
            }
            if (++pocketResumeTries >= 30) {
                DiagLog.add("口袋", "被重啟前在口袋模式，但 30 秒內 Claude App 沒在畫面上，不自動回去")
                Prefs.pocketAliveAt = 0L
                return
            }
            main.postDelayed(this, 1000L)
        }
    }

    /** 0.77.0：說「口袋模式」。跟按右邊那顆「口袋」走同一段。 */
    private fun voicePocket() {
        if (pocketView != null) return
        if (!screenOn || !claudeOnScreen()) { DiagLog.add("口袋", "聽到了，可是 Claude 不在畫面上，不進口袋模式"); return }
        enterPocket()
    }

    private fun maybeResumePocket() {
        val at = Prefs.pocketAliveAt
        if (at <= 0L) return
        val ago = System.currentTimeMillis() - at
        if (ago < 0L || ago > 120_000L) {
            Prefs.pocketAliveAt = 0L
            return
        }
        DiagLog.add("口袋", "被重啟前在口袋模式（${ago / 1000} 秒前還開著），等 Claude App 出現就回去")
        pocketResumeTries = 0
        main.removeCallbacks(pocketResumeRunnable)
        main.postDelayed(pocketResumeRunnable, 1500L)
    }

    private fun enterPocket() {
        if (pocketView != null) return
        // 進口袋時把目前的字幕重新畫出來（就算剛才因為沒有新的字而清空了）
        transcriptShown = ""
        transcriptHidden = false
        hideBubble()
        try {
            val view = TextView(this)
            view.setBackgroundColor(Color.BLACK)
            view.text = POCKET_HINT
            view.textSize = 14f
            view.setTextColor(POCKET_DIM)
            view.gravity = Gravity.CENTER
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // 0.99.73（JJ 12-30 16:56「那你剛才幹嘛又跳回那個非口袋模式」）：16:55:34 起不到兩秒被碰了四下，位置一直換，
                        // 第四下剛好滿兩秒，就被當成長按解除。真的要解除是一根手指按著不動，所以：
                        // 剛剛才被碰過（一秒內）、按著卻滑動、兩個地方同時碰到，都不算
                        val gap = System.currentTimeMillis() - pocketUpAt
                        pocketDownX = event.rawX; pocketDownY = event.rawY
                        pocketHold = gap > 1_000L
                        view.text = if (pocketHold) "繼續按住，不要動…" else "先放開一秒，再按住不動"
                        view.setTextColor(POCKET_LIT)
                        main.removeCallbacks(pocketExitRunnable)
                        if (pocketHold) main.postDelayed(pocketExitRunnable, POCKET_EXIT_HOLD_MS)
                        // 0.66.2（只多記）：JJ 沒碰手機，口袋模式卻被「長按解除」（12-25 已經第四次）。
                        // 記下每次碰到螢幕的位置、面積、力道、是手指還是別的，才分得出是腿隔著布、充電亂感應，還是真的手指。
                        pocketTouchAt = System.currentTimeMillis()
                        DiagLog.add("口袋", "螢幕被碰到" + (if (pocketHold) "" else "（離上一下 $gap 毫秒，不算長按）") + "：" + touchInfo(event, view))
                    }
                    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN -> if (pocketHold) {
                        val far = Math.hypot((event.rawX - pocketDownX).toDouble(), (event.rawY - pocketDownY).toDouble()) > 40 * resources.displayMetrics.density
                        if (far || event.pointerCount > 1) {
                            pocketHold = false
                            main.removeCallbacks(pocketExitRunnable)
                            view.text = "手指動了，先放開一秒，再按住不動"
                            DiagLog.add("口袋", "按著的時候" + (if (event.pointerCount > 1) "有兩個地方碰到" else "滑動了") + "，不算長按（按了 ${System.currentTimeMillis() - pocketTouchAt} 毫秒）")
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        pocketUpAt = System.currentTimeMillis()
                        pocketHold = false
                        DiagLog.add("口袋", "螢幕放開（" + (if (event.actionMasked == MotionEvent.ACTION_UP) "放開" else "被系統取消") +
                            "），按了 ${System.currentTimeMillis() - pocketTouchAt} 毫秒：" + touchInfo(event, view))
                        main.removeCallbacks(pocketExitRunnable)
                        view.text = POCKET_HINT
                        view.setTextColor(POCKET_DIM)
                    }
                }
                // 所有觸控到這裡為止，不會傳到底下的 Claude App
                true
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.OPAQUE
            )
            // 亮度壓到最低。螢幕是 OLED，全黑幾乎不耗電
            params.screenBrightness = 0.01f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            windowManager().addView(view, params)
            pocketView = view
            lastFreshAt = System.currentTimeMillis()
            Prefs.pocketAliveAt = lastFreshAt
            DiagLog.add("口袋", "進入口袋模式")
            askNow()
            GlassesLink.setStatusIcons(pocket = true)
            startWatching()
        } catch (t: Throwable) {
            DiagLog.error("口袋", "無法進入口袋模式", t)
        }
    }

    private fun exitPocket(reason: String) {
        val view = pocketView ?: return
        pocketView = null
        main.removeCallbacks(pocketExitRunnable)
        GlassesLink.setStatusIcons(pocket = false)
        try {
            windowManager().removeView(view)
        } catch (_: Throwable) {
        }
        regionShift = 0
        transcriptBack = 0
        // 「服務停止」是 GlassTalk 被重啟（裝新版、重開鏡像）造成的，不是使用者要離開：記號留著，起來後自己回口袋模式。
        // 其他原因（長按解除、離開 Claude、螢幕關掉、太久沒字）都是真的離開，記號清掉。
        if (reason != "服務停止") Prefs.pocketAliveAt = 0L
        DiagLog.add("口袋", "離開口袋模式：$reason")
    }

    // ───────────── 口袋模式下用手機音量鍵翻看對話 ─────────────

    /** 區域比設定的位置多移了多少（像素）。只在口袋模式下用音量鍵移動，離開口袋模式就歸零。 */
    private var regionShift = 0

    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        if (event == null || pocketView == null || !(Prefs.mirrorRegion || Prefs.mirrorTranscript)) return false
        val code = event.keyCode
        if (code != android.view.KeyEvent.KEYCODE_VOLUME_UP && code != android.view.KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            val up = code == android.view.KeyEvent.KEYCODE_VOLUME_UP
            main.post { if (Prefs.mirrorTranscript) pageTranscript(up) else pageRegion(up) }
        }
        return true
    }

    private fun findScroller(node: AccessibilityNodeInfo?, best: Array<AccessibilityNodeInfo?>, depth: Int) {
        if (node == null || depth > (if (gptOn) 110 else 40)) return
        if (node.isScrollable && node.isVisibleToUser) {
            node.getBoundsInScreen(bounds)
            val height = bounds.height()
            val old = best[0]
            var oldHeight = -1
            if (old != null) {
                old.getBoundsInScreen(bounds)
                oldHeight = bounds.height()
            }
            if (height > oldHeight) best[0] = node
        }
        for (i in 0 until node.childCount) findScroller(node.getChild(i), best, depth + 1)
    }

    /** 往前（較早的話）或往後移一格。區域先在螢幕上移動，移到邊了才叫 Claude App 捲一頁。 */
    private fun pageRegion(earlier: Boolean) {
        val root = findClaudeRoot() ?: return
        val best = arrayOfNulls<AccessibilityNodeInfo>(1)
        findScroller(root, best, 0)
        val scroller = best[0]
        val screen = screenHeight()
        var viewTop = 0
        var viewBottom = screen
        if (scroller != null) {
            scroller.getBoundsInScreen(bounds)
            viewTop = bounds.top.coerceAtLeast(0)
            viewBottom = bounds.bottom.coerceAtMost(screen)
        }
        val base = screen * Prefs.mirrorRegionPercent / 100
        val height = screen * Prefs.mirrorRegionHeight / 100
        val top = base + regionShift
        var what: String
        if (earlier) {
            if (top - height >= viewTop) {
                regionShift -= height
                what = "區域上移"
            } else if (scroller != null && scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
                regionShift = viewBottom - height - base
                what = "Claude App 往前捲一頁"
            } else {
                what = "已經到最前面"
            }
        } else {
            if (top + 2 * height <= viewBottom) {
                regionShift += height
                what = "區域下移"
            } else if (scroller != null && scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                regionShift = viewTop - base
                what = "Claude App 往後捲一頁"
            } else {
                regionShift = 0
                what = "已經到最後面，回到原本的位置"
            }
        }
        DiagLog.add("口袋", "音量鍵翻看：$what（找到可捲動的清單=${scroller != null}）")
        lastRegionBody = "\u0000"
        scan()
        main.postDelayed({ scan() }, 500L)
    }

    /** 每半分鐘記一筆「還在正常掃描」，之後看紀錄才分得出是沒在掃，還是掃了沒有新的字。 */
    private fun heartbeat(count: Int) {
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatAt < HEARTBEAT_INTERVAL_MS) return
        lastHeartbeatAt = now
        DiagLog.add(
            "鏡像",
            "掃描正常${if (Prefs.mirrorRegion) "（區域模式 ${Prefs.mirrorRegionPercent}%）" else ""} " +
                "文字=$count 這段新增=$newSinceHeartbeat 略過使用者的話=$userSkippedSinceHeartbeat " +
                "眼鏡=${GlassesLink.linkReady} 畫面=${GlassesLink.viewReady}" +
                (if (pocketView != null) " 口袋模式" else "")
        )
        newSinceHeartbeat = 0
        userSkippedSinceHeartbeat = 0
    }

    // ───────────── 畫面結構快照（只記型別、位置、字數，不記內容） ─────────────

    private var lastSnapshotAt = 0L
    private var snippets = false
    private val bounds = Rect()

    private fun logSnapshot(shape: StringBuilder) {
        val now = System.currentTimeMillis()
        // 使用者請 Claude 認畫面的那幾分鐘，記得密一點
        val interval = if (Prefs.snippetsOn()) 4_000L else SNAPSHOT_INTERVAL_MS
        if (now - lastSnapshotAt < interval) return
        lastSnapshotAt = now
        DiagLog.add("鏡像", "畫面結構（型別@上緣,左緣-右緣:字數）$shape")
    }

    // ───────────── 分頁：長的回答一頁一頁照閱讀速度往下翻，不直接跳到最後 ─────────────

    private var pageText = ""
    private var pageStart = 0
    private var pageShownAt = 0L

    private val pageRunnable = Runnable { advancePage() }

    private val blocks = ArrayList<String>()
    private var lastAppendAt = 0L

    /** 兩段字開頭一樣，就當成同一段還在變長（或語音辨識還在修正）。 */
    private fun sameBlock(old: String, fresh: String): Boolean {
        val n = minOf(6, old.length, fresh.length)
        return n >= 2 && fresh.regionMatches(0, old, 0, n)
    }

    /**
     * 把新出現的幾段字接到鏡片要顯示的內容後面，照順序一頁一頁顯示。
     * 上一批已經整個顯示完、也停留夠久，才換成新的一批從頭開始。
     */
    private fun appendBlocks(added: List<Pair<String, Int>>) {
        val now = System.currentTimeMillis()
        if (blocks.isNotEmpty()) {
            // Claude 的一次回答，各段是隨著講話陸續出現的，前後可能隔好幾秒。
            // 所以新的段落一律接在後面照順序顯示，只有這三種情況才從頭開始：
            //   1. 中間使用者講過話了（換了一輪）
            //   2. 鏡片上的內容已經全部顯示完、也停留夠久
            //   3. 隔了很久都沒有新的字（上一輪早就結束）
            val max = Prefs.mirrorChars
            val isGrowth = added.any { (text, _) -> blocks.any { sameBlock(it, text) } }
            val onLastPage = pageStart + max >= pageText.length
            val remaining = (pageText.length - pageStart).coerceAtLeast(0)
            val shownLongEnough = pageShownAt != 0L &&
                now - pageShownAt >= maxOf(MIN_PAGE_MS, remaining * MS_PER_CHAR)
            val reason = when {
                isGrowth -> null
                pendingTurnReset -> "使用者講過話"
                onLastPage && shownLongEnough -> "上一段已顯示完"
                now - lastAppendAt > STALE_QUEUE_MS -> "隔了很久"
                else -> null
            }
            if (reason != null) {
                DiagLog.add("鏡像", "字幕從頭開始（$reason），丟掉舊的 ${blocks.size} 段")
                blocks.clear()
                pageStart = 0
                pageShownAt = 0L
            }
        }
        pendingTurnReset = false
        for ((raw, _) in added) {
            val text = TextChunker.clean(raw).trim()
            if (text.isEmpty()) continue
            var index = -1
            for (i in blocks.indices.reversed()) {
                if (sameBlock(blocks[i], text)) {
                    index = i
                    break
                }
            }
            if (index >= 0) {
                blocks[index] = text
            } else {
                blocks.add(text)
                DiagLog.add(
                    "鏡像",
                    "新訊息 長度=${text.length} 累計段數=${blocks.size} 眼鏡=${GlassesLink.linkReady} 畫面=${GlassesLink.viewReady}"
                )
            }
        }
        if (blocks.isEmpty()) return
        lastAppendAt = now
        pageText = blocks.joinToString("\n")
        if (pageStart >= pageText.length) {
            pageStart = 0
            pageShownAt = 0L
        }
        renderPage()
    }

    private fun renderPage() {
        val max = Prefs.mirrorChars
        val end = minOf(pageStart + max, pageText.length)
        val body = pageText.substring(pageStart, end)
        val pages = (pageText.length + max - 1) / max
        val base = if (labelText.isEmpty()) STATUS else "$STATUS · $labelText"
        val status = if (pages > 1) "$base ${pageStart / max + 1}/$pages" else base
        if (pageShownAt == 0L) pageShownAt = System.currentTimeMillis()
        MirrorState.lastText = body
        GlassesLink.useMirrorLayout(true)
        GlassesLink.setStatusAndBody(status, body)
        MirrorState.changed()
        main.removeCallbacks(pageRunnable)
        if (end < pageText.length) {
            // 這一頁寫滿了、後面還有：照大約每秒四到五個字的速度停留，再翻下一頁
            val dwell = maxOf(MIN_PAGE_MS, body.length * MS_PER_CHAR)
            val wait = pageShownAt + dwell - System.currentTimeMillis()
            main.postDelayed(pageRunnable, maxOf(200L, wait))
        }
    }

    private fun advancePage() {
        val max = Prefs.mirrorChars
        if (pageStart + max >= pageText.length) return
        pageStart += max
        pageShownAt = 0L
        DiagLog.add("鏡像", "翻頁 ${pageStart / max + 1}/${(pageText.length + max - 1) / max}")
        renderPage()
    }

    private fun collect(
        node: AccessibilityNodeInfo?,
        out: ArrayList<String>,
        tops: ArrayList<Int>,
        lefts: ArrayList<Int>,
        bottoms: ArrayList<Int>,
        shape: StringBuilder,
        count: IntArray
    ) {
        if (node == null || count[0] >= MAX_NODES) return
        count[0]++
        if (!node.isVisibleToUser) return
        val cls = node.className?.toString() ?: ""
        val skipOwnText = node.isEditable || cls.endsWith("Button") || cls.endsWith("EditText")
        // 通話畫面上的灰色卡片是一整顆「按鈕」，字合併在按鈕本身（或它的說明文字）裡。
        // 一般按鈕的字很短（複製、重試…），所以只收 12 個字以上的。
        val cardText = if (cls.endsWith("Button") && !node.isEditable) {
            (node.text?.toString() ?: node.contentDescription?.toString())?.trim()?.takeIf { it.length >= 12 }
        } else null
        if (!skipOwnText || cardText != null) {
            val text = cardText ?: node.text?.toString()?.trim()
            if (text != null && (cardText != null || (LensImage.name(text) == null && PhoneLook.parse(text) == null && MsgDraft.parse(text) == null)) && cardMark(node, cls, text)) {
                if (shape.length < 1500) shape.append(" 卡片指令:").append(text.length)
            } else if (text != null && cardText == null && LensImage.name(text) != null) {
                // 「鏡片圖：名字」那一行：不當字幕，記下名字，掃完去抓圖。
                scanImage = LensImage.name(text)
                if (shape.length < 1500) shape.append(" 鏡片圖")
            } else if (text != null && cardText == null && MsgDraft.parse(text) != null) {
                // 「Messenger 草稿 編號：名字｜內容」那一行：不當字幕，見 MsgDraft
                scanDraft = MsgDraft.parse(text)
                node.getBoundsInScreen(bounds)
                draftTop = bounds.top
                if (shape.length < 1500) shape.append(" 訊息草稿")
            } else if (text != null && cardText == null && PhoneLook.parse(text) != null) {
                scanPage = PhoneLook.parse(text)
                if (shape.length < 1500) shape.append(" 設定頁")
            } else if (text != null && LensCard.isMarker(text)) {
                // Claude 寫給眼鏡的那一行：不當字幕，記下來，掃完交給小幫手畫卡片。
                // 收成按鈕的舊回覆也可能以這一行開頭（只剩開頭幾十個字、不完整），那種不算。
                if (cardText == null) scanCard = text
                if (shape.length < 1500) shape.append(" 鏡片卡:").append(text.length)
            } else if (text != null && isContent(text)) {
                out.add(text)
                node.getBoundsInScreen(bounds)
                tops.add(bounds.top)
                lefts.add(bounds.left)
                rights.add(bounds.right)
                cards.add(cardText != null)
                bottoms.add(bounds.bottom)
                if (out.size <= 40) {
                    shape.append(' ').append(cls.substringAfterLast('.')).append('@')
                        .append(bounds.top).append(',').append(bounds.left).append('-').append(bounds.right)
                        .append(':').append(text.length)
                    // 使用者在設定裡同意之後，才多記每段的前幾個字
                    if (snippets) shape.append('「').append(text.take(8)).append('」')
                    // 四個字以內的多半是 App 自己的小標籤（例如排隊中、時間），不是對話內容；記下來才分得出「排在最底下、還沒送出的那句」
                    else if (text.length <= 4) shape.append('「').append(text).append('」')
                }
            }
        }
        // 沒被收進來、但帶著長說明文字的元件也記一筆位置和型別（不記內容），之後才查得出漏了什麼
        if (cardText == null && node.text == null) {
            val desc = node.contentDescription
            if (desc != null) cardMark(node, cls, desc.toString())
            if (desc != null && desc.length >= 12 && shape.length < 1500) {
                node.getBoundsInScreen(bounds)
                shape.append(" 說明[").append(cls.substringAfterLast('.')).append("]@")
                    .append(bounds.top).append(',').append(bounds.left).append('-').append(bounds.right)
                    .append(':').append(desc.length)
            }
        }
        for (i in 0 until node.childCount) {
            collect(node.getChild(i), out, tops, lefts, bottoms, shape, count)
        }
    }

    // ───────── 鏡片卡：Claude 在文字回覆裡寫給眼鏡的那一行 ─────────
    private var scanCard: String? = null
    private var lensCardRaw = ""
    private var lensCardSeenAt = 0L
    private var lensCardBad = ""

    // ───────── 鏡片圖：Claude 寫「鏡片圖：名字」，把那張圖整張畫上鏡片 ─────────
    private var scanImage: String? = null
    private var lensImageName = ""
    private var lensImageSeenAt = 0L

    private var scanDraft: MsgDraft.Job? = null
    private var draftWait = ""
    private var draftTop: Int? = null

    /** 一個編號只做一次。 */
    private fun handleDraft() {
        val j = scanDraft ?: return
        val done = Prefs.draftDone.split(",")
        if (j.id in done || MsgDraft.running) return
        // 0.91.0：口袋模式也做。蓋在上面的那層還在，布料碰不到底下的 Messenger；鏡片上看得到傳給誰、寫什麼
        if (!screenOn || !claudeOnScreen() || GlassesLink.callShowing() || PhotoAttach.running || GlassesLink.parked) {
            if (draftWait != j.id) { draftWait = j.id; DiagLog.add("Messenger", "看到一份草稿（編號 ${j.id}），現在不做：" + (if (GlassesLink.parked) "鏡片在 Rokid 那邊" else "手機在忙")) }
            return
        }
        Prefs.draftDone = (done + j.id).filter { it.isNotEmpty() }.takeLast(30).joinToString(",")
        if (MsgTalk.did(j)) { DiagLog.add("Messenger", "Claude 也寫了這一份（編號 ${j.id}），剛剛已經自己打過了，不重打"); return }
        startDraft(j)
    }
    private fun startDraft(j: MsgDraft.Job): Boolean {
        if (MsgDraft.running || !screenOn || GlassesLink.callShowing() || PhotoAttach.running || GlassesLink.parked) return false
        MsgDraft.back = { bringClaude(pocket = false) }
        MsgDraft.inPocket = { pocketView != null }
        MsgDraft.canStay = { HelperLink.canHearSend() && AwayEar.voice && !micHold }
        MsgDraft.start(this, j)
        return true
    }

    private var scanPage: PhoneLook.Page? = null
    private var pageWait = ""
    private var lastLabels = ""

    /** 口袋模式不做：那兩頁要他自己按開關，手機要在手上。離開口袋模式、那一行還在畫面上就會做。 */
    private fun handlePage() {
        val p = scanPage ?: return
        val key = "p-" + p.id
        val done = Prefs.draftDone.split(",")
        if (key in done || MsgDraft.running) return
        if (p.what == "傳訊息可以問") {
            Prefs.askOk = true
            Prefs.draftDone = (done + key).filter { it.isNotEmpty() }.takeLast(30).joinToString(",")
            DiagLog.add("訊息", "JJ 看過圖說可以了：說「傳訊息」就在鏡片上問一句")
            return
        }
        if (p.what != "檢查" && (pocketView != null || !screenOn || !claudeOnScreen() || GlassesLink.callShowing())) {
            if (pageWait != key) { pageWait = key; DiagLog.add("解鎖", "看到要打開「${p.what}」，等離開口袋模式再開") }
            return
        }
        Prefs.draftDone = (done + key).filter { it.isNotEmpty() }.takeLast(30).joinToString(",")
        PhoneLook.page(p) { settingsLabels() }
    }

    /** 手機「設定」那一頁上的字（只有我們自己叫出來的「信任代理」那一頁會用到）。 */
    private fun settingsLabels(): String {
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return "（沒有畫面）"
        if (root.packageName?.toString() !in setOf("com.android.settings", "com.google.android.gms")) return "（最前面不是設定：${root.packageName}）"
        val out = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40 || out.size >= 24) return
            val t = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) out.add(t.take(40) + (if (n.isCheckable) "[開關=" + (if (n.isChecked) "開" else "關") + "]" else ""))
            else if (n.isCheckable) out.add("[開關=" + (if (n.isChecked) "開" else "關") + "]")
            for (i in 0 until n.childCount) walk(try { n.getChild(i) } catch (_: Throwable) { null }, d + 1)
        }
        walk(root, 0)
        return out.joinToString("／")
    }

    /**
     * 0.99.2：收成卡片的回覆，開頭就是給手機的那一行。圖跟設定頁照做（一個名字、一個編號只做一次）；
     * 草稿不做——卡片上的字可能被切掉，傳出去的字一定要完整。
     */
    private fun cardMark(node: AccessibilityNodeInfo, cls: String, t: String): Boolean {
        val img = LensImage.cardName(t)
        val pg = PhoneLook.parseCard(t)
        val draft = t.startsWith("Messenger 草稿") || t.startsWith("Messenger 送出")
        if (img == null && pg == null && !draft) return false
        // JJ 自己的泡泡（靠右）講到這幾個字不算
        node.getBoundsInScreen(bounds)
        if (bounds.right > 0 && bounds.left > resources.displayMetrics.widthPixels / 5) return false
        val key = if (img != null) "i-$img" else if (pg != null) "p-${pg.id}" else "d-${t.take(22).hashCode()}"
        val seen = cardSeen.add(key)
        if (seen) DiagLog.add("卡片回覆", "Claude 把回覆收成卡片（${cls.substringAfterLast('.')}，左緣 ${bounds.left}，字 ${t.length}，說明 ${node.contentDescription?.length ?: 0}，可按=${node.isClickable}，底下 ${node.childCount} 個）：" +
            (if (img != null) "鏡片圖「$img」，後面多「${t.substringAfter(img).take(12)}」" else if (pg != null) "設定頁 ${pg.id}，後面多「${t.substringAfter(pg.what).take(12)}」" else "訊息草稿，字可能不完整，不做"))
        if (img != null) {
            val done = Prefs.draftDone.split(",")
            if (key !in done && !GlassesLink.parked) {
                Prefs.draftDone = (done + key).filter { it.isNotEmpty() }.takeLast(30).joinToString(",")
                scanImage = img
            }
        } else if (pg != null) scanPage = pg
        return true
    }
    private val cardSeen = HashSet<String>()

    private fun handleLensImage() {
        val nm = scanImage
        val now = System.currentTimeMillis()
        if (nm != null) {
            lensImageSeenAt = now
            if (nm != lensImageName) {
                lensImageName = nm
                DiagLog.add("鏡片圖", "讀到「鏡片圖：$nm」，去抓圖")
                Thread({
                    val t0 = System.currentTimeMillis()
                    val (bytes, why) = LensImage.fetch(nm)
                    val took = System.currentTimeMillis() - t0
                    main.post {
                        if (bytes == null) DiagLog.add("鏡片圖", "「$nm」抓不到（${took} 毫秒）：$why")
                        else {
                            DiagLog.add("鏡片圖", "「$nm」抓到了，${bytes.size} 位元組，花 ${took} 毫秒")
                            GlassesLink.showLensImage(nm, bytes)
                        }
                    }
                }, "lens-image").apply { isDaemon = true }.start()
            }
        } else if (lensImageName.isNotEmpty() && now - lensImageSeenAt > 20_000L) {
            // 那一行離開畫面 20 秒：忘掉名字，之後同一個名字再出現會再畫一次
            lensImageName = ""
        }
    }

    private fun handleLensCard() {
        val sc = scanCard
        val now = System.currentTimeMillis()
        if (sc != null) {
            lensCardSeenAt = now
            if (sc != lensCardRaw) {
                val wx = LensCard.parse(sc)
                if (wx != null) {
                    lensCardRaw = sc
                    DiagLog.add("卡片", "讀到鏡片卡（${sc.length} 字）：${sc.take(48)}…，交給小幫手畫")
                    GlassesLink.setLensCard(wx.toString())
                } else if (sc != lensCardBad) {
                    lensCardBad = sc
                    DiagLog.add("卡片", "讀到鏡片卡那一行，但格式看不懂（${sc.length} 字）：${sc.take(80)}")
                }
            }
        } else if (lensCardRaw.isNotEmpty() && now - lensCardSeenAt > 20_000L) {
            // 0.54.0：那一行離開畫面不再收卡片（卡片自己留滿兩分鐘，GlassesLink 管）。
            // 這裡只把「看過哪一行」忘掉，之後同樣內容的一行再出現才會當成新卡片。
            lensCardRaw = ""
        }
    }

    /** 濾掉計時器、純符號這類不是對話內容、卻會一直變動的文字。 */
    private fun isContent(text: String): Boolean {
        if (text.length < 2) return false
        return text.any { Character.isLetter(it) }
    }
}
