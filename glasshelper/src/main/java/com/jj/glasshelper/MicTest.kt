package com.jj.glasshelper

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 0.24.0 小測試：Claude 的通話正用著眼鏡麥克風的時候，小幫手自己聽不聽得到聲音。
 *
 * JJ 12-26 10:49 想到的：讓小幫手只聽一句「回到 Claude」，人在 Rokid 那邊也能用講的回來。
 * 做那個之前要先知道拿不拿得到聲音，所以這一版只量「多大聲」：
 * 聲音讀進來馬上換算成分貝數字就丟掉，不存檔、不傳出去、不認字。送給手機的只有數字。
 * 只有手機叫它測才會開麥克風，最長 60 秒，手機叫停、或跟手機斷線就馬上關掉。
 */
class MicTest(private val svc: HelperService, private val say: (String) -> Unit) {

    companion object {
        private const val RATE = 16_000
        private const val NONE = -120      // 完全沒有聲音（全部是 0）
    }

    @Volatile private var gen = 0
    @Volatile private var live = false

    fun start(seconds: Int) {
        if (svc.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            say("MIC ERR no RECORD_AUDIO permission")
            return
        }
        val my = ++gen
        Thread { run(my, seconds.coerceIn(3, 60)) }.apply { isDaemon = true; name = "mic-test" }.start()
    }

    fun stop() {
        gen++
    }

    private fun db(v: Double) = if (v < 0.5) NONE else max(NONE, (20 * log10(v / 32768.0)).toInt())

    private fun run(my: Int, seconds: Int) {
        // 上一次還沒收完就等它（最多 2 秒），不要兩個同時開
        val w0 = SystemClock.elapsedRealtime()
        while (live && SystemClock.elapsedRealtime() - w0 < 2000L) Thread.sleep(50)
        if (live || my != gen) return
        live = true
        val am = svc.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var total = 0
        var best = NONE
        var used = "none"
        try {
            val fgs = MicService.up(svc)
            say("MIC begin mode=${am.mode} fgs=$fgs others=${try { am.activeRecordingConfigurations.size } catch (_: Throwable) { -1 }}")
            val srcs = listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VR",
                MediaRecorder.AudioSource.MIC to "MIC",
                MediaRecorder.AudioSource.CAMCORDER to "CAM"
            )
            val until = SystemClock.elapsedRealtime() + seconds * 1000L
            for ((src, name) in srcs) {
                if (my != gen || SystemClock.elapsedRealtime() >= until) break
                val r = open(src, name) ?: continue
                try {
                    val (secs, peak, ok) = listen(r, name, my, until)
                    total += secs
                    if (peak > best) { best = peak; used = name }
                    if (ok) break          // 這個來源有聲音，就一直用它，不用再換
                } finally {
                    try { r.stop() } catch (_: Throwable) {}
                    r.release()
                }
            }
        } catch (t: Throwable) {
            say("MIC ERR ${t.javaClass.simpleName} ${(t.message ?: "").take(80)}")
        } finally {
            MicService.down(svc)
            live = false
            say("MIC end secs=$total best=$used peak=$best mode=${am.mode} stopped=${my != gen}")
        }
    }

    private fun open(src: Int, name: String): AudioRecord? {
        return try {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            @Suppress("MissingPermission")
            val r = AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, RATE))
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); say("MIC ERR $name not initialized"); return null }
            r.startRecording()
            if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) { r.release(); say("MIC ERR $name did not start"); return null }
            r
        } catch (t: Throwable) {
            say("MIC ERR $name ${t.javaClass.simpleName} ${(t.message ?: "").take(60)}")
            null
        }
    }

    /** 回傳：聽了幾秒、最大聲多少分貝、這個來源有沒有聲音。 */
    private fun listen(r: AudioRecord, name: String, my: Int, until: Long): Triple<Int, Int, Boolean> {
        val buf = ShortArray(RATE / 10)
        val avg = ArrayList<Int>()
        val top = ArrayList<Int>()
        var sum = 0.0
        var peak = 0
        var n = 0
        var secs = 0
        var best = NONE
        var zeros = 0
        var lastData = SystemClock.elapsedRealtime()
        fun report() {
            if (avg.isEmpty()) return
            val cfg = try { r.activeRecordingConfiguration } catch (_: Throwable) { null }
            say("MIC lvl src=$name silenced=${cfg?.isClientSilenced} dev=${r.routedDevice?.type ?: -1} avg=${avg.joinToString(",")} peak=${top.joinToString(",")}")
            avg.clear(); top.clear()
        }
        while (my == gen && SystemClock.elapsedRealtime() < until) {
            val k = r.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
            val now = SystemClock.elapsedRealtime()
            if (k < 0) { report(); say("MIC ERR $name read $k"); return Triple(secs, best, false) }
            if (k == 0) {
                if (now - lastData > 3000L) { report(); say("MIC stall $name (3s without data)"); return Triple(secs, best, false) }
                Thread.sleep(30)
                continue
            }
            lastData = now
            for (i in 0 until k) {
                val v = buf[i].toInt()
                sum += (v * v).toDouble()
                if (abs(v) > peak) peak = abs(v)
            }
            n += k
            if (n >= RATE) {
                val p = db(peak.toDouble())
                avg.add(db(sqrt(sum / n)))
                top.add(p)
                if (p > best) best = p
                zeros = if (peak <= 1) zeros + 1 else 0
                secs++
                sum = 0.0; peak = 0; n = 0
                if (avg.size >= 5) report()
                if (zeros >= 4 && best == NONE) { report(); say("MIC zero $name (4s of pure silence)"); return Triple(secs, best, false) }
            }
        }
        report()
        return Triple(secs, best, best > NONE)
    }
}

/** 收音的那段時間要以「前景服務（麥克風）」的身分跑，鏡片暗掉的時候眼鏡才不會把麥克風收走。只在測試那幾十秒開著。 */
class MicService : Service() {

    companion object {
        @Volatile private var state = "?"

        /** 回傳 ok 或為什麼開不起來。開不起來也照樣試著收音，靠無障礙服務的身分。 */
        fun up(c: Context): String {
            state = "?"
            try { c.startForegroundService(Intent(c, MicService::class.java)) } catch (t: Throwable) { return t.javaClass.simpleName }
            for (i in 0 until 20) { if (state != "?") break; Thread.sleep(50) }
            return state
        }

        fun down(c: Context) {
            try { c.stopService(Intent(c, MicService::class.java)) } catch (_: Throwable) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        state = try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel("mic", "麥克風測試", NotificationManager.IMPORTANCE_MIN))
            val note = Notification.Builder(this, "mic")
                .setContentTitle("設定小幫手：測試聽不聽得到聲音")
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .build()
            startForeground(9, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            "ok"
        } catch (t: Throwable) {
            stopSelf()
            t.javaClass.simpleName
        }
        return START_NOT_STICKY
    }
}
