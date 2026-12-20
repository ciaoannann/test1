package com.jj.glasstalk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * 對話引擎（前景服務，手機放口袋、螢幕關掉也會繼續）。
 *
 * 一輪對話：聽你說話（語音辨識）→ 送給 Claude → 回答一句一句唸出來，
 * 同時把正在唸的那一句顯示在鏡片上 → 唸完再繼續聽。
 */
class TalkService : Service(), RecognitionListener, TextToSpeech.OnInitListener {

    companion object {
        private const val TAG = "TalkService"
        const val ACTION_START = "com.jj.glasstalk.START"
        const val ACTION_STOP = "com.jj.glasstalk.STOP"
        const val ACTION_SKIP = "com.jj.glasstalk.SKIP"
        const val ACTION_NEW = "com.jj.glasstalk.NEW"
        const val ACTION_TEXT = "com.jj.glasstalk.TEXT"
        const val EXTRA_TEXT = "text"

        private const val CHANNEL_ID = "talk"
        private const val NOTIF_ID = 1
        private const val MAX_HISTORY = 24

        fun intent(context: Context, action: String): Intent =
            Intent(context, TalkService::class.java).setAction(action)
    }

    private enum class State { IDLE, LISTENING, THINKING, SPEAKING }

    private val main = Handler(Looper.getMainLooper())
    private var state = State.IDLE
    private var started = false

    private lateinit var audio: AudioManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var usingBluetoothMic = false

    private val history = ArrayList<Pair<String, String>>()
    private var client: ClaudeClient? = null

    // 每一輪對話一個編號，舊一輪晚到的回呼一律忽略
    private var turn = 0
    private val pending = StringBuilder()
    private val utterances = HashMap<String, String>()
    private var queued = 0
    private var finished = 0
    private var streamDone = true
    private var errorStreak = 0
    private var pendingText: String? = null

    private val listenRunnable = Runnable { startListening() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything("已停止")
                return START_NOT_STICKY
            }
            ACTION_SKIP -> if (started) skipSpeaking() else stopSelf()
            ACTION_NEW -> {
                history.clear()
                TalkState.clear()
                if (started) {
                    skipSpeaking()
                    GlassesLink.setBody("新的對話，請說話")
                } else {
                    stopSelf()
                }
            }
            ACTION_TEXT -> {
                val text = intent?.getStringExtra(EXTRA_TEXT)?.trim().orEmpty()
                if (!begin()) return START_NOT_STICKY
                if (text.isNotEmpty()) {
                    if (ttsReady) handleUserText(text) else pendingText = text
                }
            }
            else -> begin()
        }
        return START_NOT_STICKY
    }

    /** 啟動前景服務與語音元件。回傳 false 代表無法啟動。 */
    private fun begin(): Boolean {
        if (started) return true
        try {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed", t)
            DiagLog.error("對話", "啟動前景服務失敗", t)
            TalkState.setStatusText("無法啟動：請先允許麥克風權限")
            stopSelf()
            return false
        }
        if (Prefs.apiKey.isBlank()) {
            TalkState.setStatusText("請先到「設定」輸入 Claude API 金鑰")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return false
        }
        started = true
        TalkState.running = true
        errorStreak = 0
        client = ClaudeClient(Prefs.apiKey, Prefs.model)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "glasstalk:talk").apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L)
        }

        routeAudio()
        TalkState.setStatusText("準備中…")
        GlassesLink.useMirrorLayout(false)
        GlassesLink.setStatusAndBody("準備中…", Prefs.mode.label)
        tts = TextToSpeech(this, this)
        return true
    }

    // ───────────────────────── 聲音路徑 ─────────────────────────

    /** 選「眼鏡麥克風」時，把通話音訊路徑切到藍牙（眼鏡），讓收音和播放都走眼鏡。 */
    private fun routeAudio() {
        usingBluetoothMic = false
        if (Prefs.micSource != Prefs.MIC_BLUETOOTH) return
        try {
            val device = audio.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (device == null) {
                Log.w(TAG, "no bluetooth headset device, fall back to phone mic")
                return
            }
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            usingBluetoothMic = audio.setCommunicationDevice(device)
            if (!usingBluetoothMic) audio.mode = AudioManager.MODE_NORMAL
        } catch (t: Throwable) {
            Log.e(TAG, "routeAudio failed", t)
            DiagLog.error("對話", "切換收音裝置失敗", t)
            try {
                audio.mode = AudioManager.MODE_NORMAL
            } catch (_: Throwable) {
            }
        }
    }

    private fun unrouteAudio() {
        try {
            audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {
        }
        usingBluetoothMic = false
    }

    // ───────────────────────── 朗讀（TTS） ─────────────────────────

    override fun onInit(status: Int) {
        main.post {
            if (!started) return@post
            val t = tts
            if (status != TextToSpeech.SUCCESS || t == null) {
                TalkState.setStatusText("這支手機的文字轉語音無法使用，回答只會顯示文字")
                ttsReady = false
            } else {
                ttsReady = true
                t.setSpeechRate(Prefs.speechRate)
                val usage = if (usingBluetoothMic) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_MEDIA
                }
                t.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        main.post { onUtteranceStart(utteranceId) }
                    }

                    override fun onDone(utteranceId: String?) {
                        main.post { onUtteranceEnd(utteranceId) }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        main.post { onUtteranceEnd(utteranceId) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        main.post { onUtteranceEnd(utteranceId) }
                    }
                })
            }
            val waiting = pendingText
            pendingText = null
            if (waiting != null) {
                handleUserText(waiting)
            } else {
                resumeListening(300L)
            }
        }
    }

    private fun speakChunk(text: String) {
        val id = "t$turn-$queued"
        queued++
        utterances[id] = text
        val t = tts
        if (!ttsReady || t == null) {
            // 沒有語音時，直接顯示文字，停留一下再換下一段
            val myTurn = turn
            main.postDelayed({
                if (myTurn == turn) {
                    onUtteranceStart(id)
                    main.postDelayed({ onUtteranceEnd(id) }, 1200L + text.length * 120L)
                }
            }, (queued - 1) * 100L)
            return
        }
        val locale = TextChunker.localeFor(text, Locale.TAIWAN)
        try {
            val r = t.setLanguage(locale)
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                t.setLanguage(Locale.TAIWAN)
            }
        } catch (_: Throwable) {
        }
        val result = t.speak(text, TextToSpeech.QUEUE_ADD, null, id)
        if (result != TextToSpeech.SUCCESS) {
            main.post { onUtteranceEnd(id) }
        }
    }

    private fun onUtteranceStart(id: String?) {
        if (id == null || !id.startsWith("t$turn-")) return
        val text = utterances[id] ?: return
        state = State.SPEAKING
        TalkState.setStatusText("回答中")
        GlassesLink.setStatusAndBody("▶ 回答中", text)
    }

    private fun onUtteranceEnd(id: String?) {
        if (id == null || !id.startsWith("t$turn-")) return
        if (utterances.remove(id) == null) return
        finished++
        maybeFinishTurn()
    }

    private fun maybeFinishTurn() {
        if (!started) return
        if (streamDone && finished >= queued && (state == State.SPEAKING || state == State.THINKING)) {
            resumeListening(250L)
        }
    }

    /** 中斷目前的回答，馬上回到聆聽。 */
    private fun skipSpeaking() {
        turn++
        client?.cancel()
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
        utterances.clear()
        pending.setLength(0)
        streamDone = true
        queued = 0
        finished = 0
        resumeListening(200L)
    }

    // ───────────────────────── 聆聽（語音辨識） ─────────────────────────

    private fun resumeListening(delayMs: Long) {
        if (!started) return
        state = State.IDLE
        main.removeCallbacks(listenRunnable)
        main.postDelayed(listenRunnable, delayMs)
    }

    private fun startListening() {
        if (!started || state == State.THINKING || state == State.SPEAKING) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            TalkState.setStatusText("這支手機沒有語音辨識服務（請安裝或啟用 Google 語音服務），可先用打字")
            GlassesLink.setStatus("無法語音辨識")
            return
        }
        try {
            var r = recognizer
            if (r == null) {
                r = SpeechRecognizer.createSpeechRecognizer(this)
                r.setRecognitionListener(this)
                recognizer = r
            }
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.speechLang)
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            r.startListening(i)
            state = State.LISTENING
            TalkState.setStatusText("聆聽中，請說話")
            GlassesLink.setStatus("● 聆聽中")
        } catch (t: Throwable) {
            Log.e(TAG, "startListening failed", t)
            DiagLog.error("對話", "啟動語音辨識失敗", t)
            resetRecognizer()
            resumeListening(1500L)
        }
    }

    private fun resetRecognizer() {
        try {
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        recognizer = null
    }

    override fun onReadyForSpeech(params: Bundle?) {
    }

    override fun onBeginningOfSpeech() {
    }

    override fun onRmsChanged(rmsdB: Float) {
    }

    override fun onBufferReceived(buffer: ByteArray?) {
    }

    override fun onEndOfSpeech() {
    }

    override fun onEvent(eventType: Int, params: Bundle?) {
    }

    override fun onPartialResults(partialResults: Bundle?) {
        if (state != State.LISTENING) return
        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim().orEmpty()
        if (text.isNotEmpty()) GlassesLink.setBody("你：$text")
    }

    override fun onResults(results: Bundle?) {
        if (!started || state != State.LISTENING) return
        errorStreak = 0
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim().orEmpty()
        if (text.isEmpty()) {
            resumeListening(200L)
        } else {
            handleUserText(text)
        }
    }

    override fun onError(error: Int) {
        if (!started || state != State.LISTENING) return
        Log.d(TAG, "recognizer error $error")
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                // 只是沒聽到人說話，安靜地重新聽
                resumeListening(300L)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                stopEverything("沒有麥克風權限，請到系統設定允許")
            }
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                TalkState.setStatusText("語音辨識連線有問題，重試中…")
                GlassesLink.setStatus("語音辨識連線問題")
                resumeListening(2000L)
            }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                TalkState.setStatusText("語音辨識不支援目前選的語言，請到「設定」更換，或在手機下載該語言的語音套件")
                GlassesLink.setStatus("語音辨識語言不支援")
                resumeListening(5000L)
            }
            else -> {
                errorStreak++
                if (errorStreak >= 3) {
                    resetRecognizer()
                    errorStreak = 0
                }
                resumeListening(800L)
            }
        }
    }

    // ───────────────────────── 一輪對話 ─────────────────────────

    private fun handleUserText(raw: String) {
        if (!started) return
        val text = raw.trim()
        if (text.isEmpty()) {
            resumeListening(200L)
            return
        }
        main.removeCallbacks(listenRunnable)
        try {
            recognizer?.cancel()
        } catch (_: Throwable) {
        }
        if (handleVoiceCommand(text)) return

        // 上一輪還沒結束就先中斷
        turn++
        client?.cancel()
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
        utterances.clear()
        pending.setLength(0)
        queued = 0
        finished = 0
        streamDone = false
        state = State.THINKING

        TalkState.addLine("你", text)
        TalkState.setStatusText("思考中…")
        GlassesLink.setStatusAndBody("… 思考中", "你：$text")

        history.add(Pair("user", text))
        while (history.size > MAX_HISTORY) history.removeAt(0)
        // 對話必須從使用者那一句開始
        while (history.isNotEmpty() && history[0].first != "user") history.removeAt(0)

        val myTurn = turn
        val snapshot = ArrayList(history)
        val system = Prefs.systemPrompt()
        val c = client ?: return
        Thread {
            try {
                val full = c.stream(system, snapshot) { delta ->
                    main.post { if (myTurn == turn) onDelta(delta) }
                }
                main.post { if (myTurn == turn) onStreamFinished(full) }
            } catch (t: Throwable) {
                Log.e(TAG, "stream failed", t)
                DiagLog.error("對話", "Claude 回應失敗", t)
                val msg = t.message ?: t.javaClass.simpleName
                main.post { if (myTurn == turn) onStreamFailed(msg) }
            }
        }.start()
    }

    private fun onDelta(delta: String) {
        pending.append(TextChunker.clean(delta))
        flushSentences(false)
    }

    private fun flushSentences(all: Boolean) {
        val max = Prefs.lensChars
        for (sentence in TextChunker.takeSentences(pending, all)) {
            for (chunk in TextChunker.splitForLens(sentence, max)) {
                speakChunk(chunk)
            }
        }
    }

    private fun onStreamFinished(full: String) {
        flushSentences(true)
        streamDone = true
        val answer = TextChunker.clean(full).trim()
        if (answer.isNotEmpty()) {
            history.add(Pair("assistant", answer))
            TalkState.addLine("Claude", answer)
        } else if (history.isNotEmpty() && history.last().first == "user") {
            history.removeAt(history.size - 1)
        }
        maybeFinishTurn()
    }

    private fun onStreamFailed(message: String) {
        streamDone = true
        pending.setLength(0)
        if (history.isNotEmpty() && history.last().first == "user") {
            history.removeAt(history.size - 1)
        }
        TalkState.addLine("錯誤", message)
        TalkState.setStatusText("出錯了：$message")
        // 鏡片顯示並唸出簡短的原因（括號裡的技術細節只留在手機上）
        state = State.SPEAKING
        speakChunk("出錯了，" + message.substringBefore("（"))
    }

    /** 不用碰手機也能下的口令。回傳 true 代表這句話是口令，已處理。 */
    private fun handleVoiceCommand(text: String): Boolean {
        val t = text.replace(" ", "").replace("。", "").replace("，", "")
        if (t.length > 12) return false
        if (t.contains("停止對話") || t.contains("結束對話") || t.contains("停止对话") || t.contains("结束对话")) {
            stopEverything("已停止")
            return true
        }
        val newMode = when {
            t.contains("韓文模式") || t.contains("韩文模式") || t.contains("韓語模式") || t.contains("韩语模式") -> Mode.KOREAN
            t.contains("日文模式") || t.contains("日語模式") || t.contains("日语模式") -> Mode.JAPANESE
            t.contains("英文模式") || t.contains("英語模式") || t.contains("英语模式") -> Mode.ENGLISH
            t.contains("一般模式") || t.contains("中文模式") -> Mode.NORMAL
            else -> null
        }
        if (newMode != null) {
            Prefs.mode = newMode
            history.clear()
            TalkState.addLine("模式", newMode.label)
            announce("已切換到" + (newMode.langName?.let { "${it}練習" } ?: "一般對話"))
            return true
        }
        if (t.contains("新對話") || t.contains("新对话") || t.contains("重新開始") || t.contains("重新开始")) {
            history.clear()
            TalkState.clear()
            announce("好，新的對話")
            return true
        }
        return false
    }

    /** 唸一句系統提示（不經過 Claude），唸完回到聆聽。 */
    private fun announce(text: String) {
        turn++
        client?.cancel()
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
        utterances.clear()
        pending.setLength(0)
        queued = 0
        finished = 0
        streamDone = true
        state = State.SPEAKING
        speakChunk(text)
    }

    // ───────────────────────── 結束 ─────────────────────────

    private fun stopEverything(message: String) {
        val wasStarted = started
        started = false
        turn++
        main.removeCallbacksAndMessages(null)
        client?.cancel()
        client = null
        resetRecognizer()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
        ttsReady = false
        unrouteAudio()
        try {
            wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
        state = State.IDLE
        TalkState.running = false
        TalkState.setStatusText(message)
        if (wasStarted) GlassesLink.setStatusAndBody("GlassTalk", "對話已停止")
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        if (started) stopEverything("已停止")
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "對話進行中", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, intent(this, ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val skip = PendingIntent.getService(
            this, 2, intent(this, ACTION_SKIP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_talk)
            .setContentTitle("GlassTalk 對話進行中")
            .setContentText("說「停止對話」或按這裡的停止來結束")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .addAction(Notification.Action.Builder(null, "跳過回答", skip).build())
            .build()
    }
}
