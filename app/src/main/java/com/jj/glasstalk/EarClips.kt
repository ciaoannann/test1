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

    // 0.99.45（JJ 12-28 16:57）：每個人一個資料夾，名字就是資料夾的名字；他自己的照舊放在最外面，舊的檔案都不搬
    private fun root(ctx: Context) = File(ctx.getExternalFilesDir(null), "練習錄音").apply { mkdirs() }
    private fun dir(ctx: Context, who: String = EarWho.now): File = if (who == EarWho.ME) root(ctx) else File(root(ctx), EarWho.name(who)).apply { mkdirs() }
    private fun dirs(ctx: Context) = EarWho.users().map { dir(ctx, it.id) }
    /** 這個錄音是誰的。 */
    fun ownerOf(ctx: Context, name: String): String? = EarWho.users().firstOrNull { File(dir(ctx, it.id), name).exists() }?.id
    /** 改名字：資料夾跟著改。他自己的在最外面，不用動。 */
    fun renameDir(ctx: Context, who: String, to: String): Boolean {
        if (who == EarWho.ME || EarWho.name(who) == to) return true
        stop()
        return try { dir(ctx, who).renameTo(File(root(ctx), to)) } catch (_: Throwable) { false }
    }
    /** 換成別人的：檔案搬過去，「聽到的字」那一行也搬過去。 */
    fun move(ctx: Context, f: File, to: String): Boolean {
        stop()
        val from = f.parentFile ?: return false; val d = dir(ctx, to)
        if (d == from) return true
        val g = File(d, f.name)
        if (g.exists() || !f.renameTo(g)) return false
        try {
            val a = File(from, BOOK); val b = File(d, BOOK)
            val l = if (a.exists()) a.readLines().filter { it.isNotBlank() } else emptyList()
            val mine = l.filter { it.substringBefore('｜') == f.name }
            if (mine.isNotEmpty()) {
                b.writeText(((if (b.exists()) b.readLines().filter { it.isNotBlank() } else emptyList()) + mine).joinToString("\n") + "\n")
                a.writeText((l - mine.toSet()).joinToString("\n") + "\n")
            }
        } catch (t: Throwable) { DiagLog.error("練習", "搬「聽到的字」出錯", t) }
        return true
    }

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
        val keep = files(c, EarWho.now).map { it.name }.toHashSet()
        // 錄音檔已經刪掉的那幾行一起拿掉
        val old = (if (f.exists()) f.readLines() else emptyList()).filter { it.substringBefore('｜') in keep }
        f.writeText((old + lines).joinToString("\n") + "\n")
    }
    private fun tidy() {
        val c = ctx ?: return
        for (u in EarWho.users()) try {
            val f = File(dir(c, u.id), BOOK)
            if (!f.exists()) continue
            val k = files(c, u.id).map { it.name }.toHashSet()
            f.writeText(f.readLines().filter { it.substringBefore('｜') in k }.joinToString("\n") + "\n")
        } catch (_: Throwable) {}
    }

    /** 一個人的錄音。 */
    fun files(ctx: Context, who: String): List<File> = dir(ctx, who).listFiles { f -> f.name.endsWith(".wav") }?.sortedBy { it.name } ?: emptyList()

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
    fun book(c: Context): Map<String, List<String>> {
        val m = HashMap<String, List<String>>()
        for (d in dirs(c)) try { val f = File(d, BOOK); if (f.exists()) for (l in f.readLines()) if (l.isNotBlank()) { val p = l.split('｜'); m[p[0]] = p } } catch (_: Throwable) {}
        return m
    }

    fun find(c: Context, name: String): File? = dirs(c).map { File(it, name) }.firstOrNull { it.exists() }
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
