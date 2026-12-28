package com.jj.glasstalk

import android.content.Context
import android.media.MediaPlayer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 0.99.20：練習的錄音檔（JJ 12-28 10:08「就是也要錄音，錄音然後留他錄音檔」）。
 * 只有練習的時候、那一句話的那幾秒。存在 GlassTalk 自己的資料夾，不會自己傳出去；他說「不要」就把那一輪刪掉（旁邊的人講話也可能錄進去）。
 */
object EarClips {
    private const val RATE = 16_000
    private const val MAX = 400
    private val round = ArrayList<File>()
    private var player: MediaPlayer? = null

    private fun dir(ctx: Context) = File(ctx.getExternalFilesDir(null), "練習錄音").apply { mkdirs() }

    fun newRound() { stop(); round.clear() }

    /** 存一句。檔名看得出是哪一句、第幾次、有沒有認到。 */
    fun save(ctx: Context, name: String, n: Int, ok: Boolean, b64: String) {
        val pcm = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
        if (pcm.size < 3200) return
        val at = java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val f = File(dir(ctx), "$at-${name.replace(' ', '_')}-$n-${if (ok) "認到" else "沒認到"}.wav")
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size)
        FileOutputStream(f).use { it.write(h.array()); it.write(pcm) }
        round.add(f)
        val all = files(ctx)
        if (all.size > MAX) all.take(all.size - MAX).forEach { it.delete() }
    }

    fun files(ctx: Context): List<File> = dir(ctx).listFiles { f -> f.name.endsWith(".wav") }?.sortedBy { it.name } ?: emptyList()

    fun inRound() = round.count { it.exists() }

    fun dropRound(): Int { stop(); val n = round.count { it.delete() }; round.clear(); return n }

    fun clear(ctx: Context): Int { stop(); round.clear(); return files(ctx).count { it.delete() } }

    /** 把這一輪的錄音照順序放一遍。 */
    fun play() {
        stop()
        val q = ArrayDeque(round.filter { it.exists() })
        fun next() {
            val f = q.removeFirstOrNull() ?: run { player = null; return }
            try {
                player = MediaPlayer().apply {
                    setDataSource(f.path)
                    setOnCompletionListener { it.release(); next() }
                    prepare(); start()
                }
            } catch (t: Throwable) { DiagLog.error("練習", "放錄音出錯", t) }
        }
        next()
    }

    fun stop() { try { player?.release() } catch (_: Throwable) {}; player = null }
}
