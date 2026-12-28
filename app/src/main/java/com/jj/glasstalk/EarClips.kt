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
    private val round = ArrayList<File>()
    private var player: MediaPlayer? = null

    private fun dir(ctx: Context) = File(ctx.getExternalFilesDir(null), "練習錄音").apply { mkdirs() }

    fun newRound() { stop(); round.clear() }

    /** 存一句。檔名看得出是哪一句、第幾次、有沒有認到。 */
    fun save(ctx: Context, name: String, n: Int, ok: Boolean, b64: String): String? {
        val pcm = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)
        if (pcm.size < 3200) return null
        val at = java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
        val f = File(dir(ctx), "$at-${name.replace(' ', '_')}-$n-${if (ok) "認到" else "沒認到"}.wav")
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size)
        FileOutputStream(f).use { it.write(h.array()); it.write(pcm) }
        round.add(f)
        // 0.99.34：以前超過四百個會自己刪掉最舊的。他要留著測以後的新模型，不自己刪
        return f.name
    }

    // 0.99.32（JJ 12-28 13:50「記得記錄的是拼音出來的文字…錄音檔存在手機裡。之後有什麼新模型，自己用那個檔案去測試」）：
    // 跟錄音放在一起的一本簿子，一行一個錄音檔：檔名｜念的是哪一句｜第一個模型聽成｜第二個模型聽成｜多大聲。只在他的手機裡，不會自己傳出去。
    private const val BOOK = "聽到的字.txt"
    private var ctx: Context? = null

    fun note(c: Context, lines: List<String>) {
        ctx = c.applicationContext
        if (lines.isEmpty()) return
        val f = File(dir(c), BOOK)
        val keep = files(c).map { it.name }.toHashSet()
        // 錄音檔已經刪掉的那幾行一起拿掉
        val old = (if (f.exists()) f.readLines() else emptyList()).filter { it.substringBefore('｜') in keep }
        f.writeText((old + lines).joinToString("\n") + "\n")
    }
    private fun tidy() { try { val c = ctx ?: return; val f = File(dir(c), BOOK); if (f.exists()) { val k = files(c).map { it.name }.toHashSet(); f.writeText(f.readLines().filter { it.substringBefore('｜') in k }.joinToString("\n") + "\n") } } catch (_: Throwable) {} }

    fun files(ctx: Context): List<File> = dir(ctx).listFiles { f -> f.name.endsWith(".wav") }?.sortedBy { it.name } ?: emptyList()

    fun inRound() = round.count { it.exists() }

    fun dropRound(): Int { stop(); val n = round.count { it.delete() }; round.clear(); tidy(); return n }

    /** 刪掉一個。 */
    fun drop(c: Context, f: File) { stop(); ctx = c.applicationContext; round.remove(f); f.delete(); tidy() }

    /** 清單上那一行：什麼時候、念的是哪一句、那時候兩個模型各聽成什麼。 */
    fun label(f: File, book: Map<String, List<String>>): String {
        val p = f.name.removeSuffix(".wav").split('-')
        val at = if (p.size >= 2 && p[0].length == 4 && p[1].length == 6) "${p[0].take(2)}-${p[0].drop(2)} ${p[1].take(2)}:${p[1].substring(2, 4)}" else ""
        val b = book[f.name]
        return "$at　${p.getOrNull(2).orEmpty().replace('_', ' ')}\n" + (if (b == null || b.size < 4) (p.lastOrNull().orEmpty()) else "聽成：${EarTeach.nice(b[2])}　／　${Ear2.face(b[3])}")
    }
    fun book(c: Context): Map<String, List<String>> = try { File(dir(c), BOOK).takeIf { it.exists() }?.readLines()?.map { it.split('｜') }?.associateBy { it[0] } ?: emptyMap() } catch (_: Throwable) { emptyMap() }

    fun find(c: Context, name: String): File? = File(dir(c), name).takeIf { it.exists() }
    /** 念成同一種的那幾個，照順序放。 */
    fun playThese(c: Context, names: List<String>) { playAll(names.mapNotNull { find(c, it) }) }

    fun playOne(f: File) { stop(); try { player = MediaPlayer().apply { setDataSource(f.path); prepare(); start() } } catch (t: Throwable) { DiagLog.error("練習", "放錄音出錯", t) } }

    /** 把這一輪的錄音照順序放一遍。 */
    fun play() = playAll(round.filter { it.exists() })

    private fun playAll(l: List<File>) {
        stop()
        val q = ArrayDeque(l)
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
