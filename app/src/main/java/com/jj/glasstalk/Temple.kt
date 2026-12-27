package com.jj.glasstalk

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 鏡腿操作：手機用無線偵錯連進眼鏡，一直聽鏡腿觸控板送出的按鍵（點一下、滑一下），轉給鏡像去用。
 *
 * 只做三件事：確認對方是 Rokid 眼鏡、聽按鍵的名稱、斷了就重連。不讀眼鏡畫面、不改眼鏡上任何東西。
 * 只連區域網路裡的位址。眼鏡的無線偵錯沒開的時候，這裡就只是每隔一陣子找一次，找不到就算了。
 */
object Temple {
    @Volatile var onKey: ((String) -> Unit)? = null
    /** 連上或斷開的時候叫一聲，鏡片上的記號跟著亮或熄。 */
    @Volatile var onState: (() -> Unit)? = null
    @Volatile var connected = false
        private set

    private fun setConnected(v: Boolean) {
        if (connected == v) return
        connected = v
        try { onState?.invoke() } catch (_: Throwable) {}
    }
    @Volatile private var running = false
    private var thread: Thread? = null
    private var lastNote = ""

    private fun note(s: String) {
        if (s != lastNote) {
            lastNote = s
            DiagLog.add("鏡腿", s)
        }
    }

    // 每啟動一次就換一個號碼。舊的那一條看到號碼不是自己的就收工。
    // 上一版沒有這個：按一次設定的「儲存」就多一條在跑，兩三條搶同一條連線，
    // 互相把對方踢掉，所以紀錄裡每二十幾秒就斷一次、還誤報「連到的不是 Rokid 眼鏡」，那段時間點鏡腿就沒反應。
    @Volatile private var gen = 0

    @Synchronized
    fun start(ctx: Context) {
        if (running || !Prefs.templeOn) return
        running = true
        val my = ++gen
        val app = ctx.applicationContext
        thread = Thread { loop(app, my) }.apply { isDaemon = true; name = "temple-$my"; start() }
        Thread { udpLoop(app, my) }.apply { isDaemon = true; name = "temple-udp-$my"; start() }
        Thread { pairLoop(app, my) }.apply { isDaemon = true; name = "temple-pair-$my"; start() }
    }

    // ───────── 第二條路：眼鏡上的「設定小幫手」直接把鏡腿按鍵廣播過來 ─────────
    // 這條路不用無線偵錯、不用填位址。小幫手每 10 秒報一次「我在」，35 秒沒聽到就當它不在。
    // 只收區域網路位址來的、開頭是 GT1 的短訊息，內容只會是鍵名。
    private const val UDP_PORT = 47812
    @Volatile private var udpBeatAt = 0L
    @Volatile private var adbUp = false
    @Volatile private var udpSock: java.net.DatagramSocket? = null
    private var lastKey = ""
    private var lastKeyAt = 0L
    private val lastAtByKey = HashMap<String, Long>()
    private var lastKeySrc = ""

    private fun udpAlive() = System.currentTimeMillis() - udpBeatAt < 35_000L

    private fun refresh() = setConnected(adbUp || udpAlive())

    /** 第三條路：小幫手的畫面開著時，鍵從「小幫手畫面」那條線送回來。一樣走去重複，再交給同一個處理。 */
    fun fromHelperLink(key: String) = deliver(key, "小幫手畫面")

    /** 兩條路可能同時開著，同一下會收到兩次：不同來源、同一個鍵、0.25 秒內的第二次不算。 */
    @Synchronized
    private fun deliver(key: String, src: String) {
        val now = System.currentTimeMillis()
        // 同一個鍵在 90 毫秒內又來一次，一定是同一下被送了好幾份，不是你又碰了一次（人連點再快也要一百多毫秒）。
        // 12-23 量到的：眼鏡上的小幫手會把同一下往兩三個位址各送一份，加上無線偵錯那條路的一份，
        // 一下就變成三份、間隔只有幾毫秒，結果「碰一下」直接被數成「連點三下」，鏡片一直亂切。
        // 以前只擋「不同來源」的重複，同一條路自己送來的重複沒擋到。
        // 同一下觸碰會從好幾條路各進來一份。要「每個鍵各記各的時間」：
        // 只記最後一個鍵的話，中間夾了別的鍵（例如 碰一下、點、再來一份碰一下），重複的那份就漏過去，兩下會被算成三下。
        val prev = lastAtByKey[key] ?: 0L
        if (now - prev < 90L) return
        lastAtByKey[key] = now
        lastKey = key; lastKeyAt = now; lastKeySrc = src
        try { onKey?.invoke(key) } catch (_: Throwable) {}
    }

    private fun udpLoop(ctx: Context, my: Int) {
        var lock: android.net.wifi.WifiManager.MulticastLock? = null
        try {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            lock = wm?.createMulticastLock("glasstalk-temple")?.apply { setReferenceCounted(false); acquire() }
        } catch (_: Throwable) {
        }
        var noted = false
        while (alive(my)) {
            try {
                val sock = java.net.DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 5000
                    bind(java.net.InetSocketAddress(UDP_PORT))
                }
                udpSock = sock
                val buf = ByteArray(64)
                while (alive(my)) {
                    val pkt = java.net.DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                    } catch (_: java.net.SocketTimeoutException) {
                        refresh()
                        if (noted && !udpAlive()) { noted = false; note("小幫手那條路沒聲音了（眼鏡關機、換網路，或小幫手沒開）") }
                        continue
                    }
                    val from = pkt.address?.hostAddress ?: continue
                    if (!isLocal(from)) continue
                    val msg = String(pkt.data, 0, pkt.length, Charsets.US_ASCII).trim()
                    if (!msg.startsWith("GT1 ")) continue
                    // 「GT1 P 連線埠」：眼鏡上的小幫手報來的無線偵錯連線埠（眼鏡每次重開機都會換）。
                    // 跟設定裡存的不一樣就自動改掉，你就不用再去眼鏡上看、再手動填。這一則不算「鏡腿那條路有聲音」。
                    if (msg.startsWith("GT1 P ")) {
                        val port = msg.substring(6).trim().toIntOrNull()
                        if (port != null && port in 1024..65535) {
                            val want = "$from:$port"
                            if (Prefs.templeHost != want) {
                                val old = Prefs.templeHost
                                Prefs.templeHost = want
                                DiagLog.add("鏡腿", "眼鏡的小幫手報來新的無線偵錯位址 $want（原本是 ${old.ifBlank { "空的" }}），已自動改好")
                            }
                        }
                        continue
                    }
                    udpBeatAt = System.currentTimeMillis()
                    if (!noted) { noted = true; note("收到眼鏡上小幫手的訊號：鏡腿可以用了（不靠無線偵錯）") }
                    refresh()
                    if (msg.startsWith("GT1 K ")) {
                        val k = msg.substring(6).trim()
                        if (k.matches(Regex("KEY_[A-Z0-9_]{1,20}"))) deliver(k, "udp")
                    }
                }
                try { sock.close() } catch (_: Throwable) {}
            } catch (t: Throwable) {
                if (alive(my)) { note("收小幫手訊號的那條路開不起來：${t.javaClass.simpleName}"); sleep(15_000L) }
            }
        }
        try { udpSock?.close() } catch (_: Throwable) {}
        try { lock?.release() } catch (_: Throwable) {}
    }

    // ───────── 0.86.0：眼鏡不認得手機了，手機這一半的配對自己做 ─────────
    // 12-27 早上眼鏡忽然不認得手機（要重新配對），原本要 JJ 在手機開「Rokid 探測」按「自動配對」、兩分鐘內再去眼鏡上點。
    // 現在連線時眼鏡一說「要先配對」，這裡就一直等：他只要在眼鏡的「設定小幫手」點有星號的那一行，小幫手讀到碼，這裡馬上拿來配。
    // 配對碼只跟眼鏡自己的小幫手拿（區域網路、就是鏡腿那條線的那一台），用過就作廢，也不寫進紀錄。他沒去點，就什麼都不會發生。
    @Volatile var needPair = false
        private set

    /** 他說了「配對眼鏡」：就算還沒被拒絕過，也開始等配對碼。 */
    fun expectPair() { needPair = true }

    private fun asksPair(t: Throwable?): Boolean {
        var e = t
        while (e != null) { if (e.javaClass.simpleName == "AdbPairingRequiredException") return true; e = e.cause }
        return false
    }

    private fun sawError(t: Throwable) {
        var e: Throwable? = t
        while (e != null) {
            if (e.javaClass.simpleName == "AdbPairingRequiredException") {
                if (!needPair) { needPair = true; DiagLog.add("配對", "眼鏡不認得這支手機了，等他在眼鏡的「設定小幫手」點星號那一行") }
                return
            }
            e = e.cause
        }
    }

    private fun connectTo(d: TempleAdb, host: String, port: Int): Boolean =
        try { d.connect(host, port).also { if (it) needPair = false } } catch (t: Throwable) { sawError(t); false }

    private fun pairLoop(ctx: Context, my: Int) {
        while (alive(my)) {
            if (!needPair) { sleep(3_000L); continue }
            val host = Prefs.templeHost.substringBeforeLast(':').trim()
            if (!isLocal(host)) { sleep(5_000L); continue }
            val line = try {
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress(host, 47811), 700)
                    s.soTimeout = 800
                    s.getInputStream().bufferedReader().readLine() ?: ""
                }
            } catch (_: Throwable) { "" }
            val m = Regex("^(\\d{6}) (\\d{4,5})$").find(line.trim())
            if (m == null) { sleep(1_000L); continue }
            val port = m.groupValues[2].toInt()
            DiagLog.add("配對", "拿到眼鏡的配對碼了，正在配對")
            val res = synchronized(capLock) {
                try {
                    if (!importKey(ctx)) "沒有金鑰"
                    else if ((adb ?: TempleAdb.get(ctx).also { adb = it }).pair(host, port, m.groupValues[1])) "" else "眼鏡沒接受"
                } catch (t: Throwable) { "${t.javaClass.simpleName} ${(t.message ?: "").take(80)}" }
            }
            if (res.isEmpty()) needPair = false
            DiagLog.add("配對", if (res.isEmpty()) "配對成功，眼鏡認得手機了" else "沒配成：$res。再點一次星號那一行就會再試")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try { android.widget.Toast.makeText(ctx, if (res.isEmpty()) "眼鏡配對成功" else "眼鏡沒配成，再點一次星號那一行", android.widget.Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
            }
        }
    }

    private fun alive(my: Int) = running && gen == my

    @Synchronized
    fun stop() {
        running = false
        gen++
        adbUp = false
        udpBeatAt = 0L
        Thread { try { udpSock?.close() } catch (_: Throwable) {} }.start()
        setConnected(false)
        try { thread?.interrupt() } catch (_: Throwable) {}
        thread = null
        Thread { try { adb?.disconnect() } catch (_: Throwable) {} }.start()
    }

    fun restart(ctx: Context) {
        stop()
        if (MirrorState.active) {
            Thread {
                try { Thread.sleep(1500) } catch (_: Throwable) {}
                start(ctx)
            }.start()
        }
    }

    @Volatile private var adb: TempleAdb? = null

    /** 借用「Rokid 探測」配對時的那把金鑰（用 root 讀出來，存一份到自己的私有資料夾）。只做一次。 */
    private fun importKey(ctx: Context): Boolean {
        val kf = File(ctx.filesDir, "wadb.key")
        val cf = File(ctx.filesDir, "wadb.crt")
        if (kf.length() > 100 && cf.length() > 100) return true
        // 上一版讀到的是空的。原因：App 叫出來的 root 預設只看得到「這個 App 自己看得到的資料夾」，
        // 別的 App（探測）的資料夾在它眼裡是不存在的。要請 root 改用整台手機的視角去讀，所以下面幾種叫法輪流試。
        val dir = "/data/user/0/com.jj.rokidprobe/files"
        val ways = listOf(
            listOf("su", "-mm", "-c"),
            listOf("su", "--mount-master", "-c"),
            listOf("su", "-c", "nsenter -t 1 -m --"),
            listOf("su", "-c")
        )
        var why = ""
        for (w in ways) {
            try {
                fun read(name: String): ByteArray {
                    val cmd = if (w.size == 3 && w[2] != "-c") w.take(2) + listOf(w[2] + " cat $dir/$name") else w + listOf("cat $dir/$name")
                    val p = ProcessBuilder(cmd).start()
                    val errT = Thread { try { why = p.errorStream.bufferedReader().readText().take(80).replace('\n', ' ') } catch (_: Throwable) {} }
                    errT.start()
                    val out = p.inputStream.readBytes()
                    p.waitFor()
                    errT.join(500)
                    return out
                }
                val k = read("wadb.key")
                if (k.size < 100) continue
                val c = read("wadb.crt")
                if (c.size < 100) continue
                kf.writeBytes(k)
                cf.writeBytes(c)
                note("已借用「Rokid 探測」跟眼鏡的配對")
                return true
            } catch (t: Throwable) {
                why = t.javaClass.simpleName
            }
        }
        note("借不到配對：讀不到「Rokid 探測」的配對資料（$why）")
        return false
    }

    /** 在區域網路裡找開著無線偵錯的裝置，回傳「位址:連線埠」清單。 */
    private fun discover(ctx: Context): List<String> {
        val found = CopyOnWriteArrayList<String>()
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return found
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String?) {}
            override fun onDiscoveryStopped(t: String?) {}
            override fun onStartDiscoveryFailed(t: String?, e: Int) {}
            override fun onStopDiscoveryFailed(t: String?, e: Int) {}
            override fun onServiceLost(i: NsdServiceInfo?) {}
            override fun onServiceFound(i: NsdServiceInfo?) {
                if (i == null) return
                try {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(i, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo?, e: Int) {}
                        override fun onServiceResolved(s: NsdServiceInfo?) {
                            @Suppress("DEPRECATION")
                            val h = s?.host?.hostAddress ?: return
                            if (isLocal(h)) found.addIfAbsent("$h:${s.port}")
                        }
                    })
                } catch (_: Throwable) {
                }
            }
        }
        try {
            nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            Thread.sleep(5000)
        } catch (_: Throwable) {
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Throwable) {}
        }
        return found
    }

    /** 只連自己區域網路裡的位址（192.168.x.x、10.x.x.x、172.16–31.x.x）。 */
    private fun isLocal(h: String): Boolean {
        val p = h.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31)
    }

    /** 送一個短指令、拿回它的回應（最多等幾秒）。指令只能是英文和數字。 */
    private fun ask(d: TempleAdb, cmd: String, timeoutMs: Long): String {
        val mark = "__END${System.nanoTime()}__"
        val sb = StringBuilder()
        val t = Thread {
            try {
                d.openStream("shell:$cmd; echo $mark").use { st ->
                    val ins = st.openInputStream()
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        sb.append(String(buf, 0, n, Charsets.ISO_8859_1))
                        val i = sb.lastIndexOf(mark)
                        if (i > 0 && (sb[i - 1] == '\n' || sb[i - 1] == '\r')) break
                    }
                }
            } catch (_: Throwable) {
            }
        }
        t.start()
        t.join(timeoutMs)
        return sb.toString().substringBeforeLast(mark).substringAfter(mark).trim()
    }

    // 0.62.0：用無線偵錯叫眼鏡自己截一張「整個螢幕」的圖。
    // 小幫手那條截圖只拍得到我們自己畫的；退到 Rokid 那邊（點三下）時我們沒有畫面，要看 Rokid 的畫面只能靠這條。
    // 要眼鏡的無線偵錯開著，而且探測跟眼鏡配對過（用的是同一把金鑰，不另外配）。不要在主執行緒叫。
    private val capLock = Any()

    fun screencap(ctx: Context): Pair<ByteArray?, String> = synchronized(capLock) {
        try {
            if (!importKey(ctx)) return@synchronized Pair(null, "沒有無線偵錯的金鑰（探測還沒跟眼鏡配對過）")
            val d = adb ?: TempleAdb.get(ctx).also { adb = it }
            var mine = false
            if (!adbUp) {
                val t = Prefs.templeHost.takeIf { it.contains(':') } ?: Prefs.templeLast.takeIf { it.contains(':') }
                    ?: return@synchronized Pair(null, "不知道眼鏡無線偵錯的位址")
                val host = t.substringBeforeLast(':').trim()
                val port = t.substringAfterLast(':').trim().toIntOrNull() ?: return@synchronized Pair(null, "位址看不懂：$t")
                if (!isLocal(host)) return@synchronized Pair(null, "位址不在區域網路裡，不連：$host")
                try { d.disconnect() } catch (_: Throwable) {}
                val ok = connectTo(d, host, port)
                if (!ok) return@synchronized Pair(null, "連不上眼鏡的無線偵錯（$t）。可能沒開，或位址換了")
                mine = true
            }
            val out = java.io.ByteArrayOutputStream()
            var err = ""
            val th = Thread {
                try {
                    d.openStream("exec:screencap -p").use { st ->
                        val ins = st.openInputStream()
                        val buf = ByteArray(16384)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            if (out.size() > 4_000_000) break
                        }
                    }
                } catch (e: Throwable) {
                    err = e.javaClass.simpleName
                }
            }
            th.start()
            th.join(12_000L)
            if (mine) try { d.disconnect() } catch (_: Throwable) {}
            val b = out.toByteArray()
            if (b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()) Pair(b, "")
            else Pair(null, "眼鏡沒回圖（收到 ${b.size} 位元組${if (err.isNotEmpty()) "，$err" else ""}）")
        } catch (e: Throwable) {
            Pair(null, e.javaClass.simpleName)
        }
    }

    // 0.69.2：在眼鏡上跑幾條「只看」的指令，把結果拿回來。指令都是程式裡寫死的（見 GlassBoot），不接受外面給的字。
    // 連線的做法跟 screencap 一樣：鏡腿那條線沒在用無線偵錯時才自己連，看完就放掉。不要在主執行緒叫。連不上就回 null。
    fun look(ctx: Context, cmds: List<String>): List<String>? = synchronized(capLock) {
        try {
            if (!importKey(ctx)) return@synchronized null
            val d = adb ?: TempleAdb.get(ctx).also { adb = it }
            val mine = !adbUp
            if (mine) {
                val t = Prefs.templeHost.takeIf { it.contains(':') } ?: Prefs.templeLast.takeIf { it.contains(':') } ?: return@synchronized null
                val host = t.substringBeforeLast(':').trim()
                val port = t.substringAfterLast(':').trim().toIntOrNull() ?: return@synchronized null
                if (!isLocal(host)) return@synchronized null
                try { d.disconnect() } catch (_: Throwable) {}
                val ok = connectTo(d, host, port)
                if (!ok) { DiagLog.add("重開機", "連不上眼鏡的無線偵錯，看不到原因"); return@synchronized null }
            }
            try {
                val brand = ask(d, "getprop ro.product.brand; getprop ro.product.model", 6_000L)
                if (!brand.contains("rokid", ignoreCase = true)) { DiagLog.add("重開機", "連到的不是 Rokid 眼鏡，不看"); return@synchronized null }
                cmds.map { c -> String(ask(d, c, 15_000L).toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8) }
            } finally {
                if (mine) try { d.disconnect() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 從眼鏡拿一個檔案（路徑寫死在 LensRec）。回傳拿到幾個位元組，拿不到是 -1。不要在主執行緒叫。 */
    fun fetch(ctx: Context, path: String, to: java.io.OutputStream): Long = synchronized(capLock) {
        try {
            if (!importKey(ctx)) return@synchronized -1L
            val d = adb ?: TempleAdb.get(ctx).also { adb = it }
            val mine = !adbUp
            if (mine) {
                val t = Prefs.templeHost.takeIf { it.contains(':') } ?: Prefs.templeLast.takeIf { it.contains(':') } ?: return@synchronized -1L
                val host = t.substringBeforeLast(':').trim()
                val port = t.substringAfterLast(':').trim().toIntOrNull() ?: return@synchronized -1L
                if (!isLocal(host)) return@synchronized -1L
                try { d.disconnect() } catch (_: Throwable) {}
                if (!connectTo(d, host, port)) return@synchronized -1L
            }
            try {
                val size = ask(d, "stat -c %s $path 2>/dev/null", 8_000L).trim().toLongOrNull() ?: return@synchronized -1L
                var got = 0L
                val w = Thread {
                    try {
                        d.openStream("exec:cat $path").use { st ->
                            val ins = st.openInputStream()
                            val buf = ByteArray(32768)
                            while (got < size) { val n = ins.read(buf); if (n < 0) break; to.write(buf, 0, n); got += n }
                        }
                    } catch (_: Throwable) {}
                }
                w.start(); w.join(120_000L)
                to.flush()
                if (got == size) got else -got
            } finally { if (mine) try { d.disconnect() } catch (_: Throwable) {} }
        } catch (_: Throwable) { -1L }
    }

    private val reKey = Regex("EV_KEY\\s+(KEY_[A-Z0-9_]+)\\s+DOWN")

    // 0.64.0：更新眼鏡上的小幫手，不用 JJ 動手（以前要他裝探測、再按「更新眼鏡上的小幫手」）。
    // 做的事跟探測那顆按鈕一模一樣：用無線偵錯把 GlassHelper.apk 送到眼鏡、pm install -r、給權限、把開機服務叫起來。
    // 小幫手的安裝檔只從 GlassTalk 自己程式庫的版本抓（probe-編號），別的地方的不裝；編號只能是數字。
    // 要眼鏡的無線偵錯開著，而且探測跟眼鏡配對過（用同一把金鑰）。不要在主執行緒叫。回傳一段給人看的結果。
    /**
     * 0.85.1：連不上的時候，講得出是哪一種連不上。以前只說「可能沒開，或位址換了」，12-27 早上眼鏡重開、新的埠也報來了還是連不上，才發現真正的原因被吞掉了。
     * 只看不改：敲敲看那個埠有沒有人應、手機走的是不是 VPN、網路上找得到哪幾個。
     */
    private fun whyNot(ctx: Context, host: String, port: Int, err: Throwable?): String {
        val sb = StringBuilder()
        val t0 = System.currentTimeMillis()
        val raw = try {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 3000); "有人應，手機這邊的位址 ${it.localAddress?.hostAddress}" }
        } catch (t: Throwable) { "${t.javaClass.simpleName} ${(t.message ?: "").take(80)}" }
        sb.append("敲門：$raw（${System.currentTimeMillis() - t0} 毫秒）")
        var e: Throwable? = err
        var i = 0
        while (e != null && i < 3) { sb.append("；${if (i == 0) "錯誤" else "起因"}：${e.javaClass.simpleName} ${(e.message ?: "").replace('\n', ' ').take(220)}"); e = e.cause; i++ }
        if (err == null) sb.append("；沒有丟出錯誤，只回說沒連上")
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val c = cm.getNetworkCapabilities(cm.activeNetwork)
            sb.append("；手機走 VPN=${c?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)}")
        } catch (_: Throwable) {}
        sb.append("；網路上找到：${try { discover(ctx).joinToString("、").ifEmpty { "沒有" } } catch (_: Throwable) { "?" }}")
        return sb.toString()
    }

    fun updateHelper(ctx: Context, n: Int): String = synchronized(capLock) {
        val sb = StringBuilder("更新小幫手：probe-$n\n")
        var stage = "下載"
        try {
            if (n !in 1..999_999) return@synchronized sb.append("結果：FAIL\n原因：編號不對\n").toString()
            val apk = fetchHelperApk(n) ?: return@synchronized sb.append("結果：FAIL\n原因：抓不到 probe-$n 的 GlassHelper.apk（沒這一版、或手機網路不通）\n").toString()
            sb.append("下載：${apk.size} 位元組\n")
            stage = "連眼鏡"
            if (!importKey(ctx)) return@synchronized sb.append("結果：FAIL\n原因：沒有無線偵錯的金鑰（探測還沒跟眼鏡配對過）\n").toString()
            val d = adb ?: TempleAdb.get(ctx).also { adb = it }
            val t = Prefs.templeHost.takeIf { it.contains(':') } ?: Prefs.templeLast.takeIf { it.contains(':') }
                ?: return@synchronized sb.append("結果：FAIL\n原因：不知道眼鏡無線偵錯的位址\n").toString()
            val host = t.substringBeforeLast(':').trim()
            val port = t.substringAfterLast(':').trim().toIntOrNull()
                ?: return@synchronized sb.append("結果：FAIL\n原因：位址看不懂：$t\n").toString()
            if (!isLocal(host)) return@synchronized sb.append("結果：FAIL\n原因：位址不在區域網路裡，不連：$host\n").toString()
            val mine = !adbUp
            var lastErr: Throwable? = null
            fun reconnect(): Boolean {
                if (!mine) return true
                val cur = Prefs.templeHost.substringAfterLast(':').trim().toIntOrNull() ?: port
                for (i in 1..4) {
                    try { d.disconnect() } catch (_: Throwable) {}
                    try { lastErr = null; if (d.connect(host, cur)) return true } catch (t: Throwable) { lastErr = t; sawError(t) }
                    try { Thread.sleep(1500) } catch (_: Throwable) {}
                }
                // 0.86.3：記著的門號敲不開，就在網路上找同一副眼鏡現在開的是哪一個（重開機會換，報門號的那一段又可能沒起來）
                // 網路上也找不到，就對眼鏡自己這個位址一扇一扇敲（見 PortFind）。已經回說「要先配對」的，門號就是對的，不用找
                val near = discover(ctx).filter { it.substringBeforeLast(':') == host }.mapNotNull { it.substringAfterLast(':').toIntOrNull() }
                val doors = if (near.isNotEmpty()) near else if (needPair && lastErr != null && asksPair(lastErr)) emptyList() else {
                    val t0 = System.currentTimeMillis()
                    PortFind.open(host).filter { it != 47811 }.also { DiagLog.add("更新小幫手", "記著的門號敲不開，自己找：開著的有 ${it.take(12)}（${System.currentTimeMillis() - t0} 毫秒）") }
                }
                for (p in doors) {
                    if (p == cur) continue
                    val a = "$host:$p"
                    try { d.disconnect() } catch (_: Throwable) {}
                    try { if (d.connect(host, p)) { Prefs.templeHost = a; needPair = false; DiagLog.add("更新小幫手", "改用找到的位址 $a"); return true } } catch (t: Throwable) {
                        lastErr = t; sawError(t)
                        // 這扇門是對的，只是還沒配對：記下來，配好就連得上
                        if (asksPair(t)) { Prefs.templeHost = a; DiagLog.add("更新小幫手", "找到了：$a，可是眼鏡說要先配對"); return false }
                    }
                }
                return false
            }
            fun one(cmd: String, ms: Long = 10_000L) = ask(d, cmd, ms).replace("\r", "").replace("\n", "／")
            if (!reconnect()) return@synchronized sb.append("結果：FAIL\n原因：連不上眼鏡的無線偵錯（$t）\n細節：${whyNot(ctx, host, port, lastErr)}\n").toString()
            val brand = one("getprop ro.product.brand; getprop ro.product.model", 6_000L)
            if (!brand.contains("rokid", ignoreCase = true)) {
                if (mine) try { d.disconnect() } catch (_: Throwable) {}
                return@synchronized sb.append("結果：FAIL\n原因：連到的不是 Rokid 眼鏡（${brand.take(40)}），不裝\n").toString()
            }
            stage = "看版本"
            val have = one("dumpsys package com.jj.glasshelper | grep versionName")
            sb.append("原本：${have.ifEmpty { "沒裝" }.take(60)}\n")
            stage = "把新版小幫手送到眼鏡"
            var sendErr = ""
            val th = Thread {
                try {
                    d.openStream("exec:cat > /data/local/tmp/gh.apk").use { st ->
                        val os = st.openOutputStream()
                        var off = 0
                        while (off < apk.size) {
                            val k = minOf(32768, apk.size - off)
                            os.write(apk, off, k)
                            off += k
                        }
                        os.flush()
                    }
                } catch (e: Throwable) { sendErr = e.javaClass.simpleName }
            }
            th.start(); th.join(180_000L)
            if (th.isAlive || sendErr.isNotEmpty()) throw RuntimeException("送檔案沒送完（$sendErr）")
            try { Thread.sleep(800) } catch (_: Throwable) {}
            if (!reconnect()) throw RuntimeException("送完檔案後連不回眼鏡")
            val size = one("wc -c < /data/local/tmp/gh.apk").substringBefore('／').trim()
            if (size != apk.size.toString()) throw RuntimeException("檔案沒送完整（$size／${apk.size}）")
            stage = "安裝小幫手"
            val inst = one("pm install -r /data/local/tmp/gh.apk 2>&1", 90_000L)
            one("rm -f /data/local/tmp/gh.apk", 8_000L)
            sb.append("安裝：${inst.take(200)}\n")
            if (!inst.contains("Success")) throw RuntimeException("小幫手裝不上去")
            reconnect()
            stage = "給權限、啟動開機服務"
            sb.append("權限跟服務：${one("pm grant com.jj.glasshelper android.permission.WRITE_SECURE_SETTINGS 2>&1; pm grant com.jj.glasshelper android.permission.RECORD_AUDIO 2>&1; am start-foreground-service -n com.jj.glasshelper/.BootService 2>&1 | tail -1", 15_000L).take(200)}\n")
            try { Thread.sleep(2500) } catch (_: Throwable) {}
            reconnect()
            val now = one("dumpsys package com.jj.glasshelper | grep versionName")
            val acc = one("settings get secure enabled_accessibility_services")
            if (mine) try { d.disconnect() } catch (_: Throwable) {}
            sb.append("現在：${now.take(60)}\n無障礙開著的服務：${acc.take(200)}\n")
            sb.append(if (acc.contains("com.jj.glasshelper")) "結果：SUCCESS\n" else "結果：FAIL\n原因：裝上去了，但小幫手的無障礙服務沒開著\n")
            sb.toString()
        } catch (e: Throwable) {
            sb.append("結果：FAIL\n原因：停在「$stage」：${e.javaClass.simpleName} ${(e.message ?: "").take(160)}\n").toString()
        }
    }

    /** 從 GlassTalk 自己程式庫的版本抓小幫手的安裝檔。網址是寫死的，只有編號會變。 */
    private fun fetchHelperApk(n: Int): ByteArray? {
        var c: java.net.HttpURLConnection? = null
        return try {
            c = java.net.URL("https://github.com/ciaoannann/test1/releases/download/probe-$n/GlassHelper.apk").openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.instanceFollowRedirects = true
            if (c.responseCode != 200) return null
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(32768)
            c.inputStream.use { ins ->
                while (true) {
                    val k = ins.read(buf)
                    if (k < 0) break
                    out.write(buf, 0, k)
                    if (out.size() > 40_000_000) return null      // 0.25.0 起小幫手裡面有辨識用的小模型，約 16 MB
                }
            }
            val b = out.toByteArray()
            // 安裝檔開頭一定是 PK；太小的也不是
            if (b.size < 100_000 || b[0] != 'P'.code.toByte() || b[1] != 'K'.code.toByte()) null else b
        } catch (_: Throwable) {
            null
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun loop(ctx: Context, my: Int) {
        var wait = 5_000L
        while (alive(my)) {
            try {
                if (!Prefs.templeOn) return
                // 小幫手那條路通著的時候，就不用再去敲無線偵錯的門
                if (udpAlive()) {
                    sleep(20_000L)
                    continue
                }
                if (!importKey(ctx)) {
                    sleep(120_000L)
                    continue
                }
                val d = adb ?: TempleAdb.get(ctx).also { adb = it }
                // 先試設定裡填的，再試上次連得上的，最後才在網路上找
                val targets = LinkedHashSet<String>()
                Prefs.templeHost.takeIf { it.contains(':') }?.let { targets.add(it) }
                Prefs.templeLast.takeIf { it.contains(':') }?.let { targets.add(it) }
                var listened = false
                for (round in 0..1) {
                    if (round == 1) targets.apply { clear(); addAll(discover(ctx)) }
                    for (t in targets) {
                        if (!alive(my)) return
                        val host = t.substringBeforeLast(':').trim()
                        val port = t.substringAfterLast(':').trim().toIntOrNull() ?: continue
                        if (!isLocal(host)) continue
                        try { d.disconnect() } catch (_: Throwable) {}
                        val ok = connectTo(d, host, port)
                        if (!ok) continue
                        val brand = ask(d, "getprop ro.product.manufacturer; getprop ro.product.brand; getprop ro.product.model", 6_000L)
                        if (!alive(my)) return
                        if (brand.isBlank()) {
                            // 沒有回應不等於不是眼鏡，多半是連線剛好斷了：下一輪再試
                            try { d.disconnect() } catch (_: Throwable) {}
                            continue
                        }
                        if (!brand.contains("rokid", ignoreCase = true)) {
                            note("連到的不是 Rokid 眼鏡，不繼續")
                            try { d.disconnect() } catch (_: Throwable) {}
                            continue
                        }
                        Prefs.templeLast = "$host:$port"
                        // 0.86.2：走到這裡＝小幫手沒聲音、可是無線偵錯連得上。12-27 10:59 Rokid 把小幫手強制停止，重開機也不會回來，
                        // 要有人叫一次才會。叫它的開機服務起來，無障礙它會自己開回來（跟更新小幫手的最後一步一樣）。
                        DiagLog.add("鏡腿", "小幫手沒聲音，叫它起來：" + ask(d, "am start-foreground-service -n com.jj.glasshelper/.BootService", 8_000L).replace('\n', ' ').take(100))
                        note("已連上眼鏡，開始聽鏡腿")
                        wait = 5_000L
                        listened = true
                        adbUp = true
                        refresh()
                        listen(d, my)
                        if (!alive(my)) return
                        adbUp = false
                        refresh()
                        note("跟眼鏡的連線斷了，等一下重連")
                        break
                    }
                    if (listened) break
                }
                if (!alive(my)) return
                if (!listened) {
                    note("找不到眼鏡的無線偵錯（可能沒開，或位址換了）。會每隔一陣子再找")
                    wait = (wait * 2).coerceAtMost(60_000L)
                }
            } catch (t: Throwable) {
                note("鏡腿這邊出錯：${t.javaClass.simpleName}")
            }
            sleep(wait)
        }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: Throwable) {}
    }

    /** 一直聽，直到連線斷掉。只取「哪個鍵被按下」，其他不留。 */
    private fun listen(d: TempleAdb, my: Int) {
        try {
            d.openStream("shell:getevent -l").use { st ->
                val ins = st.openInputStream()
                val buf = ByteArray(4096)
                val line = StringBuilder()
                while (alive(my)) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    for (i in 0 until n) {
                        val c = (buf[i].toInt() and 0xFF).toChar()
                        if (c == '\n' || c == '\r') {
                            if (line.isNotEmpty()) {
                                reKey.find(line)?.let { m -> deliver(m.groupValues[1], "adb") }
                                line.setLength(0)
                            }
                        } else if (line.length < 300) line.append(c)
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            // 已經換人接手的話，連線是新的那一條在用，不能關
            if (alive(my)) try { d.disconnect() } catch (_: Throwable) {}
        }
    }
}
