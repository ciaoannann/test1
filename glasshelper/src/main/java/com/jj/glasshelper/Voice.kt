package com.jj.glasshelper

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 0.51.0：這一段聲音像不像人在講話，0 到 100（JJ 12-28 11:23「我想知道小幫手是什麼時候會當做人聲」）。
 * 在這之前小幫手只看聲音大小，分不出是不是人。別人的做法都是大小之後再過一關人聲偵測，這裡用最常見的 Silero VAD。
 * 電腦上量過：1200 句口令（安靜、小聲、有風的雜音）最低 96 分；470 段真的噪音（水聲、關門、鍵盤、引擎…）有 268 段低於 50。
 * 先只報分數，不拿來擋。只聽不聽得出是人聲，不管講什麼。
 */
class Voice(am: AssetManager) {
    private val vad = Vad(am, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = "vad/silero_vad.onnx", windowSize = W), sampleRate = 16_000, numThreads = 1, provider = "cpu"))
    private val left = FloatArray(W)
    private var have = 0
    private var top = -120.0

    fun reset() { vad.reset(); have = 0; top = -120.0 }

    /** 即時的：一次餵 0.1 秒，回傳這 0.1 秒裡最像人聲的分數。 */
    fun feed(f: FloatArray): Int {
        top = max(db(f), top - 1.0)
        val k = gain(top)
        var best = 0f
        for (v in f) { left[have++] = (v * k).coerceIn(-1f, 1f); if (have == W) { have = 0; best = max(best, vad.compute(left)) } }
        return (best * 100).toInt().coerceIn(0, 100)
    }

    /** 一整句：連續四分之一秒平均最高的分數。 */
    fun score(frames: List<FloatArray>): Int {
        reset()
        val k = gain(frames.maxOf { db(it) })
        val p = ArrayList<Float>(); val w = FloatArray(W); var n = 0
        fun put(v: Float) { w[n++] = v; if (n == W) { n = 0; p.add(vad.compute(w)) } }
        for (f in frames) for (v in f) put((v * k).coerceIn(-1f, 1f))
        repeat(W * 2) { put(0f) }
        reset()
        if (p.isEmpty()) return 0
        val m = min(8, p.size)
        return (p.windowed(m).maxOf { it.average() } * 100).toInt().coerceIn(0, 100)
    }

    fun release() { try { vad.release() } catch (_: Throwable) {} }

    private fun db(f: FloatArray): Double { var e = 0.0; for (v in f) e += v * v; return 20 * log10(max(1e-6, sqrt(e / f.size))) }
    private fun gain(top: Double) = 10.0.pow((-15.0 - top).coerceIn(0.0, 30.0) / 20).toFloat()

    private companion object { const val W = 512 }
}
