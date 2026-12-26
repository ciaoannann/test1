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
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.IBinder
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 0.25.0 小幫手自己聽一句話：「回 Claude」（JJ 12-26 10:49 想到的）。
 *
 * - 只有人退到 Rokid 那邊、手機說「開始聽」（EAR ON）才聽；一回來（EAR OFF）、跟手機斷線、或聽滿一小時，就關掉麥克風。
 * - 聲音只在眼鏡的記憶體裡過一下就丟掉，不存檔、不送出去。送給手機的只有「聽到了」，跟次數、電量這些數字；
 *   開頭像「回…」但沒認到的短句，會把聽到的音（拼音）送去寫紀錄，拿來調準。
 * - 省電：先看有沒有聲音，有聲音才切成一句一句，而且只有短的（0.4 到 3.5 秒）才拿去認。長篇講話、講電話不會拿去認。
 * - 辨識用 sherpa-onnx（Apache 2.0）的小模型，放在小幫手裡面，不用網路。
 */
class Ear(private val svc: HelperService, private val say: (String) -> Unit) {

    companion object {
        private const val RATE = 16_000
        private const val FRAME = RATE / 10          // 一次看 0.1 秒
        private const val PRE = 4                    // 開口前多留 0.4 秒，第一個字才不會被切掉
        private const val QUIET = 6                  // 停 0.6 秒算講完
        private const val MIN_LOUD = 3
        private const val MAX_FRAMES = 45
        private const val LIMIT_MS = 3_600_000L
        private const val STAT_MS = 300_000L
        private const val DIR = "kws"
    }

    @Volatile private var gen = 0
    @Volatile private var live = false

    fun start() {
        if (svc.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { say("EAR ERR no RECORD_AUDIO permission"); return }
        val my = ++gen
        Thread { run(my) }.apply { isDaemon = true; name = "ear" }.start()
    }

    fun stop() { gen++ }

    private fun batt() = try { (svc.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Throwable) { -1 }

    private fun load(): OnlineRecognizer = OnlineRecognizer(
        svc.assets,
        OnlineRecognizerConfig(
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = "$DIR/encoder.onnx", decoder = "$DIR/decoder.onnx", joiner = "$DIR/joiner.onnx"),
                tokens = "$DIR/tokens.txt", numThreads = 1, provider = "cpu", modelType = "zipformer2"
            ),
            enableEndpoint = false, decodingMethod = "greedy_search"
        )
    )

    private fun run(my: Int) {
        val w0 = SystemClock.elapsedRealtime()
        while (live && SystemClock.elapsedRealtime() - w0 < 3000L) Thread.sleep(50)      // 上一次還在收
        if (live || my != gen) return
        live = true
        var rec: AudioRecord? = null
        var asr: OnlineRecognizer? = null
        val t0 = SystemClock.elapsedRealtime()
        val b0 = batt()
        var tried = 0; var tooLong = 0; var hits = 0; var cpuMs = 0L
        fun stat(tag: String) = say("EAR $tag mins=${(SystemClock.elapsedRealtime() - t0) / 60_000} tried=$tried long=$tooLong hits=$hits ms=$cpuMs batt=$b0>${batt()}")
        try {
            asr = load()
            val loadMs = SystemClock.elapsedRealtime() - t0
            if (my != gen) return
            val fgs = MicService.up(svc)
            rec = open()
            if (rec == null) { say("EAR ERR microphone did not open"); return }
            say("EAR on load=${loadMs}ms fgs=$fgs batt=$b0")

            val buf = ShortArray(FRAME)
            var have = 0
            var floor = -70.0                       // 四周平常多大聲，慢慢跟著變
            val pre = ArrayDeque<FloatArray>()
            val cur = ArrayList<FloatArray>()
            var talking = false
            var loudN = 0; var quietN = 0
            var lastData = SystemClock.elapsedRealtime()
            var statAt = t0 + STAT_MS
            while (my == gen) {
                val now = SystemClock.elapsedRealtime()
                if (now - t0 > LIMIT_MS) { say("EAR limit (1 hour), microphone off"); break }
                if (now > statAt) { statAt = now + STAT_MS; stat("stat") }
                val k = rec.read(buf, have, FRAME - have, AudioRecord.READ_NON_BLOCKING)
                if (k < 0) { say("EAR ERR read $k"); break }
                if (k == 0) { if (now - lastData > 5000L) { say("EAR ERR no sound data for 5s"); break }; Thread.sleep(40); continue }
                lastData = now
                have += k
                if (have < FRAME) continue
                have = 0
                val f = FloatArray(FRAME); var sum = 0.0
                for (i in 0 until FRAME) { val v = buf[i] / 32768f; f[i] = v; sum += v * v }
                val db = 20 * log10(max(1e-6, sqrt(sum / FRAME)))
                floor = if (db < floor) floor * 0.7 + db * 0.3 else min(floor + 0.15, db)
                val loud = db > max(-58.0, floor + 12)
                if (!talking) {
                    pre.addLast(f); while (pre.size > PRE + 1) pre.removeFirst()
                    if (loud) { talking = true; cur.clear(); cur.addAll(pre); pre.clear(); loudN = 1; quietN = 0 }
                    continue
                }
                if (cur.size <= MAX_FRAMES) cur.add(f)       // 太長的不留，反正不認
                if (loud) { loudN++; quietN = 0 } else quietN++
                if (quietN < QUIET) continue
                talking = false
                if (cur.size > MAX_FRAMES) { tooLong++; cur.clear(); continue }
                if (loudN < MIN_LOUD) { cur.clear(); continue }
                val c0 = SystemClock.elapsedRealtime()
                val heard = decode(asr, cur)
                cur.clear()
                cpuMs += SystemClock.elapsedRealtime() - c0
                tried++
                if (EarWords.hit(heard)) { hits++; say("EAR hit ms=${SystemClock.elapsedRealtime() - c0} [$heard]") }
                else if (EarWords.near(heard)) say("EAR near [$heard]")
            }
        } catch (t: Throwable) {
            say("EAR ERR ${t.javaClass.simpleName} ${(t.message ?: "").take(80)}")
        } finally {
            try { rec?.stop() } catch (_: Throwable) {}
            try { rec?.release() } catch (_: Throwable) {}
            MicService.down(svc)
            try { asr?.release() } catch (_: Throwable) {}
            live = false
            stat("off")
        }
    }

    private fun decode(asr: OnlineRecognizer, frames: List<FloatArray>): String {
        val s = asr.createStream()
        try {
            for (f in frames) s.acceptWaveform(f, RATE)
            s.acceptWaveform(FloatArray(RATE * 6 / 10), RATE)
            s.inputFinished()
            while (asr.isReady(s)) asr.decode(s)
            return asr.getResult(s).tokens.joinToString(" ")
        } finally {
            s.release()
        }
    }

    private fun open(): AudioRecord? = try {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // 12-26 11:24 量到：Claude 的語音還連著的時候，「語音辨識用」的來源完全沒聲音，「一般麥克風」有
        @Suppress("MissingPermission")
        val r = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, RATE * 4))
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); null } else { r.startRecording(); if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r else { r.release(); null } }
    } catch (t: Throwable) { say("EAR ERR open ${t.javaClass.simpleName}"); null }
}

/** 收音的那段時間要以「前景服務（麥克風）」的身分跑，鏡片暗掉的時候眼鏡才不會把麥克風收走。只在退到 Rokid 那邊、等「回 Claude」的時候開著。 */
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
            nm.createNotificationChannel(NotificationChannel("mic", "聽一句話", NotificationManager.IMPORTANCE_MIN))
            val note = Notification.Builder(this, "mic")
                .setContentTitle("設定小幫手：在聽「回 Claude」")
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
