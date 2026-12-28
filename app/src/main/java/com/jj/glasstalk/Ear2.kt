package com.jj.glasstalk

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.icu.text.Transliterator
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 0.99.22：第二個模型，練習跟測試的時候把同一句也給它聽，兩個答案一起顯示。只顯示，不拿來做口令。
 * Paraformer 中英小模型（csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09），12-28 比過：
 * 安靜的地方跟現在這個差不多，有風的雜音好很多。小幫手裡原本的模型沒有動。
 * 模型 82 MB，不放在安裝檔裡，由手機下載一次，對過指紋才用。
 */
object Ear2 {
    private const val BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/"
    private val FILES = listOf(
        Triple("tokens.txt", 75352L, "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa"),
        Triple("model.int8.onnx", 81_828_675L, "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec"))

    private val main = Handler(Looper.getMainLooper())
    @Volatile var fetching = false
        private set
    /** 下載到百分之幾；出錯就是原因。 */
    @Volatile var state = ""
        private set
    var onChange: (() -> Unit)? = null

    private fun dir(ctx: Context) = File(ctx.filesDir, "ear2").apply { mkdirs() }
    fun ready(ctx: Context) = FILES.all { File(dir(ctx), it.first).length() == it.second }

    private fun tell(s: String) { state = s; main.post { try { onChange?.invoke() } catch (_: Throwable) {} } }

    /** 還沒有就在背景下載，斷了下次接著抓。 */
    fun fetch(ctx: Context) {
        if (fetching || ready(ctx)) return
        fetching = true
        val c = ctx.applicationContext
        Thread {
            try {
                DiagLog.add("第二個模型", "開始下載")
                for ((name, size, sha) in FILES) {
                    val f = File(dir(c), name)
                    if (f.length() == size) continue
                    var tries = 0
                    while (true) {
                        try { get(BASE + name, File(dir(c), "$name.part"), size, name.startsWith("model")); break }
                        catch (t: Throwable) { if (++tries >= 6) throw t; tell("斷了，等一下再接著抓"); Thread.sleep(8_000L * tries) }
                    }
                    val p = File(dir(c), "$name.part")
                    if (sum(p) != sha) { p.delete(); throw IllegalStateException("下載的檔不對") }
                    if (!p.renameTo(f)) throw IllegalStateException("存不起來")
                }
                DiagLog.add("第二個模型", "下載好了，指紋對")
                tell("")
            } catch (t: Throwable) {
                DiagLog.add("第二個模型", "下載沒成功：${t.javaClass.simpleName} ${(t.message ?: "").take(60)}")
                tell("下載沒成功，按一下再抓")
            } finally { fetching = false; main.post { try { onChange?.invoke() } catch (_: Throwable) {} } }
        }.start()
    }

    private fun get(url: String, part: File, size: Long, show: Boolean) {
        var have = part.length()
        if (have > size) { part.delete(); have = 0 }
        if (have == size) return
        val con = URL(url).openConnection() as HttpURLConnection
        try {
            con.connectTimeout = 15_000; con.readTimeout = 30_000
            con.setRequestProperty("Accept-Encoding", "identity")
            if (have > 0) con.setRequestProperty("Range", "bytes=$have-")
            val code = con.responseCode
            if (code != 200 && code != 206) throw IllegalStateException("網站回 $code")
            var n = if (code == 206) have else 0L
            var last = -1
            con.inputStream.use { i -> FileOutputStream(part, code == 206).use { o ->
                val b = ByteArray(65_536)
                while (true) {
                    val r = i.read(b); if (r < 0) break
                    o.write(b, 0, r); n += r
                    if (n > size) throw IllegalStateException("檔案太大")
                    val pc = (n * 100 / size).toInt()
                    if (show && pc != last) { last = pc; tell("下載中 $pc%") }
                }
            } }
            if (n != size) throw IllegalStateException("只抓到一半")
        } finally { con.disconnect() }
    }

    private fun sum(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(65_536); while (true) { val r = i.read(b); if (r < 0) break; d.update(b, 0, r) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    // ---- 連到 Ear2Service（另一個程序） ----
    private var out: Messenger? = null
    private var bound: Context? = null
    private var seq = 0
    private val wait = HashMap<Int, (String?) -> Unit>()
    private val pending = ArrayList<Pair<Int, ByteArray?>>()
    private val back = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(m: Message) {
            val b: Bundle = m.data
            b.classLoader = javaClass.classLoader
            val err = b.getString("err")
            val load = b.getLong("load")
            if (err != null) DiagLog.add("第二個模型", "出錯：$err")
            else if (load > 50) DiagLog.add("第二個模型", "載入 $load 毫秒")
            val t = b.getString("text")
            if (t != null) ms = b.getLong("ms")
            wait.remove(m.arg1)?.invoke(if (err != null) null else t)
        }
    })
    var ms = 0L
        private set
    private val con = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            out = Messenger(b)
            val l = ArrayList(pending); pending.clear()
            l.forEach { post(it.first, it.second) }
        }
        override fun onServiceDisconnected(n: ComponentName?) {
            out = null
            DiagLog.add("第二個模型", "它自己停掉了，練習照樣做，只是沒有第二個答案")
            close()
        }
    }

    /** 練習開始：先載好，第一句才不會等。 */
    fun open(ctx: Context) {
        main.removeCallbacks(closer)
        if (bound != null || !ready(ctx)) return
        val c = ctx.applicationContext
        try {
            if (c.bindService(Intent(c, Ear2Service::class.java), con, Context.BIND_AUTO_CREATE)) { bound = c; pending.add(0 to null) }
        } catch (t: Throwable) { DiagLog.error("第二個模型", "開不起來", t) }
    }

    val opened get() = bound != null
    private val closer = Runnable { close() }
    /** 練習結束：留一分鐘，馬上再練就不用重載。 */
    fun later() { main.removeCallbacks(closer); if (bound != null) main.postDelayed(closer, 60_000L) }

    private fun close() {
        main.removeCallbacks(closer)
        val c = bound ?: return
        bound = null; out = null; pending.clear()
        val l = ArrayList(wait.values); wait.clear()
        try { c.unbindService(con) } catch (_: Throwable) {}
        l.forEach { it(null) }
    }

    private fun post(id: Int, pcm: ByteArray?) {
        val o = out
        if (o == null) { pending.add(id to pcm); return }
        try {
            o.send(Message.obtain(null, 1, id, 0).apply {
                replyTo = back
                data = Bundle().apply { putString("dir", dir(bound!!).path); if (pcm != null) putByteArray("pcm", pcm) }
            })
        } catch (_: Throwable) { wait.remove(id)?.invoke(null) }
    }

    /** 主執行緒叫。聽不到、太慢、沒開都回 null。 */
    fun ask(pcm: ByteArray, cb: (String?) -> Unit) {
        if (bound == null || pcm.size > 600_000) { cb(null); return }
        val id = ++seq
        wait[id] = cb
        post(id, pcm)
        main.postDelayed({ wait.remove(id)?.invoke(null) }, 6_000L)
    }

    // ---- 它聽到的字是哪一句口令 ----
    private val HEY = Regex("^(?:好|嗯|啊)?(?:hey|hei|hi|he|a|嘿|黑|嗨|海|还|可以|哎|诶|欸|唉|喂)[ ,，]*(?:cl|kl|cod|crowd|could|克劳|克老|克拉|克罗|克洛|克兰|科劳|科罗|可老|可劳|可罗|靠|考|扣的|快).*$", RegexOption.IGNORE_CASE)
    private val SAY = mapOf(
        "mute" to listOf("静音"), "rec" to listOf("收音"), "pocket" to listOf("进口袋", "口袋模式"), "leave" to listOf("去rokid那边", "去rocket那边", "去rocky那边", "去若奇那边"),
        "show" to listOf("显示镜片"), "hide" to listOf("关掉镜片"), "recon" to listOf("录镜片"), "recoff" to listOf("停止录镜片"),
        "send" to listOf("送出"), "nosend" to listOf("不要"), "msgr" to listOf("打开messenger"),
        "look" to listOf("我现在看到的这是什么", "我看到的这是什么", "看到的这是什么"), "pair" to listOf("配对眼镜"))
    private val trans: Transliterator? by lazy { try { Transliterator.getInstance("Han-Latin; Latin-ASCII; Lower") } catch (_: Throwable) { null } }
    private val hant: Transliterator? by lazy { try { Transliterator.getInstance("Hans-Hant") } catch (_: Throwable) { null } }

    private fun py(s: String) = (trans?.transliterate(s) ?: s).lowercase()
        .replace("zh", "z").replace("ch", "c").replace("sh", "s").replace("ng", "n").replace("l", "n").replace("uo", "o").replace(Regex("[^a-z]"), "")
    private val table: Map<String, String> by lazy { val m = HashMap<String, String>(); for ((c, l) in SAY) for (t in l) m[py(t)] = c; m }

    /** 哪一句；都不是就 null。 */
    fun which(text: String): String? {
        val t = text.trim()
        if (HEY.matches(t) && t.length <= 24) return "hey"
        val p = py(t)
        if (p.startsWith(py("传讯息")) || p.startsWith(py("传讯"))) return "msgq"
        return table[p]
    }

    fun face(text: String) = (hant?.transliterate(text) ?: text).trim()
}
