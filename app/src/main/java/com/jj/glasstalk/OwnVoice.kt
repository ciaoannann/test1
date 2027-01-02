package com.jj.glasstalk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import com.rokid.sprite.aiapp.externalapp.IAudioStreamCallback
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 0.99.81 測試：Rokid 官方那條「主要只收戴眼鏡的人」的聲音，Claude 語音開著的時候收不收得到（JJ 01-02 08:00「先試試看吧。Claude 的語音開著會不會收到？」）。
 * 按一次，鏡片一步一步提示：先安靜、數數字、安靜聽手機放的聲音（當成旁邊的人）、安靜聽眼鏡放的聲音（跟 Claude 講話走同一條路）、再數一次，
 * 最後請 Claude 講一段，真的聽它講（0.99.82，JJ 01-02 08:22「能不能再多一個測試是，測你放出來的聲音？」）。
 * 只量大小聲寫進紀錄，聲音不存、不送出去。做完一定會關掉；中途出錯、離開都會關。
 * 這條聲音走藍牙，不用眼鏡的 WiFi。
 */
object OwnVoice {
    private val main = Handler(Looper.getMainLooper())
    @Volatile var running = false
        private set
    /** 手機上那顆鈕要顯示的字；沒在跑就是 null。 */
    @Volatile var now: String? = null
        private set

    private class Step(val name: String, val body: String, val sub: String, val ms: Long)
    private val STEPS = listOf(
        Step("安靜", "先不要講話", "手機拿遠一點", 5_000L),
        Step("自己講", "從一數到十", "照平常的聲音", 9_000L),
        Step("停一下", "停，不要講話", "等一下手機會出聲", 2_500L),
        Step("旁邊的人", "不要講話，聽就好", "手機在放聲音", 9_000L),
        Step("換眼鏡放", "不要講話", "換眼鏡放聲音", 2_000L),
        Step("眼鏡放的", "不要講話，聽就好", "眼鏡在放聲音", 9_000L),
        Step("自己再講", "再數一次", "從一數到十", 8_000L),
        Step("請它講", "說：講一段話", "跟 Claude 說", 5_000L),
        Step("Claude 講", "不要講話，聽就好", "聽 Claude 講", 14_000L),
    )

    private const val SLOT = 100L
    private var t0 = 0L
    private val lock = Any()
    private var sq = DoubleArray(0); private var cnt = IntArray(0)
    private var packets = 0; private var bytes = 0L; private var firstAt = 0L; private var lastAt = 0L; private var gap = 0L
    private var shape = ""; private var errors = ""; private var states = ""

    private val cb = object : IAudioStreamCallback.Stub() {
        override fun onAudioReceived(data: ByteArray?, a: Int, b: Int) {
            val d = data ?: return
            val t = System.currentTimeMillis()
            synchronized(lock) {
                if (!running) return
                packets++; bytes += d.size
                if (firstAt == 0L) firstAt = t else gap = maxOf(gap, t - lastAt)
                lastAt = t
                if (shape.isEmpty()) shape = "${d.size} 位元組、$a、$b"
                // 別的專案看到的後面兩個數字是「從哪裡開始、多長」，對得上就照它，對不上就整包
                val from = if (a in 0 until d.size && b in 2..(d.size - a)) a else 0
                val to = if (a in 0 until d.size && b in 2..(d.size - a)) a + b else d.size
                val i = ((t - t0) / SLOT).toInt()
                if (i !in sq.indices) return
                var p = from
                while (p + 1 < to) {
                    val v = ((d[p + 1].toInt() shl 8) or (d[p].toInt() and 0xff)).toDouble()
                    sq[i] += v * v; cnt[i]++; p += 2
                }
            }
        }
        override fun onAudioError(code: Int, msg: String?) { synchronized(lock) { if (errors.length < 200) errors += "（$code ${msg.orEmpty()}）" } }
        override fun onAudioStreamStateChanged(on: Boolean) { synchronized(lock) { if (states.length < 120) states += (if (on) "開" else "關") + "@${System.currentTimeMillis() - t0} " } }
    }

    private fun log(s: String) = DiagLog.add("本人聲音", s)
    private fun db(i: Int): Double = if (cnt[i] == 0) -120.0 else 20 * log10((sqrt(sq[i] / cnt[i]) / 32768.0).coerceAtLeast(1e-6))

    /** 沒辦法開始就回原因。 */
    fun start(ctx: Context): String? {
        if (running) return "已經在測了"
        val app = ctx.applicationContext
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_RINGTONE) return "正在講電話或響鈴"
        if (!GlassesLink.linkReady) return "眼鏡沒有連上"
        val total = STEPS.sumOf { it.ms }
        synchronized(lock) {
            sq = DoubleArray((total / SLOT).toInt() + 20); cnt = IntArray(sq.size)
            packets = 0; bytes = 0L; firstAt = 0L; lastAt = 0L; gap = 0L; shape = ""; errors = ""; states = ""
            t0 = System.currentTimeMillis(); running = true
        }
        log("開始。Claude 語音=" + (if (AwayEar.voice) "開著" else "沒開") + "，" + AudioSnap.modeName(am.mode) + "，眼鏡電量=" + (try { GlassesBattery.state()?.num } catch (_: Throwable) { null } ?: "不知道") + "；" + AudioSnap.micLine(am))
        Thread {
            val r = GlassesLink.ownAudio(cb, true)
            log("開那條聲音：$r（${System.currentTimeMillis() - t0} 毫秒）")
        }.start()
        step(app, am, 0)
        return null
    }

    private fun step(app: Context, am: AudioManager, i: Int) {
        if (!running) return
        if (i >= STEPS.size) { finish(am, null); return }
        val s = STEPS[i]
        now = "${i + 1}／${STEPS.size}　${s.body}"
        GlassesLink.showNotice(GlassesLink.Notice("測試 ${i + 1}／${STEPS.size}", s.body, s.sub), s.ms + 400L)
        if (s.name == "旁邊的人") play(app, am, false) else if (s.name == "眼鏡放的") play(app, am, true)
        main.postDelayed({
            if (!running) return@postDelayed
            if (i == 1) log("中間看一次：" + AudioSnap.modeName(am.mode) + "；" + AudioSnap.micLine(am))
            // 第一步結束還沒收到半包，也照樣把第二步走完（有的要講話才會送），再沒有就停
            if (i == 1 && synchronized(lock) { packets } == 0) { finish(am, "一包都沒有收到"); return@postDelayed }
            step(app, am, i + 1)
        }, s.ms)
    }

    private var player: MediaPlayer? = null
    /** 手機喇叭（當成旁邊的人），或眼鏡（語音開著走通話那條，沒開走聽音樂那條，都跟 Claude 一樣）。 */
    private fun play(app: Context, am: AudioManager, glasses: Boolean) {
        try {
            stopPlay()
            val use = if (!glasses) AudioAttributes.USAGE_ALARM else if (am.mode == AudioManager.MODE_IN_COMMUNICATION) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
            val attr = AudioAttributes.Builder().setUsage(use).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            val p = MediaPlayer.create(app, R.raw.someone, attr, am.generateAudioSessionId()) ?: run { log("那段聲音放不出來"); return }
            if (!glasses) am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { p.setPreferredDevice(it) }
            player = p
            p.setOnCompletionListener { stopPlay() }
            p.start()
            main.postDelayed({ try { log((if (glasses) "眼鏡" else "手機") + "放聲音：出口=" + AudioSnap.deviceName(player?.routedDevice) + "，音量 鬧鐘 " + am.getStreamVolume(AudioManager.STREAM_ALARM) + "／" + am.getStreamMaxVolume(AudioManager.STREAM_ALARM) + " 藍牙通話 " + am.getStreamVolume(6) + "／" + am.getStreamMaxVolume(6) + " 媒體 " + am.getStreamVolume(AudioManager.STREAM_MUSIC)) } catch (_: Throwable) {} }, 700L)
        } catch (t: Throwable) { DiagLog.error("本人聲音", "放聲音出錯", t) }
    }
    private fun stopPlay() { try { player?.release() } catch (_: Throwable) {}; player = null }

    private fun finish(am: AudioManager, why: String?) {
        if (!running) return
        val end = System.currentTimeMillis()
        synchronized(lock) { running = false }
        now = null
        stopPlay()
        Thread { log("關那條聲音：" + GlassesLink.ownAudio(cb, false)) }.start()
        try { report(end, why) } catch (t: Throwable) { DiagLog.error("本人聲音", "整理結果出錯", t) }
        GlassesLink.showNotice(GlassesLink.Notice("測試", "測完了", "結果給 Claude 看"), 4_000L)
        main.postDelayed({ log("關掉以後：" + AudioSnap.modeName(am.mode) + "；" + AudioSnap.micLine(am)) }, 2_500L)
    }

    private fun report(end: Long, why: String?) {
        val secs = (lastAt - firstAt).coerceAtLeast(1L) / 1000.0
        log((if (why != null) "提早停：$why。" else "") + "收到 $packets 包、$bytes 位元組，第一包在 ${if (firstAt == 0L) "沒有" else "${firstAt - t0} 毫秒"}，每秒 ${if (packets > 1) (bytes / secs).toInt() else 0} 位元組，最長斷 $gap 毫秒；第一包＝$shape；狀態=$states；錯誤=${errors.ifEmpty { "沒有" }}")
        var at = 0L
        for (s in STEPS) {
            val from = ((at + 500L) / SLOT).toInt(); val to = ((at + s.ms) / SLOT).toInt()      // 每一步前半秒是他看字的時間，不算
            at += s.ms
            if (t0 + at > end + 500L) break
            val v = (from until to).filter { it in cnt.indices && cnt[it] > 0 }.map { db(it) }.sorted()
            if (v.isEmpty()) { log("${s.name}：沒有聲音進來"); continue }
            fun q(f: Double) = v[((v.size - 1) * f).toInt()].toInt()
            log("${s.name}：中間 ${q(0.5)}、大聲的 ${q(0.9)}、最大 ${v.last().toInt()}、最小 ${v.first().toInt()}；比 -40 大聲的有 ${v.count { it > -40 }}／${v.size} 格")
        }
        // 每半秒最大聲的那一格，從頭到尾
        val line = (0 until ((end - t0) / 500L).toInt()).joinToString(" ") { h -> ((h * 5) until (h * 5 + 5)).filter { it in cnt.indices }.maxOfOrNull { db(it) }?.toInt()?.toString() ?: "-" }
        log("每半秒：$line")
    }
}
