package com.jj.glasstalk

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 0.99.22：練習口令時的第二個模型（JJ 12-28 10:12「讓我在測的時候知道兩個模型得到的答案是什麼，我們再來選」）。
 * 跑在自己的程序（:ear2），它要是當掉，鏡像跟字幕不受影響。只有練習的時候才開，練完就關。
 * 聲音只在記憶體裡，不存、不送。
 */
class Ear2Service : Service() {
    private lateinit var th: HandlerThread
    private var rec: OfflineRecognizer? = null
    private var msgr: Messenger? = null

    override fun onCreate() {
        super.onCreate()
        th = HandlerThread("ear2").apply { start() }
        msgr = Messenger(object : Handler(th.looper) {
            override fun handleMessage(m: Message) {
                val back = m.replyTo ?: return
                val b = Bundle()
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val r = rec ?: load(m.data.getString("dir").orEmpty()).also { rec = it }
                    b.putLong("load", SystemClock.elapsedRealtime() - t0)
                    val pcm = m.data.getByteArray("pcm")
                    if (pcm != null) {
                        val t1 = SystemClock.elapsedRealtime()
                        val s = r.createStream()
                        try { s.acceptWaveform(loud(pcm), 16_000); r.decode(s); b.putString("text", r.getResult(s).text) } finally { s.release() }
                        b.putLong("ms", SystemClock.elapsedRealtime() - t1)
                    }
                } catch (t: Throwable) { b.putString("err", t.javaClass.simpleName + " " + (t.message ?: "").take(80)) }
                try { back.send(Message.obtain(null, 1, m.arg1, 0).apply { data = b }) } catch (_: Throwable) {}
            }
        })
    }

    private fun load(dir: String) = OfflineRecognizer(null, OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
        modelConfig = OfflineModelConfig(paraformer = OfflineParaformerModelConfig(model = "$dir/model.int8.onnx"),
            tokens = "$dir/tokens.txt", numThreads = 2, modelType = "paraformer")))

    /** 最大聲的那十分之一秒拉到 -15 分貝，最多放大 30 分貝。前後各補一點安靜。 */
    private fun loud(b: ByteArray): FloatArray {
        val n = b.size / 2
        val a = FloatArray(n) { ((b[2 * it + 1].toInt() shl 8) or (b[2 * it].toInt() and 0xff)) / 32768f }
        var top = 1e-6
        var i = 0
        while (i < n) { val e = min(n, i + 1600); var s = 0.0; for (k in i until e) s += a[k] * a[k]; top = maxOf(top, sqrt(s / (e - i))); i = e }
        val g = 10.0.pow((-15.0 - 20 * log10(top)).coerceIn(0.0, 30.0) / 20).toFloat()
        val o = FloatArray(n + 6400)
        for (k in 0 until n) o[k + 3200] = (a[k] * g).coerceIn(-1f, 1f)
        return o
    }

    override fun onBind(i: Intent?): IBinder? = msgr?.binder

    override fun onDestroy() {
        val h = Handler(th.looper)
        h.post { try { rec?.release() } catch (_: Throwable) {}; rec = null; th.quitSafely() }
        super.onDestroy()
    }
}
