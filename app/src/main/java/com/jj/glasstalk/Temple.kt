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
    }

    private fun alive(my: Int) = running && gen == my

    @Synchronized
    fun stop() {
        running = false
        gen++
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

    private val reKey = Regex("EV_KEY\\s+(KEY_[A-Z0-9_]+)\\s+DOWN")

    private fun loop(ctx: Context, my: Int) {
        var wait = 5_000L
        while (alive(my)) {
            try {
                if (!Prefs.templeOn) return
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
                        val ok = try { d.connect(host, port) } catch (_: Throwable) { false }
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
                        note("已連上眼鏡，開始聽鏡腿")
                        wait = 5_000L
                        listened = true
                        setConnected(true)
                        listen(d, my)
                        if (!alive(my)) return
                        setConnected(false)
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
                                reKey.find(line)?.let { m -> onKey?.invoke(m.groupValues[1]) }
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
