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
 * 0.99.22：第二個模型，練習跟測試的時候把同一句也給它聽，兩個答案一起顯示。
 * 0.99.23：JJ 可以在設定裡選平常就用它聽口令（12-28 10:48「你就在設定裡讓我選吧」），見 HelperLink.gotEar2。沒選就只有練習的時候用。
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
    /** 自己停掉過幾次。三次以上這次就不再用它，等 GlassTalk 重開。 */
    private var fell = 0
    fun usable(ctx: Context) = fell < 3 && ready(ctx)
    private val con = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            out = Messenger(b)
            val l = ArrayList(pending); pending.clear()
            l.forEach { post(it.first, it.second) }
        }
        override fun onServiceDisconnected(n: ComponentName?) {
            out = null
            fell++
            DiagLog.add("第二個模型", "它自己停掉了（第 $fell 次），先用眼鏡上的")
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
    /** 平常聽口令正在用它：不要關。 */
    @Volatile var live = false
    private val closer = Runnable { if (!live) close() }
    /** 練習結束：留一分鐘，馬上再練就不用重載。 */
    fun later() { main.removeCallbacks(closer); if (bound != null && !live) main.postDelayed(closer, 60_000L) }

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
    fun ask(pcm: ByteArray, wait4: Long = 6_000L, cb: (String?) -> Unit) {
        if (bound == null || pcm.size > 600_000) { cb(null); return }
        val id = ++seq
        wait[id] = cb
        post(id, pcm)
        main.postDelayed({ wait.remove(id)?.invoke(null) }, wait4)
    }

    /**
     * 0.99.26：他喊口令的時候，前後常常夾著旁邊人小聲的話，一起拿去認就變成一長串字，不算口令。
     * 比這一句最大聲小 15 分貝以上的頭尾先切掉（各留 0.1 秒），只留他自己的。切乾淨的先認，不是口令再認原本的，所以不會比以前差。
     * 電腦上量過：旁邊同事小他 20 分貝一直講話，29 句從認到 5 句變成 25 句；平常講的話 967 段沒有多認錯。
     */
    fun hear(pcm: ByteArray, wait4: Long = 6_000L, whole: Boolean = false, cb: (String?) -> Unit) {
        val t = if (whole) null else trim(pcm)
        if (t == null) { trimmed = false; ask(pcm, wait4, cb); return }
        ask(t, wait4) { a ->
            if (a == null || cmd(a) != null) { if (a != null) trimmed = true; cb(a) }
            else ask(pcm, wait4) { b -> trimmed = b == null || cmd(b) == null; cb(b ?: a) }
        }
    }
    /** 上一次的答案是切乾淨的那份。 */
    var trimmed = false
        private set

    /** 沒什麼好切的回 null。 */
    fun trim(pcm: ByteArray): ByteArray? {
        val f = 3_200; val n = pcm.size / f
        if (n < 4) return null
        val b = java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val d = DoubleArray(n) { i -> var e = 0.0; for (j in 0 until 1600) { val v = b.get(i * 1600 + j) / 32768.0; e += v * v }; 10 * Math.log10(maxOf(1e-12, e / 1600)) }
        val top = d.max()
        val from = maxOf(0, d.indexOfFirst { it > top - 15 } - 1); val to = minOf(n, d.indexOfLast { it > top - 15 } + 2)
        if (from == 0 && to >= n - 1) return null
        val o = pcm.copyOfRange(from * f, to * f)
        val w = java.nio.ByteBuffer.wrap(o).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer(); val m = w.limit()
        for (i in 0 until minOf(800, m)) { w.put(i, (w.get(i) * i / 800f).toInt().toShort()); w.put(m - 1 - i, (w.get(m - 1 - i) * i / 800f).toInt().toShort()) }
        return o
    }

    // ---- 它聽到的字是哪一句口令 ----
    // 練習的「對、錯」跟平常聽口令用同一套，成績才是真的。一定要整句就是這一句才算，中間提到不算。
    // 在電腦上跟踩坑紀錄四十的 strict.py 是同一份，改了兩邊一起改。
    private const val PRE = "(?:好|号|浩|耗|后|开始|啊|嗯|呃|哦|喔|欸|诶|哎|那|那个|我要|我想|帮我|请|你|先|来)*"
    private const val END = "(?:一下)?(?:了|啦|喽|楼|版|的|啊|吧|哦|喔|呀|耶)*"
    private const val PIAN = "(?:镜片|镜面|字幕|字母|子幕|静片|近片|进片|净片|景片|径片|井片)"
    private const val ROKID = "(?:rokid|rokit|rocket|rocky|roky|loki|rock|若奇|洛基|乐奇|罗基|络基|若琪|落基|落机|rocy|roche|rocer)"
    private const val MSGR = "(?:messenger|messager|message|massager|messenge|messinger|mesenger|mesenge)"
    // 0.99.37（JJ 12-28 15:24「我在隨便的畫面講傳訊息，但是沒有反應呢」）：台灣念「訊ㄒㄧˊ」，這個模型學的是大陸的「訊ㄒㄧ」，常寫成 傳訊席、傳訊習。
    // 電腦上照台灣念法試 42 段，本來只認到 15 段。整句一模一樣才算，這些寫法平常不會單獨講
    private const val XUNXI = "(?:(?:讯|训|迅|信)(?:息|席|习|袭|媳|锡|西|洗|喜|细|鞋|邪)|短讯|消息|${MSGR})"
    private val HEY = Regex("^(?:好|嗯|啊|呃|那)?(?:hey|hei|hi|he|high|hay|pay|take|嘿|黑|嗨|嘿嘿|诶|欸|哎|ey)(?:cloud|claude|cloudy|clouding|clouds|cloude|clout|clau|clod|clo|klaud|klau|克劳德|克劳的|克劳|克老德|克老的|克罗德|克洛德|克拉德|cloud的|可劳德|客劳德|客劳的)(?:回来)?(?:了|啊|吧)?$")
    private val RX = listOf(
        "hey" to "^${PRE}(?:回|回到|回去|灰|维|会|we)(?:cloud|cloudy|clouding|claude|克劳德|克劳的)(?:那边|这边)?${END}$",
        "mute" to "^${PRE}(?:静音|禁音|(?:关|关掉|关闭)麦克风)${END}$",
        "rec" to "^${PRE}(?:开始|恢复|开启|开麦)?(?:收音|受音|寿印|兽印)(?:收音)?${END}$|^${PRE}(?:打开|开|开启)麦克风${END}$|^${PRE}(?:取消|解除|关掉|不要)静音${END}$",
        "show" to "^${PRE}(?:显示|打开|开启)(?:一下)?${PIAN}${END}$",
        "hide" to "^${PRE}(?:关掉|关闭|关|收起来|收起|收掉|隐藏)(?:一下)?${PIAN}${END}$|^${PRE}(?:观景片|光镜片|管景片)${END}$",
        "pocket" to "^${PRE}(?:(?:进|进入|进到|回|回到)口袋|(?:进|进入|开|打开|开启|切到|回到|用)?口袋模式)${END}$",
        "leave" to "^${PRE}(?:去|切到|回到|到|退到)${ROKID}(?:的)?[那哪](?:边|里)${END}$",
        "recon" to "^${PRE}(?:开始|来)?(?:录|路|陆)(?:一下)?${PIAN}${END}$",
        "recoff" to "^${PRE}(?:停止|结束|不要|不用)(?:再)?(?:(?:录|路)(?:${PIAN}|影片|影|营|音|制)?|露营)${END}$",
        // 0.99.31：JJ 12-28 13:42 念了六次「收音」，三次寫成 so in、一次 show in。3282 段別的聲音（含所以、手印、收銀）沒有一段寫成這樣
        "rec" to "^(?:so|show)(?:in|yin|yn|inn|inin|印)(?:了|啦|啊|吧)?$",
        "msgq" to "^${PRE}(?:传|发|船|穿)(?:一个|个)?${XUNXI}${END}$",
        "msg" to "^${PRE}(?:传|发|船|穿)(?:一个|个)?(?:${XUNXI}|讯)给(?!我(?:$|[，,。]))..*$",
        "send" to "^${PRE}(?:送出|传送)(?:去)?${END}$",
        "nosend" to "^${PRE}(?:不要|不用|取消)(?:送|传|送出)?${END}$",
        "msgr" to "^${PRE}(?:打开|开启|开|叫)${MSGR}(?:出来)?${END}$",
        "look" to "^(?:好|啊|嗯|那|请问|你看)*(?:我)?(?:现在)?看到的(?:这个|这|那个|是)?(?:东西)?(?:是)?(?:什么|甚么)(?:东西)?(?:啊|呢|呀|哦)?$",
        "pair" to "^${PRE}(?:重新|再)?配对(?:一下)?(?:我的)?眼镜${END}$|^${PRE}眼镜(?:重新)?配对${END}$",
        // 0.99.65（JJ 12-29 20:02「我想把打開 Chat GPT 改成 Hey GPT」）：他自己念六次，這個模型寫成「嘿 ppt」「嘿 gt」；
        // 十二個人的合成聲音寫成 黑鸡皮条、海gpt、黑即pta、配gp贴、嘿gp铁。前面是「嘿」這一類的，中間的 P 一定要有才算
        "gpt" to "^${PRE}(?:嘿|黑|嗨|海|配|佩|hey|hei|hay|hi|pay)(?:chat|chaa?r?)?(?:g|j|p|鸡|机|即|局|橘|寄|记|急|吉|极|居)(?:p|b|皮|批|劈|屁|匹)(?:t|d|提|替|踢|题|体|条|贴|铁|挑|q)(?:a|i|音)?${END}$",
        // 電腦上用十個人的合成聲音念「打開 ChatGPT」：寫成 打开查gpt、大开叉gpt、打开炒鸡皮提、打开叉gt、打开chaagt。整句就是這樣才算
        "gpt" to "^${PRE}(?:打开|大开|开启|开|叫|嘿|嗨|黑|hey|hi)(?:一下)?(?:chat|chaa?r?|[叉查产差茶拆插岔恰切炒擦且])?(?:g|j|鸡|机|寄|记|及)(?:p|b|皮|批|劈|屁)?(?:t|d|提|替|踢|题|体)${END}$",
        // 0.99.83：「Hey Muse」。電腦上用十四個人的合成聲音念，這個模型寫成 嘿musi、黑mu子、嘿米有斯、嘿没有死、黑谋斯、黑某子。56 段認到 48 段；
        // 1389 段別的聲音沒有一段認錯。「嘿没有说」也出現過，可是平常會講，不收
        "muse" to "^${PRE}(?:嘿|黑|嗨|海|害|很|被|太|配|泰|hey|hei|hay|hai|hi)(?:mu(?:se|sa|si|sie|ws|ss|s|ze|zi|z)(?:子|斯)?|mu(?:子|士|斯|思|丝|司|四))(?:啊|吧)?$|^${PRE}(?:嘿|黑|嗨|海|害|hey|hei|hay|hai|hi)(?:music|(?:米|密)(?:有|又|右|欧|无|优|五)(?:酸|责|三)|(?:谋|某|眸|缪|谬|毛|魔|慕|莫|穆|姆|木)(?:斯|丝|思|司|师|四|士|石)(?:眼|也|念)?|(?:某|缪|谬)子|(?:米|密|蜜|没|棉|绵|迷)(?:有|又|右|欧|友|无|优|五)(?:斯|丝|思|司|死|师|狮|损|四)子?)${END}$",
        "muse" to "^${PRE}(?:打开|大开|开启|开|叫)(?:一下)?(?:mu(?:se|sa|si|sie|ws|ss|s|ze|zi|z)(?:子|斯)?|mu(?:子|士|斯|思|丝|司|四)|缪斯|缪思|谬思)${END}$",
        "newchat" to "^${PRE}(?:开|开启|打开|开始|新增|建立|来)(?:一下|一?个)?(?:新|新的|心|心的)(?:对话|对画|队话|聊天|任务)${END}$|^${PRE}新增(?:对话|聊天)${END}$",
        "backchat" to "^${PRE}(?:回|回到|回去|切回|换回)(?:上一?个|刚刚的?|刚才的?|前一个|原本的?|原来的?)(?:那个|那一个)?(?:的)?(?:对话|对画|队话|聊天|任务)${END}$",
        "train" to "^(?:然后|接着|再来|我们|再|换|现在)*${PRE}练习(?:一下|一次)?口令${END}$").map { it.first to Regex(it.second) }
    // 字不一樣、可是音跟聲調都一樣的也算（靜因、敬音…）。經營、金銀的聲調不同，不會混到
    private val SAME = mapOf("静音" to "mute", "收音" to "rec", "进口袋" to "pocket", "口袋模式" to "pocket", "显示镜片" to "show", "关掉镜片" to "hide",
        "录镜片" to "recon", "停止录镜片" to "recoff", "送出" to "send", "配对眼镜" to "pair", "练习口令" to "train")
    private val PRACT = Regex("^(?:好|啊|嗯|呃|那|那个|然后|接着|再来|我们|我要|我想|帮我|请|你|先|来|再|换|现在|开始)*练习(?:一下|一次)?")
    private val latin: Transliterator? by lazy { try { Transliterator.getInstance("Han-Latin") } catch (_: Throwable) { null } }
    private val hant: Transliterator? by lazy { try { Transliterator.getInstance("Hans-Hant") } catch (_: Throwable) { null } }
    private fun tone(s: String) = latin?.transliterate(s)?.replace(" ", "")
    private val tones: Map<String, String> by lazy { val m = HashMap<String, String>(); for ((k, v) in SAME) tone(k)?.let { m[it] = v }; m }

    /** 哪一句口令（代號跟小幫手的一樣）；都不是就 null。 */
    fun cmd(text: String): String? {
        val s = text.lowercase().replace(Regex("[\\s，,。.！!？?、]"), "").replace("搜音", "收音").replace("甚么", "什么")
        if (s.isEmpty() || s.length > 30) return null
        if (HEY.matches(s)) return "hey"
        for ((c, r) in RX) if (r.matches(s)) return c
        // 0.99.47：「然後練習收音」「再練習一次收音」也算（JJ 12-28 17:16）
        val p = PRACT.replaceFirst(s, "练习")
        if (p.startsWith("练习") && p.length in 4..14) cmd(p.substring(2))?.let { if (!it.startsWith("train")) return "train-" + (if (it == "msg") "msgq" else it) }
        (if (s.length <= 6) tones[tone(s)] else null)?.let { return it }
        // 0.99.31：JJ 同意加進去的：他念這一句的時候它聽成的字，整句一模一樣才算
        return EarLearn.two()[s]
    }

    /** 比對用的樣子：小寫、去掉空白標點。跟 cmd 裡面一樣。 */
    fun key(text: String) = text.lowercase().replace(Regex("[\\s，,。.！!？?、]"), "").replace("搜音", "收音").replace("甚么", "什么")
    /** 這幾句的代號。 */
    fun codeOf(name: String): String? = if (name == "Hey Claude") "hey" else (SAME + MORE)[name]
    /** 0.99.37：沒中的要記，每一句口令都要有。以前只記靜音、收音那幾句，傳訊息、打開 Messenger、去 Rokid 那邊都漏了。 */
    private val MORE = mapOf("传讯息" to "msgq", "打开messenger" to "msgr", "去rokid那边" to "leave", "去洛基那边" to "leave", "不要" to "nosend", "我现在看到的这是什么" to "look", "heygpt" to "gpt", "打开chatgpt" to "gpt", "heymuse" to "muse", "开新对话" to "newchat", "回上一个对话" to "backchat")

    // 0.99.36：「Hey Claude」沒中的以前完全沒有記，查不到它聽成什麼。很像的就跟別的口令一樣，記下來問他
    private val HEYLIKE = listOf("heycloud", "hicloud", "heiclaude", "heikelaode", "heikelao")
    private val NOTHEY = Regex("^(?:我|你|他|她|它|跟|用|叫|问|给|在|去|是|让|找|开|把|对|到|从|的|这|那|个|和|有|看|说|讲|回|练|可以|the|my|i).*$")
    private fun nearHey(text: String): Boolean {
        val s = key(text)
        if (s.length !in 3..12 || NOTHEY.matches(s)) return false
        val a = sound(s).replace(" ", "").lowercase()
        return a.length >= 4 && HEYLIKE.minOf { far(a, it).toDouble() / maxOf(a.length, it.length) } <= 0.4
    }

    /** 去掉聲調的拼音，寫紀錄用。 */
    fun sound(text: String) = java.text.Normalizer.normalize(latin?.transliterate(text) ?: "", java.text.Normalizer.Form.NFD).filter { it.code < 128 }.trim().take(40)

    /** 0.99.29：不是口令、可是短短的而且音很像哪一句，回傳那一句；不像就 null。別的話一個字都不寫進紀錄。 */
    fun near(text: String): String? {
        if (nearHey(text)) return "Hey Claude"
        val s = text.replace(Regex("[\\s，,。.！!？?、]"), "")
        if (s.length !in 2..14) return null
        val a = sound(s).replace(" ", "").lowercase()
        if (a.length < 4) return null
        return (SAME + MORE).keys.filter { it != "不要" && (s.length <= 7 || it.length >= 7) }.map { it to sound(it).replace(" ", "").lowercase() }.map { (k, b) -> k to far(a, b).toDouble() / maxOf(a.length, b.length) }
            .minByOrNull { it.second }?.takeIf { it.second <= 0.45 }?.first
    }
    private fun far(a: String, b: String): Int {
        var p = IntArray(b.length + 1) { it }
        for (i in 1..a.length) { val c = IntArray(b.length + 1); c[0] = i; for (j in 1..b.length) c[j] = minOf(p[j] + 1, c[j - 1] + 1, p[j - 1] + (if (a[i - 1] == b[j - 1]) 0 else 1)); p = c }
        return p[b.length]
    }

    fun face(text: String) = (hant?.transliterate(text) ?: text).trim()
}
