package com.jj.glasstalk

import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 新的畫法（試驗，設定裡要自己打開）：字幕不走 Hi Rokid 的官方畫面，改由眼鏡上的「設定小幫手」自己畫。
 *
 * - 手機在 47820 開門等；眼鏡上的小幫手會自己連過來（眼鏡連手機熱點時，手機就是它的閘道）。只收區域網路位址。
 * - 手機只送三種東西：「字幕畫面的內容」（CAP）、「收起來」（HIDE）、「還在嗎」（PING）。
 * - 小幫手的畫面開著時，鏡腿的鍵是它在收（攔下來不給 Rokid），從這條線送回來，這裡再交給原本處理鏡腿的那一段。
 * - 開關關著的時候這裡完全不啟動，GlassTalk 跟以前一模一樣。
 */
object HelperLink {
    private const val PORT = 47820

    @Volatile var connected = false
        private set
    @Volatile var onKey: ((String) -> Unit)? = null
    @Volatile var onTriple: (() -> Unit)? = null
    /** 0.99.67：人在 Rokid 那邊，小幫手數到連點三下（小幫手 0.56.0 起）。 */
    @Volatile var onBack: ((String) -> Unit)? = null
    @Volatile var onState: (() -> Unit)? = null
    @Volatile var onCam: ((String) -> Unit)? = null
    /** 0.85.0：眼鏡上的小幫手說 Rokid 的訊息框跳出來了（true）、收掉了（false）。只有「有沒有跳」，沒有訊息內容。 */
    @Volatile var onBox: ((Boolean) -> Unit)? = null
    @Volatile var helperInfo = ""
        private set

    @Volatile private var gen = 0
    @Volatile private var running = false
    @Volatile private var server: ServerSocket? = null
    @Volatile private var sock: Socket? = null
    @Volatile private var out: OutputStream? = null
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "helper-send").apply { isDaemon = true } }

    // 最後要它顯示的東西。剛連上、或隔一陣子，都會再送一次（小幫手的畫面太久沒收到東西會自己收掉，這是保險）
    @Volatile private var lastCap: String? = null
    @Volatile private var shown = false
    private var lastNote = ""

    private fun note(s: String) {
        if (s != lastNote) {
            lastNote = s
            DiagLog.add("小幫手畫面", s)
        }
    }

    @Synchronized
    fun start() {
        if (running || !Prefs.helperDraw) return
        running = true
        val my = ++gen
        Thread { acceptLoop(my) }.apply { isDaemon = true; name = "helper-link-$my"; start() }
        Thread { beatLoop(my) }.apply { isDaemon = true; name = "helper-beat-$my"; start() }
        Thread { snapLoop(my) }.apply { isDaemon = true; name = "helper-snap-$my"; start() }
    }

    // 0.60.0 鏡片截圖：請小幫手把它現在畫在鏡片上的畫面原樣傳回來，存成 lens-shot.png（跟診斷紀錄同一個資料夾）。
    // 怎麼觸發：那個資料夾裡出現 snap.req 這個檔（G14 的守門程式放的），每秒看一次，看到就刪掉、去要一張。
    // 只有小幫手自己畫的東西，不是整個眼鏡的螢幕。
    @Volatile var filesDir: java.io.File? = null
    @Volatile var appCtx: android.content.Context? = null
    @Volatile private var helperUpdating = false

    fun requestSnap(): Boolean {
        if (out == null) { DiagLog.add("鏡片截圖", "要截圖，但小幫手沒連上"); return false }
        send("SNAP")
        return true
    }

    private fun snapLoop(my: Int) {
        while (alive(my)) {
            try { Thread.sleep(1000) } catch (_: Throwable) { return }
            val d = filesDir ?: continue
            try {
                val f = java.io.File(d, "snap.req")
                if (f.exists()) {
                    f.delete()
                    DiagLog.add("鏡片截圖", "收到截圖要求，跟小幫手要一張")
                    if (canGhost() && Prefs.ghostDemo != "1227") {
                        Prefs.ghostDemo = "1227"
                        DiagLog.add("小幽靈", "示範一次，順便截下來看畫得對不對")
                        ghost(true, 6_000L)
                        Thread.sleep(1_150L)
                    }
                    requestSnap()
                }
                // 0.64.0 更新小幫手：出現 helper.req（裡面只有一個數字＝probe 編號，G14 的守門程式放的）就去更新，
                // 結果寫在 helper-result.txt。一次只跑一個。
                val h = java.io.File(d, "helper.req")
                if (h.exists()) {
                    val txt = try { h.readText().trim() } catch (_: Throwable) { "" }
                    h.delete()
                    val n = if (txt.length in 1..6 && txt.all { it in '0'..'9' }) txt.toInt() else -1
                    val c = appCtx
                    if (n <= 0 || c == null) DiagLog.add("更新小幫手", "收到要求但內容不對（${txt.take(20)}），不做")
                    else if (helperUpdating) DiagLog.add("更新小幫手", "上一個更新還在跑，這個不做")
                    else {
                        helperUpdating = true
                        DiagLog.add("更新小幫手", "收到要求：probe-$n，開始")
                        Thread({
                            val res = try { Temple.updateHelper(c, n) } catch (t: Throwable) { "更新小幫手：probe-$n\n結果：FAIL\n原因：${t.javaClass.simpleName}\n" }
                            try {
                                val tmp = java.io.File(d, "helper-result.tmp")
                                tmp.writeText(res)
                                val dst = java.io.File(d, "helper-result.txt")
                                if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst) }
                            } catch (_: Throwable) {}
                            res.lines().filter { it.isNotBlank() }.forEach { DiagLog.add("更新小幫手", it.take(500)) }
                            helperUpdating = false
                        }, "helper-update").apply { isDaemon = true }.start()
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun gotSnap(l: String) {
        val w = l.split(' ')
        val d = filesDir
        if (w.size < 3 || d == null) {
            // 0.62.0：小幫手沒有畫面（多半是點三下退到 Rokid 那邊）→ 改用無線偵錯叫眼鏡截整個螢幕，Rokid 的畫面也拍得到。
            val c = appCtx
            if (d == null || c == null) { DiagLog.add("鏡片截圖", "小幫手回：${l.take(60)}（沒有圖）"); return }
            DiagLog.add("鏡片截圖", "小幫手現在沒有畫面（${l.take(30)}），改用無線偵錯截整個眼鏡螢幕")
            Thread({
                val t0 = System.currentTimeMillis()
                val (png, why) = Temple.screencap(c)
                val took = System.currentTimeMillis() - t0
                if (png == null) DiagLog.add("鏡片截圖", "無線偵錯那條也沒截到（${took} 毫秒）：$why")
                else try {
                    val tmp = java.io.File(d, "lens-shot.tmp")
                    tmp.writeBytes(png)
                    val dst = java.io.File(d, "lens-shot.png")
                    if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst) }
                    DiagLog.add("鏡片截圖", "用無線偵錯截到整個眼鏡螢幕，存好了：${png.size} 位元組，花 ${took} 毫秒")
                } catch (e: Throwable) {
                    DiagLog.add("鏡片截圖", "圖存不起來：${e.javaClass.simpleName}")
                }
            }, "lens-screencap").apply { isDaemon = true }.start()
            return
        }
        try {
            val png = android.util.Base64.decode(w[2], android.util.Base64.NO_WRAP)
            val tmp = java.io.File(d, "lens-shot.tmp")
            tmp.writeBytes(png)
            val dst = java.io.File(d, "lens-shot.png")
            if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst) }
            DiagLog.add("鏡片截圖", "存好了：${w[1]}，${png.size} 位元組")
        } catch (e: Throwable) {
            DiagLog.add("鏡片截圖", "圖存不起來：${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        gen++
        val o = out
        // 先請它把畫面收起來，再關線
        Thread {
            try { if (o != null) synchronized(o) { o.write("HIDE\n".toByteArray()); o.flush() } } catch (_: Throwable) {}
            try { sock?.close() } catch (_: Throwable) {}
            try { server?.close() } catch (_: Throwable) {}
        }.start()
        lastCap = null
        shown = false
        setConnected(false)
    }

    fun restart() {
        stop()
        if (Prefs.helperDraw) Thread {
            try { Thread.sleep(1200) } catch (_: Throwable) {}
            start()
        }.start()
    }

    private fun alive(my: Int) = running && gen == my

    private fun setConnected(v: Boolean) {
        if (connected == v) return
        connected = v
        try { onState?.invoke() } catch (_: Throwable) {}
    }

    /** 0.86.3：請小幫手自己打開配對碼那一頁。小幫手 0.37.1 以上才認得。 */
    fun pair(): Boolean { if (!connected) return false; send("PAIR"); return true }

    /** 0.95.3：Rokid 的訊息框這次會放幾毫秒，告訴小幫手，才知道什麼時候把鏡片拿回來。 */
    fun boxTime(ms: Long) = send("BOX ON $ms")

    private fun send(line: String) {
        val o = out ?: return
        sender.execute {
            try {
                synchronized(o) { o.write((line + "\n").toByteArray(Charsets.UTF_8)); o.flush() }
            } catch (_: Throwable) {
            }
        }
    }

    // 0.58.0 整張圖：圖還在鏡片上的時候，字幕先不送（送了就把圖蓋掉）。
    @Volatile private var imgUntil = 0L
    fun imageLive() = System.currentTimeMillis() < imgUntil

    /** 把一張圖（PNG 的位元組）整張畫上鏡片，留 ms 毫秒。小幫手沒連上就回 false。 */
    fun showImage(bytes: ByteArray, ms: Long): Boolean {
        val o = out ?: return false
        imgUntil = System.currentTimeMillis() + ms
        shown = true
        lastCap = null   // 圖收掉之後，字幕一定要重送一次
        showSeq++
        sender.execute {
            try {
                synchronized(o) {
                    o.write(("IMG " + (ms + 1500L) + " 1 " + bytes.size + "\n").toByteArray(Charsets.UTF_8))
                    o.write(bytes)
                    o.flush()
                }
            } catch (_: Throwable) {
            }
        }
        return true
    }

    fun endImage() { imgUntil = 0L }

    /** 0.69.0：請小幫手打開（OPEN）／關掉（CLOSE）Rokid 自己的拍照頁。 */
    fun camera(what: String) = send("CAM $what")

    // 0.73.0：人退到 Rokid 那邊的時候，請小幫手自己聽「回 Claude」這一句（JJ 12-26 10:49 想到的）。
    // 0.72.0 量過：Claude 的語音還連著（靜音），小幫手一樣收得到他的聲音。
    // 聽跟認都在眼鏡裡，聲音不存、不送過來；送過來的只有「聽到了」。一回來就叫它關掉麥克風。
    @Volatile var onEar: (() -> Unit)? = null
    /** 0.75.0：小幫手聽到「收音」（0.27.0 起）。 */
    @Volatile var onRec: (() -> Unit)? = null
    /** 現在要不要小幫手聽：人在 Rokid 那邊，或 JJ 說了「靜音」。小幫手重新連上的時候用。 */
    @Volatile var wantEar: () -> Boolean = { GlassesLink.parked }
    /** 0.79.0：小幫手聽到其他口令（0.31.0 起）：mute、show、hide、pocket、leave。 */
    @Volatile var onCmd: ((String) -> Unit)? = null
    fun canHearCmd() = out != null && helperAtLeast(0, 31)
    /** 0.80.0：小幫手會畫「只留眼鏡電量」那一種（0.32.0 起）。 */
    fun canRest() = helperAtLeast(0, 32)
    /** 0.99.0：聽得到「送出」「不要」（0.43.0 起）。 */
    fun canHearSend() = out != null && helperAtLeast(0, 43)
    fun canHearRec() = out != null && helperAtLeast(0, 27)
    /** 0.99.15：會畫小幽靈「我在聽」（0.44.0 起）。ms 是最多留多久，手機會提早叫它走。 */
    fun canGhost() = out != null && helperAtLeast(0, 44) && !imageLive()
    fun ghost(on: Boolean, ms: Long = 0L) =
        if (on) send("GHOST ON $ms " + android.util.Base64.encodeToString("我在聽".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)) else send("GHOST OFF")
    /** 0.99.62：ChatGPT 接好了，出來的是小機器人「ChatGPT 在聽」（小幫手 0.55.0 起）。 */
    fun canRobot() = canGhost() && helperAtLeast(0, 55)
    fun robot(ms: Long, who: String) = send("GHOST ON $ms " + android.util.Base64.encodeToString("$who 在聽".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) + " 0/0 ROBOT")
    /** 0.99.17：練習、測試的那一頁：上面小字、下面大字、一排點（0.46.0 起）。 */
    fun canTeach() = out != null && helperAtLeast(0, 46)
    fun ghostPage(top: String, big: String, done: Int, all: Int, ms: Long, robot: Boolean = false) {
        if (!canTeach() || imageLive()) return
        send("GHOST ON $ms " + android.util.Base64.encodeToString((top + "\n" + big).toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP) + " $done/$all" + (if (robot) " ROBOT" else ""))
    }
    /** 0.99.18：把 JJ 同意加的唸法整份送過去（0.47.0 起）。剛連上、或有變的時候送。 */
    fun learn() {
        if (out == null || !helperAtLeast(0, 47)) return
        send("LEARN " + android.util.Base64.encodeToString(Prefs.earLearned.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP))
    }
    /** 練習、測試：聽到的每一句只送「音」回來，不當口令。做完由 ear() 換回平常的樣子。 */
    fun earTeach(keep: Boolean) { earOn = true; send((if (keep) "EAR TEACH KEEP" else "EAR TEACH ONLY") + (if (canCut()) " PAIR" else "")) }
    /** 0.99.26：小模型優先、小幫手優先可以選，練習的時候兩種同時切來比（小幫手 0.53.0 起）。 */
    fun canCut() = out != null && helperAtLeast(0, 53)
    /** 0.99.52：問眼鏡自己的音量；手機已經最大、眼鏡的通話音量沒跟上，小幫手就補到最大。 */
    fun vol(cur: Int, max: Int) { if (out != null && helperAtLeast(0, 54)) send("VOL $cur $max") }
    fun cut() { if (canCut()) send("EAR CUT ${Prefs.earCut}") }
    /** 0.99.24：即時看收音（小幫手 0.51.0 起）。 */
    fun canLive() = out != null && helperAtLeast(0, 51)
    fun earLive() { earOn = true; send("EAR TEACH LIVE" + (if (canCut()) " PAIR" else "")) }
    @Volatile var earOn = false
        private set
    fun canRestEar() = out != null && helperAtLeast(0, 34)

    private fun helperAtLeast(major: Int, minor: Int): Boolean {
        val m = Regex("helper (\\d+)\\.(\\d+)").find(helperInfo) ?: return false
        val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
        return a > major || (a == major && b >= minor)
    }

    // 0.99.23：JJ 選了第二個模型（1）或兩個都聽（2），小幫手把短句的聲音也送過來，由這裡決定要不要做。
    // 聲音只在記憶體裡過一下，不存、不上網。小幫手 0.50.0 起。
    private fun two() = Prefs.earModel != 0 && helperAtLeast(0, 50) && (appCtx?.let { Ear2.usable(it) } ?: false)
    @Volatile private var shared = false
    fun canPickModel() = out != null && helperAtLeast(0, 50)

    /** 告訴小幫手要不要送聲音。選好、剛連上、開始聽的時候都對一次。 */
    fun share(force: Boolean = false) {
        if (out == null || !helperAtLeast(0, 50)) return
        val want = two()
        if (want == shared && !force) return
        shared = want
        // 0.99.24：只選第二個的時候叫眼鏡完全不要跑模型（2），兩個都聽才兩邊都認（1）
        send("EAR SHARE ${if (!want) 0 else if (Prefs.earModel == 1 && helperAtLeast(0, 51)) 2 else 1}")
        Ear2.live = want && earOn
        val c = appCtx ?: return
        if (want && earOn) uiPost { Ear2.open(c) } else if (!want) uiPost { Ear2.later() }
    }
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private fun uiPost(f: () -> Unit) { ui.post(f) }

    private fun doCode(c: String) {
        if (!earOn || EarTeach.on) return
        EarCut.hit()
        try { when (c) { "hey" -> onEar?.invoke(); "rec" -> onRec?.invoke(); else -> onCmd?.invoke(c) } } catch (_: Throwable) {}
    }

    // 0.99.36：最近幾句不是口令的，只放在記憶體。他喊成功的時候，往回看八秒內有沒有前一次沒中的
    private val lately = ArrayDeque<Pair<Long, String>>()
    private fun back(code: String) {
        val t = System.currentTimeMillis()
        val l = lately.filter { t - it.first < 8_000L }.map { (((t - it.first) / 1000).toInt()).coerceAtLeast(1) to it.second }
        lately.clear()
        val c = appCtx ?: return
        if (l.isNotEmpty()) try { val n = EarLearn.before(c, code, l); DiagLog.add("聽一句", "喊成功之前八秒內有 ${l.size} 句沒中，留 $n 句問他") } catch (_: Throwable) {}
    }

    /** EAR2 哪一句 db= lens= ms= 聲音 [音]。哪一句＝眼鏡上的模型認的，沒認到是 - 。 */
    private fun gotEar2(l: String) {
        val p = l.split(' ', limit = 7)
        if (p.size < 7 || !earOn || EarTeach.on) return
        // ~＝眼鏡沒有認（只收音），long＝太長，只送了開頭
        val one = if (p[1] == "~" || p[1] == "long") "-" else p[1]
        val cut = p[1] == "long"; val id = p[4].substringAfter("id=", "").toIntOrNull()
        val info = "${p[2]} ${p[3]}" + (if (cut) " 太長只看開頭" else ""); val sound = p[6]
        val mode = Prefs.earModel
        // 兩個都聽：眼鏡上的已經認到，就不用等手機
        if (mode != 1 && one != "-") { DiagLog.add("聽一句", "眼鏡上的認到 $one $info $sound"); doCode(one); return }
        val pcm = try { android.util.Base64.decode(p[5], android.util.Base64.NO_WRAP) } catch (_: Throwable) { return }
        ui.post {
            appCtx?.let { if (!Ear2.opened && Ear2.usable(it)) Ear2.open(it) }
            Ear2.hear(pcm, 1_500L, cut) { r ->
                // 0.99.43：打好字停在 Messenger 等「送出」的時候，說「改成⋯」也要聽得到。只看開頭那兩個字，內容不記
                if (r != null && MsgDraft.staying && MsgSlots.isEdit(r)) { DiagLog.add("聽一句", "第二個模型認到「改成」 $info"); doCode("edit"); return@hear }
                val two = r?.let { Ear2.cmd(it) }?.takeIf { !cut || it == "msg" }
                // 0.99.49：12-28 17:35 他說「送出」，這個模型寫成音很像的字（shang chu），等了四十五秒回到 Claude 才送。
                // 停在 Messenger 等他的時候，整句就是那兩個很像的音也算，跟看字幕的時候同一個規矩
                if (r != null && two == null && !cut && MsgDraft.staying && MsgDraft.like(r)) { DiagLog.add("聽一句", "第二個模型認到 send $info（音很像，在等他說送出才算）[${Ear2.sound(r)}]"); doCode("send"); return@hear }
                // 只有認成口令的才寫聽到的字；傳訊息的內容不寫；別的話一個字都不記
                val words = if (r == null || two == null || two == "msg") "" else " [${Ear2.face(r)}]"
                when {
                    r == null -> { if (one != "-") { DiagLog.add("聽一句", "第二個模型沒有回答，用眼鏡上的：$one $info $sound"); doCode(one) }
                        else if (id != null && !cut) { DiagLog.add("聽一句", "第二個模型沒有回答，叫眼鏡自己認這一句 $info"); send("EAR SELF $id") }
                        else DiagLog.add("聽一句", "第二個模型沒有回答 $info") }
                    two != null -> { if (two != "msg") back(two); DiagLog.add("聽一句", "第二個模型認到 $two $info ${Ear2.ms} 毫秒${if (Ear2.trimmed) "，切掉旁邊的才認" else ""}$words" + (if (one == two) "" else "（眼鏡上的：${if (one == "-") "沒認到" else one}）")); doCode(two) }
                    one != "-" -> DiagLog.add("聽一句", "眼鏡上的認成 $one，第二個說不是口令，不做 $info $sound")
                    mode == 1 && r != null -> { val n = Ear2.near(r); if (!cut) { lately.addLast(System.currentTimeMillis() to r); while (lately.size > 4) lately.removeFirst() }
                        if (n != null) try { Ear2.codeOf(n)?.let { EarLearn.near2(it, r) } } catch (_: Throwable) {}
                        DiagLog.add("聽一句", "送來一段，不是口令 $info" + (if (n == null) "" else "，很像「$n」[${Ear2.sound(r)}]${if (n == "Hey Claude") "（留著問他）" else ""}")) }
                    sound != "[]" -> { DiagLog.add("聽一句", "near $info $sound"); try { EarLearn.near(sound.trim('[', ']')) } catch (_: Throwable) {} }
                }
            }
        }
    }

    fun ear(on: Boolean) {
        if (EarTeach.on) return        // 練習中：別的流程不要去開關它，做完會照當時的狀況恢復
        if (on) {
            if (out == null || !helperAtLeast(0, 25)) { DiagLog.add("聽一句", "小幫手沒連上或太舊，這次只能連點三下回來"); return }
            earOn = true
            share()
            Ear2.live = shared
            if (shared) appCtx?.let { c -> uiPost { Ear2.open(c) } }
            send("EAR ON")
        } else if (earOn) {
            earOn = false
            Ear2.live = false
            send("EAR OFF")
            if (shared) uiPost { if (!earOn) Ear2.later() }
        }
    }

    private fun gotEar(l: String) {
        if (EarTeach.on) { if (!l.startsWith("teach")) DiagLog.add("聽一句", l.take(160)); EarTeach.heard(l); return }
        DiagLog.add("聽一句", l.take(240))
        try { if (l.startsWith("on ")) EarCut.begin() else if (l.startsWith("stat ") || l.startsWith("off ")) EarCut.stat(l) } catch (_: Throwable) {}
        if (l.startsWith("near ")) try { EarLearn.near(l.substringAfter('[', "").substringBeforeLast(']')) } catch (_: Throwable) {}
        // 小幫手自己停了（聽滿一小時、或麥克風出錯）：記下來，還需要聽的話 awayTick 會再叫它
        if (l.startsWith("limit") || l.startsWith("ERR")) earOn = false
        if (earOn && (l.startsWith("hit") || l.startsWith("cmd ") || l.startsWith("rec"))) EarCut.hit()
        if (l.startsWith("hit") && earOn) try { onEar?.invoke() } catch (_: Throwable) {}
        if (l.startsWith("cmd ") && earOn) try { onCmd?.invoke(l.substring(4).substringBefore(' ')) } catch (_: Throwable) {}
        if (l.startsWith("rec") && earOn) try { onRec?.invoke() } catch (_: Throwable) {}
    }

    /** 顯示字幕畫面。json 是小幫手看得懂的那幾個欄位。內容沒變就不重送。 */
    fun show(json: String, blank: Boolean = false) {
        if (imageLive()) return
        val b64 = android.util.Base64.encodeToString(json.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        if (shown && b64 == lastCap) return
        // 從「沒畫面或全黑」變成「有字」的那一下，把鏡片叫醒；全黑的畫面不叫醒
        val wake = if (!blank && (!shown || lastBlank)) 1 else 0
        lastBlank = blank
        lastCap = b64
        shown = true
        send("CAP 60000 $wake $b64")
        if (wake == 1) {
            // 12-24 量到：連點三下回來時，前兩下會被眼鏡當成「返回」，在 Rokid 桌面上按返回鏡片會熄掉，
            // 剛好跟我們把畫面叫出來撞在一起，結果字幕畫了、鏡片卻是暗的，要再碰一下才看得到。
            // 所以畫面剛出來的頭兩秒，再叫醒兩次；順便問一聲鏡片現在亮不亮，寫進紀錄。
            val my = ++showSeq
            for (delay in longArrayOf(700L, 1700L)) timer.schedule({
                if (shown && showSeq == my) {
                    lastCap?.let { send("CAP 60000 1 $it") }
                    send("STAT")
                }
            }, delay, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    @Volatile private var showSeq = 0
    @Volatile private var lastBlank = false
    private var lastStat = ""
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "helper-timer").apply { isDaemon = true } }

    /** 把小幫手的畫面收起來（鏡片還給 Rokid，鏡腿的鍵也不再攔）。 */
    fun hide() {
        imgUntil = 0L
        if (!shown) return
        shown = false
        showSeq++
        send("HIDE")
    }

    private fun isLocal(a: java.net.InetAddress) = a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress

    private fun acceptLoop(my: Int) {
        while (alive(my)) {
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PORT))
                server = ss
                note("在手機上開門等小幫手（$PORT）")
                while (alive(my)) {
                    val s = ss.accept()
                    if (!isLocal(s.inetAddress)) { try { s.close() } catch (_: Throwable) {}; continue }
                    // 一次只跟一個小幫手講話：新的連進來就換成新的（舊的那條多半是已經斷了還沒發現）
                    // 0.99.70：先換成新的、再關舊的。以前先關舊的，舊的那條收尾的時候會把剛連上的新的一起當成斷線
                    //（12-30 13:49:09.067 同一毫秒「連上了」跟「斷線了」），之後鏡片一直是官方那個舊樣子，點三下回來要三秒多才有畫面
                    synchronized(swap) { val old = sock; sock = s; out = null; try { old?.close() } catch (_: Throwable) {} }
                    Thread { session(s, my) }.apply { isDaemon = true; name = "helper-session" }.start()
                }
            } catch (t: Throwable) {
                if (alive(my)) note("開門失敗：${t.javaClass.simpleName} ${(t.message ?: "").take(60)}（Rokid 探測正在跑測試的話會佔用同一個門，測完就好）")
            } finally {
                try { ss?.close() } catch (_: Throwable) {}
            }
            if (alive(my)) try { Thread.sleep(5000) } catch (_: Throwable) { return }
        }
    }

    private val swap = Any()

    private fun session(s: Socket, my: Int) {
        try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = 40_000
            synchronized(swap) { if (sock !== s) return; out = s.getOutputStream() }
            val br = s.getInputStream().bufferedReader(Charsets.UTF_8)
            note("小幫手連上了（${s.inetAddress.hostAddress}）")
            if (connected) { try { onState?.invoke() } catch (_: Throwable) {} } else setConnected(true)      // 舊的還沒斷就換成新的：把現在的畫面再送一次
            // 剛連上：把現在該顯示的再送一次
            val cap = lastCap
            if (shown && cap != null) send("CAP 60000 1 $cap")
            while (alive(my) && sock === s) {
                val l = br.readLine() ?: break
                when {
                    l.startsWith("KEY ") -> {
                        val name = l.substring(4).substringBefore(' ')
                        try { onKey?.invoke(name) } catch (_: Throwable) {}
                    }
                    l.startsWith("STAT ") -> {
                        // 電量、記憶體會一直變，拿掉再比；鏡片亮不亮、畫面在不在有變才記
                        val key = l.substring(5).split(' ').filter { !it.startsWith("batt=") && !it.startsWith("mem=") }.joinToString(" ")
                        if (key != lastStat) { lastStat = key; DiagLog.add("小幫手畫面", "眼鏡的狀態：${l.substring(5).take(90)}") }
                    }
                    // 自動步驟的回報：「畫面上有：」後面是鏡片上的字（可能有備忘錄），不寫進紀錄；按鍵計數那種太吵，也不寫
                    l.startsWith("NOTE auto: 鏡腿：") || l.startsWith("NOTE auto: 鏡片連線") -> {}
                    l.startsWith("NOTE auto: ") -> DiagLog.add("小幫手畫面", "小幫手自動步驟：${l.substring(11).substringBefore("畫面上有").take(120)}")
                    l.startsWith("NOTE ") -> DiagLog.add("小幫手畫面", "小幫手回報：${l.substring(5).take(140)}")
                    l.startsWith("HELLO ") -> { helperInfo = l.substring(6).take(60); DiagLog.add("小幫手畫面", "小幫手：$helperInfo"); appCtx?.let { GlassBoot.check(it) }; learn(); cut(); shared = false; share(true); if (wantEar()) ear(true)
                        // 0.94.0（JJ 12-27 16:52「訊息傳來，螢幕暫時讓給 Rokid」）：Rokid 的訊息框跳出來就讓開，收掉就拿回來。只知道有沒有跳，不看內容
                        if (helperAtLeast(0, 37)) { send("BOX ON ${Prefs.boxMs}"); DiagLog.add("訊息框", "請小幫手開始看：有訊息框就讓開") }
                    }
                    l.startsWith("SNAP ") -> gotSnap(l)
                    l.startsWith("EAR ") -> gotEar(l.substring(4))
                    l.startsWith("EAR2 ") -> gotEar2(l)
                    l.startsWith("PCM ") -> EarTeach.clip(l.substring(4))
                    l.startsWith("LEARNED ") -> DiagLog.add("練習", "小幫手收到你錄過的唸法：${l.substring(8).take(20)} 種")
                    l.startsWith("WEAR ") -> {
                        val w = !l.startsWith("WEAR 0")
                        if (w != RestEar.worn) { RestEar.worn = w; DiagLog.add("小幫手畫面", if (w) "眼鏡戴上了" else "眼鏡拿下來了") }
                    }
                    l.startsWith("MSG ") -> {
                        val on = l.startsWith("MSG 1")
                        DiagLog.add("訊息框", if (on) "Rokid 的訊息框跳出來了，鏡片先讓開（${l.substring(6).take(40)}）" else "訊息框收掉了，鏡片拿回來（${l.substring(6).take(40)}）")
                        try { onBox?.invoke(on) } catch (_: Throwable) {}
                    }
                    l.startsWith("CAM ") -> try { onCam?.invoke(l.substring(4)) } catch (_: Throwable) {}
                    l.startsWith("GOTIMG ") -> DiagLog.add("小幫手畫面", "小幫手收到圖了：${l.substring(7).take(80)}")
                    l.startsWith("SHOWN image") -> DiagLog.add("小幫手畫面", "小幫手把圖畫上鏡片了：${l.substring(6).take(110)}")
                    l.startsWith("HIDDEN triple-tap") -> { imgUntil = 0L; shown = false; DiagLog.add("小幫手畫面", "小幫手那邊也認到連點三下，自己把畫面收了（${l.substring(7).take(40)}）"); try { onTriple?.invoke() } catch (_: Throwable) {} }
                    l.startsWith("TRIPLE ") -> try { onBack?.invoke(l.substring(7).take(40)) } catch (_: Throwable) {}
                    l.startsWith("HIDDEN timeout") -> shown = false
                    l.startsWith("ERR") -> DiagLog.add("小幫手畫面", "小幫手回報：${l.take(120)}")
                }
            }
        } catch (_: Throwable) {
        } finally {
            synchronized(swap) {
                if (sock === s) {
                    out = null
                    sock = null
                    shown = false
                    note("小幫手斷線了")
                    setConnected(false)
                }
            }
            try { s.close() } catch (_: Throwable) {}
        }
    }

    /** 每 12 秒：畫面開著就把內容重送一次（讓它不要自己收掉），沒開著就問一聲「還在嗎」。 */
    private fun beatLoop(my: Int) {
        var n = 0
        while (alive(my)) {
            try { Thread.sleep(12_000) } catch (_: Throwable) { return }
            if (!alive(my) || out == null) continue
            if (!connected) { DiagLog.add("小幫手畫面", "明明連著卻記成斷線，改回來"); setConnected(true) }
            val cap = lastCap
            if (shown && cap != null) { send("CAP 60000 0 $cap"); send("STAT") } else send("PING ${n++}")
        }
    }
}
